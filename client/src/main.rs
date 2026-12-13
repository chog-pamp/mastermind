// mastermind-client — headless daemon (Task 1.4d)
//
// Connects to the hub at ws://<hub>/ws, speaks Mastermind WS protocol v1
// (docs/PROTOCOL.md): hello → hello_ok, hb every 30 s, cmd → ack.
// Device identity rides the x-client-cn header (mTLS placeholder, same as
// test/ws-client.mjs). Reconnects with 1 s → 60 s exponential backoff;
// backoff resets after any session that completed the handshake.
//
// Executed actions:
//   ping               → ack {pong: <epoch-ms>}
//   shell {command}    → <shell> -c <cmd>, ack {stdout, stderr, exit}
//   pm2 {name, action} → <shell> -c "pm2 <action> <name>", same ack shape
//   anything else      → ack ok:false {error: "unsupported action: …"}
// Results are truncated to 4 KB. Every command is acked within the 30 s SLA
// (execution deadline ≤ 20 s default), logged to the offline cache, and a
// failure never tears down the connection.

mod cache;
mod clip;
mod config;
mod shares;

use cache::Cache;
use config::Config;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::io::BufReader;
use std::sync::Arc;
use std::time::Duration;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::header::HeaderName;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::Connector;

const MAX_RESULT_BYTES: usize = 4 * 1024;
const HELLO_TIMEOUT: Duration = Duration::from_secs(5);
const BACKOFF_MIN: u64 = 1;
const BACKOFF_MAX: u64 = 60;

// "clipboard write unavailable" is logged ONCE per process — every clip
// afterwards just logs the per-write failure line.
static CLIP_WARNED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

// --- TLS (Task 1.7: per-device mTLS client certs) ---------------------------
// The client cert CN is the device identity at the hub (Caddy verifies it
// against the Mastermind CA and forwards the subject DN). Roots: system store
// (LE chain on mind.kranium.me) plus an optional extra ca_file.

fn load_client_identity(cfg: &Config) -> Result<Arc<rustls::ClientConfig>, String> {
    let cert_path = cfg.client_cert.as_deref().ok_or("use_tls requires client_cert (PEM)")?;
    let key_path = cfg.client_key.as_deref().ok_or("use_tls requires client_key (PEM)")?;
    let certs: Vec<rustls::pki_types::CertificateDer<'static>> =
        rustls_pemfile::certs(&mut BufReader::new(
            std::fs::File::open(cert_path).map_err(|e| format!("open {cert_path}: {e}"))?,
        ))
            .collect::<Result<_, _>>()
            .map_err(|e| format!("parse {cert_path}: {e}"))?;
    if certs.is_empty() {
        return Err(format!("no certificates in {cert_path}"));
    }
    let key = rustls_pemfile::private_key(&mut BufReader::new(
        std::fs::File::open(key_path).map_err(|e| format!("open {key_path}: {e}"))?,
    ))
    .map_err(|e| format!("parse {key_path}: {e}"))?
    .ok_or_else(|| format!("no private key in {key_path}"))?;

    let mut roots = rustls::RootCertStore::empty();
    // Native system roots first (mind.kranium.me uses a Let's Encrypt chain).
    let native = rustls_native_certs::load_native_certs().map_err(|e| format!("native certs: {e}"))?;
    for c in native {
        let _ = roots.add(c);
    }
    if let Some(ca) = cfg.ca_file.as_deref() {
        let extra: Vec<_> = rustls_pemfile::certs(&mut BufReader::new(
            std::fs::File::open(ca).map_err(|e| format!("open {ca}: {e}"))?,
        ))
        .collect::<Result<_, _>>()
        .map_err(|e| format!("parse {ca}: {e}"))?;
        for c in extra {
            roots
                .add(c)
                .map_err(|e| format!("add CA from {ca}: {e}"))?;
        }
        eprintln!("[client] added extra CA: {ca}");
    }

    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let config = rustls::ClientConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS12, &rustls::version::TLS13])
        .map_err(|e| format!("tls versions: {e}"))?
        .with_root_certificates(roots)
        .with_client_auth_cert(certs, key)
        .map_err(|e| format!("client cert setup: {e}"))?;
    Ok(Arc::new(config))
}

fn truncate(s: &str) -> String {
    if s.len() <= MAX_RESULT_BYTES {
        return s.to_string();
    }
    let mut end = MAX_RESULT_BYTES;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    format!("{}…[truncated]", &s[..end])
}

// Shared writer: heartbeat ticks and spawned ack tasks both push frames here.
type Tx = Arc<tokio::sync::Mutex<futures_util::stream::SplitSink<
    tokio_tungstenite::WebSocketStream<
        tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
    >,
    Message,
>>>;

async fn send_json(tx: &Tx, frame: &Value) {
    if let Err(e) = tx.lock().await.send(Message::text(frame.to_string())).await {
        eprintln!("[client] send failed: {e}");
    }
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

// --- command execution ------------------------------------------------------

// Runs the action and always acks (ok:false with error on failure).
async fn execute(tx: Tx, cache: Arc<Cache>, shell: &str, deadline: Duration,
                 id: String, action: String, payload: Value) {
    let (ok, result) = match action.as_str() {
        "ping" => (true, json!({ "pong": now_ms() })),
        "shell" => {
            let cmd = payload.get("command").and_then(|v| v.as_str()).unwrap_or("");
            if cmd.is_empty() {
                (false, json!({ "error": "shell requires payload.command:string" }))
            } else {
                shell_exec(shell, cmd, deadline).await
            }
        }
        "pm2" => {
            let name = payload.get("name").and_then(|v| v.as_str()).unwrap_or("");
            let act = payload.get("action").and_then(|v| v.as_str()).unwrap_or("");
            // The pair is joined into one sh -c string: only allowlist verbs and
            // metachar-free names pass through (hub ACLs come later, Task 2).
            let verbs = ["list", "status", "jlist", "restart", "start", "stop", "flush"];
            let safe = |s: &str| {
                !s.is_empty()
                    && s.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.'))
            };
            if !verbs.contains(&act) || !safe(name) {
                (false, json!({
                    "error": "pm2 requires action in [list,status,jlist,restart,start,stop,flush] and a safe name"
                }))
            } else {
                shell_exec(shell, &format!("pm2 {act} {name}"), deadline).await
            }
        }
        other => (false, json!({ "error": format!("unsupported action: {other}") })),
    };
    cache.store_command(&action, ok, &result);
    send_json(&tx, &json!({ "type": "ack", "id": id, "ok": ok, "result": result })).await;
}

// <shell> -c <script>, execution deadline well under the 30 s ack SLA.
async fn shell_exec(shell: &str, script: &str, deadline: Duration) -> (bool, Value) {
    let mut run = tokio::process::Command::new(shell);
    run.arg("-c").arg(script).stdin(std::process::Stdio::null());
    // Task 1.8: give shell presets (e.g. the hub's clip-read preset, which
    // runs wl-paste/xclip) access to the desktop display if there is one.
    for (k, val) in clip::display_env() {
        if std::env::var_os(&k).is_none() {
            run.env(k, val);
        }
    }
    let run = run.output();
    match tokio::time::timeout(deadline, run).await {
        Err(_) => (false, json!({ "error": format!("execution exceeded {deadline:?}") })),
        Ok(Err(e)) => (false, json!({ "error": format!("spawn failed: {e}") })),
        Ok(Ok(out)) => {
            let stdout = String::from_utf8_lossy(&out.stdout);
            let stderr = String::from_utf8_lossy(&out.stderr);
            let code = out.status.code().unwrap_or(-1);
            let mut res = json!({
                "stdout": truncate(stdout.trim_end()),
                "stderr": truncate(stderr.trim_end()),
                "exit": code,
            });
            // Per-field cap ×2 fields + overhead can still exceed 4 KB total;
            // shrink stderr first so stdout (the usual payload of interest) wins.
            if res.to_string().len() > MAX_RESULT_BYTES {
                res["stderr"] = json!("[dropped: result over 4 KB]");
            }
            if res.to_string().len() > MAX_RESULT_BYTES {
                res["stdout"] = json!(truncate(stdout.trim_end().split_at(
                    (MAX_RESULT_BYTES / 2).min(stdout.trim_end().len())
                ).0));
            }
            (out.status.success(), res)
        }
    }
}

// --- one connection session -------------------------------------------------
// Err(true)  = handshake rejected (close 4401/unknown device) — keep retrying,
//              but the caller knows hello never landed.
// Err(false) = connect/transport failure.
// Ok(())     = socket lived through the handshake, then closed — the caller
//              resets the backoff (we were clearly registered).

async fn run_session(cfg: &Config, cache: &Arc<Cache>) -> Result<(), bool> {
    let mut request = cfg
        .ws_url()
        .into_client_request()
        .map_err(|e| { eprintln!("[client] bad hub url {}: {e}", cfg.ws_url()); false })?;
    request.headers_mut().insert(
        HeaderName::from_static("x-client-cn"),
        cfg.device_id.parse().expect("device id is a valid header value"),
    );

    // Task 1.7: TLS mode builds a rustls client config with the device
    // identity (client cert CN = device id). Plain mode keeps the LAN fallback.
    let tls_cfg: Option<Arc<rustls::ClientConfig>> = if cfg.tls_enabled() {
        match load_client_identity(cfg) {
            Ok(tls) => Some(tls),
            Err(e) => {
                eprintln!("[client] tls config error: {e}");
                return Err(false);
            }
        }
    } else {
        None
    };
    let connector = tls_cfg
        .clone()
        .map(Connector::Rustls)
        .unwrap_or(Connector::Plain);

    let (ws, _resp) = match tokio_tungstenite::connect_async_tls_with_config(request, None, false, Some(connector)).await
    {
        Ok(v) => v,
        Err(e) => {
            eprintln!("[client] connect failed: {e}");
            return Err(false);
        }
    };
    eprintln!("[client] connected to {}", cfg.ws_url());
    let (sink, mut stream) = ws.split();
    let tx: Tx = Arc::new(tokio::sync::Mutex::new(sink));

    // Handshake: hello within 5 s of connect (hub closes 4401 otherwise).
    send_json(
        &tx,
        &json!({ "type": "hello", "v": 1, "device": cfg.device_id, "caps": cfg.caps }),
    )
    .await;

    let first = match tokio::time::timeout(HELLO_TIMEOUT, stream.next()).await {
        Err(_) => { eprintln!("[client] hello timeout"); return Err(false); }
        Ok(None) => { eprintln!("[client] closed before hello_ok"); return Err(false); }
        Ok(Some(Err(e))) => { eprintln!("[client] ws error during handshake: {e}"); return Err(false); }
        Ok(Some(Ok(msg))) => {
            let text = msg.into_text().unwrap_or_default();
            match serde_json::from_str::<Value>(&text) {
                Ok(v) if v.get("type").and_then(|t| t.as_str()) == Some("hello_ok") => {
                    let hb = v.get("heartbeat_interval").and_then(|x| x.as_u64()).unwrap_or(30);
                    eprintln!("[client] registered as {} (hb every {hb}s)", cfg.device_id);
                    Ok(hb)
                }
                Ok(v) if v.get("type").and_then(|t| t.as_str()) == Some("error") => {
                    eprintln!("[client] handshake rejected: {v}");
                    Err(true)
                }
                Ok(v) => {
                    eprintln!("[client] unexpected first frame: {v}");
                    Err(true)
                }
                Err(_) => {
                    eprintln!("[client] non-JSON first frame: {text}");
                    Err(true)
                }
            }
        }
    };
    let hb_secs = match first {
        Ok(hb) => hb.max(1),
        Err(rejected) => return Err(rejected),
    };

    // Offline cache: snapshot the hub device list once per connection.
    let snapshot_cache = Arc::clone(cache);
    let (base, path, cn) = (cfg.http_base(), cfg.devices_path.clone(), cfg.device_id.clone());
    let rest_tls = if cfg.tls_for_rest { tls_cfg } else { None };
    tokio::spawn(async move {
        match http_get_json(&base, &path, &cn, rest_tls).await {
            Ok(v) if v.is_array() => {
                let rows: Vec<Value> = v.as_array().cloned().unwrap_or_default();
                match snapshot_cache.store_devices(&rows) {
                    Ok(()) => eprintln!("[client] cached {} device rows", rows.len()),
                    Err(e) => eprintln!("[client] cache store_devices: {e}"),
                }
            }
            Ok(_) => eprintln!("[client] /devices gave unexpected shape, skipped"),
            Err(e) => eprintln!("[client] /devices refresh skipped: {e}"),
        }
    });

    let mut hb = tokio::time::interval(Duration::from_secs(hb_secs));
    hb.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

    // Task 2.2 — automatic clipboard PUSH (echo-loop guard, PROTOCOL.md v1.5).
    // Every 2 s: read the desktop clipboard, sha-256 it, and push a `clip`
    // frame only when the hash differs from BOTH last_clip_hash (the last
    // clip this daemon APPLIED from the fleet) and last_sent_hash (the last
    // clip this daemon PUSHED). That kills both echo directions:
    //   phone-push → rig-apply → rig sees its own clipboard == applied → silent
    //   rig-copy   → phone-apply → phone stays silent
    // The FIRST tick only sets the baseline (last_sent_hash = current
    // clipboard) without pushing — a daemon restart must not re-push the
    // content that was already on the clipboard before the restart.
    let mut last_clip_hash = String::new(); // last clip RECEIVED/APPLIED
    let mut last_sent_hash = String::new(); // last clip PUSHED by us
    let mut clip_baseline = true;
    let mut clip_poll = tokio::time::interval(Duration::from_secs(2));
    clip_poll.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

    loop {
        tokio::select! {
            _ = clip_poll.tick() => {
                // No backend / empty clipboard → silently skip.
                let Some(text) = clip::read().await else { continue; };
                let h = clip::clip_hash(&text);
                if clip_baseline {
                    clip_baseline = false;
                    eprintln!(
                        "[client] clip sync baseline set ({} chars, {})",
                        text.len(),
                        &h[..8.min(h.len())]
                    );
                    last_sent_hash = h;
                    continue;
                }
                if h != last_clip_hash && h != last_sent_hash {
                    eprintln!("[client] local clipboard changed → pushing ({} chars)", text.len());
                    send_json(&tx, &json!({ "type": "clip", "text": text })).await;
                    last_sent_hash = h;
                }
            }
            _ = hb.tick() => {
                send_json(&tx, &json!({
                    "type": "hb", "battery": 100, "charging": true, "screen": false
                })).await;
            }
            msg = stream.next() => {
                let frame = match msg {
                    None => { eprintln!("[client] hub closed the socket"); return Ok(()); }
                    Some(Err(e)) => { eprintln!("[client] ws error: {e}"); return Ok(()); }
                    Some(Ok(f)) => f,
                };
                if !frame.is_text() { continue; }
                let v: Value = match serde_json::from_str(frame.to_text().unwrap_or("")) {
                    Ok(v) => v,
                    Err(_) => { eprintln!("[client] non-JSON frame, ignored"); continue; }
                };
                match v.get("type").and_then(|t| t.as_str()) {
                    Some("cmd") => {
                        let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        if id.is_empty() {
                            eprintln!("[client] cmd without id, ignored");
                            continue;
                        }
                        let action = v.get("action").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let payload = v.get("payload").cloned().unwrap_or_else(|| json!({}));
                        eprintln!("[client] cmd {action} ({id}) — executing");
                        let tx2 = Arc::clone(&tx);
                        let cache2 = Arc::clone(cache);
                        let shell = cfg.shell.clone();
                        let deadline = Duration::from_millis(cfg.cmd_deadline_ms);
                        tokio::spawn(async move {
                            execute(tx2, cache2, &shell, deadline, id, action, payload).await;
                        });
                    }
                    Some("hello_ok") => {} // late duplicate hello_ok; ignore
                    Some("error") => eprintln!("[client] hub error frame: {v}"),
                    Some("clip") => {
                        // v1.2: a fleet device pushed its clipboard — write it
                        // to the desktop clipboard (wl-copy → xclip fallback).
                        // Task 2.2 (echo-loop guard): record the hash BEFORE
                        // the write so the poll job, which reads back the
                        // clipboard we just applied, stays silent. Catch-up
                        // clips on (re)connect ride the same handler, so a
                        // reconnecting rig never re-pushes what it caught up.
                        let from = v.get("from").and_then(|x| x.as_str()).unwrap_or("?").to_string();
                        let text = v.get("text").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        eprintln!("[client] clip received from {from} ({} chars)", text.len());
                        if !text.is_empty() {
                            last_clip_hash = clip::clip_hash(&text);
                        }
                        tokio::spawn(async move {
                            match clip::write(&text).await {
                                Ok(prog) => eprintln!("[client] clip from {from} → clipboard via {prog}"),
                                Err(e) => {
                                    if !CLIP_WARNED.swap(true, std::sync::atomic::Ordering::Relaxed) {
                                        eprintln!(
                                            "[client] WARNING: clipboard write unavailable ({e}) — \
                                             inbound clips are logged but NOT written"
                                        );
                                    } else {
                                        eprintln!("[client] clip write failed: {e}");
                                    }
                                }
                            }
                        });
                    }
                    Some("share_evt") => {
                        // v1.4 (Task 2.0b): a fleet device uploaded/deleted a
                        // file in a shared folder — informational log only.
                        let share = v.get("share").and_then(|x| x.as_str()).unwrap_or("?");
                        let from = v.get("from").and_then(|x| x.as_str()).unwrap_or("?");
                        let path = v.get("path").and_then(|x| x.as_str()).unwrap_or("");
                        let op = v.get("op").and_then(|x| x.as_str()).unwrap_or("?");
                        eprintln!("[client] share_evt: {op} {share}/{path} (from {from})");
                    }
                    Some(other) => eprintln!("[client] unknown frame type: {other}"),
                    None => eprintln!("[client] frame without type: {v}"),
                }
            }
        }
    }
}

// --- tiny HTTP/1.1 GET (no reqwest) — plain ws:// loopback OR https via mTLS -

async fn http_get_json(
    base: &str,
    path: &str,
    cn: &str,
    tls: Option<Arc<rustls::ClientConfig>>,
) -> Result<Value, String> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let (scheme, rest) = base
        .split_once("://")
        .ok_or_else(|| format!("unsupported base: {base}"))?;
    let (host, port_s) = rest.split_once(':').ok_or_else(|| format!("no port in base: {base}"))?;
    let port: u16 = port_s.parse().map_err(|e| format!("bad port in {base}: {e}"))?;

    let tcp = tokio::net::TcpStream::connect((host, port))
        .await
        .map_err(|e| format!("connect: {e}"))?;
    let mut sock: Box<dyn AsyncReadWrite> = match (scheme, tls) {
        ("http", _) => Box::new(tcp),
        ("https", Some(cfg)) => {
            let server_name = rustls::pki_types::ServerName::try_from(host.to_string())
                .map_err(|e| format!("bad server name {host}: {e}"))?;
            let conn = tokio_rustls::TlsConnector::from(cfg)
                .connect(server_name, tcp)
                .await
                .map_err(|e| format!("tls handshake: {e}"))?;
            Box::new(conn)
        }
        _ => return Err(format!("https base without a TLS config (use_tls off?): {base}")),
    };

    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: {host}:{port}\r\nx-client-cn: {cn}\r\nConnection: close\r\n\r\n"
    );
    sock.write_all(req.as_bytes()).await.map_err(|e| e.to_string())?;
    let mut buf = Vec::new();
    tokio::time::timeout(Duration::from_secs(5), sock.read_to_end(&mut buf))
        .await
        .map_err(|_| "read timeout".to_string())?
        .map_err(|e| e.to_string())?;

    let raw = String::from_utf8_lossy(&buf);
    let body = raw.split_once("\r\n\r\n").map(|(_, b)| b).ok_or("no http body")?;
    let head = raw.split("\r\n\r\n").next().unwrap_or("").to_ascii_lowercase();
    let body_owned = if head.contains("transfer-encoding") && head.contains("chunked") {
        dechunk(body)
    } else {
        body.to_string()
    };
    serde_json::from_str(&body_owned).map_err(|e| format!("bad json from {path}: {e}"))
}

// Object-safe read+write over either a TCP or a TLS stream.
trait AsyncReadWrite: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send {}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> AsyncReadWrite for T {}

fn dechunk(body: &str) -> String {
    let mut out = String::new();
    let mut rest = body;
    loop {
        let Some((size_line, next)) = rest.split_once("\r\n") else { break };
        let Ok(size) = usize::from_str_radix(size_line.trim(), 16) else { break };
        if size == 0 { break; }
        if next.len() < size { break; }
        out.push_str(&next[..size]);
        rest = next;
        if let Some(stripped) = rest.get(size..) { rest = stripped; }
        if let Some(stripped) = rest.strip_prefix("\r\n") { rest = stripped; }
    }
    out
}

// --- main -------------------------------------------------------------------

#[tokio::main]
async fn main() {
    // Task 2.0b: one-shot shares CLI flags short-circuit the daemon loop —
    // they run a single REST call over the same mTLS identity and exit.
    let argv: Vec<String> = std::env::args().skip(1).collect();
    let shares_cmd = match shares::parse_args(&argv) {
        Ok(s) => s,
        Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
    };
    // Config path: the first positional that is not a shares flag nor one of
    // the values a shares flag consumed (the old argv[1] behavior preserved).
    let used: Vec<usize> = match &shares_cmd {
        Some(c) => shares::used_indices(&argv, c),
        None => Vec::new(),
    };
    let cfg_path = argv.iter().enumerate()
        .find(|(i, a)| !used.contains(i) && !a.starts_with("--shares"))
        .map(|(_, a)| a.clone())
        .unwrap_or_else(|| "./client.toml".into());
    let cfg = match Config::load(&cfg_path) {
        Ok(c) => c,
        Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
    };
    if let Some(cmd) = shares_cmd {
        if !cfg.tls_enabled() {
            eprintln!("fatal: shares commands need the mTLS endpoint (wss:// hub_url + client_cert)");
            std::process::exit(2);
        }
        let tls = match load_client_identity(&cfg) {
            Ok(t) => Some(t),
            Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
        };
        std::process::exit(shares::run(&cfg, &tls, cmd).await);
    }
    let cache = match Cache::open(&cfg.cache_path) {
        Ok(c) => Arc::new(c),
        Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
    };
    eprintln!(
        "[client] start — hub {} device {} (cache: {})",
        cfg.hub_url, cfg.device_id, cfg.cache_path
    );
    // Task 1.8: which desktop clipboard backend is active right now.
    eprintln!("[client] clip backend: {}", clip::describe());

    let mut backoff = BACKOFF_MIN; // exponential 1→60 s; reset after a real session
    loop {
        let lived = match run_session(&cfg, &cache).await {
            Ok(()) => true,
            Err(true) => false,   // handshake rejected: device/config problem
            Err(false) => false,  // transport failure
        };
        if lived {
            backoff = BACKOFF_MIN; // we were registered; a fresh disconnect starts short
        }
        eprintln!("[client] reconnecting in {backoff}s");
        tokio::time::sleep(Duration::from_secs(backoff)).await;
        backoff = (backoff * 2).min(BACKOFF_MAX);
    }
}
