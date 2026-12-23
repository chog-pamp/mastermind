// mastermind-client — WS daemon (Task 1.4c)
//
// The connection loop from the old main.rs, now library code shared by BOTH
// the headless bin (pm2 mastermind-rig) and the Tauri desktop app: hello →
// hello_ok (FIRST), hb/ack/cmd, cmd_up/ack_up, presets, clip (auto-sync both
// ways with the sha-hash echo guard), share_evt.
//
// Reconnects with 1 s → 60 s exponential backoff; backoff resets after any
// session that completed the handshake. Executed actions:
//   ping               → ack {pong: <epoch-ms>}
//   shell {command}    → <shell> -c <cmd>, ack {stdout, stderr, exit}
//   pm2 {name, action} → <shell> -c "pm2 <action> <name>", same ack shape
//   anything else      → ack ok:false {error: "unsupported action: …"}
// Results are truncated to 4 KB. Every command is acked within the 30 s SLA
// (execution deadline ≤ 20 s default), logged to the offline cache, and a
// failure never tears down the connection.

use crate::cache::Cache;
use crate::config::Config;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::io::BufReader;
use std::sync::Arc;
use std::time::Duration;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::header::HeaderName;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::Connector;

pub const MAX_RESULT_BYTES: usize = 4 * 1024;
const HELLO_TIMEOUT: Duration = Duration::from_secs(5);
pub const BACKOFF_MIN: u64 = 1;
pub const BACKOFF_MAX: u64 = 60;

// "clipboard write unavailable" is logged ONCE per process — every clip
// afterwards just logs the per-write failure line.
static CLIP_WARNED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

// --- TLS (Task 1.7: per-device mTLS client certs) ---------------------------
// The client cert CN is the device identity at the hub (Caddy verifies it
// against the Mastermind CA and forwards the subject DN). Roots: system store
// (LE chain on mind.kranium.me) plus an optional extra ca_file.

pub fn load_client_identity(cfg: &Config) -> Result<Arc<rustls::ClientConfig>, String> {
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

pub fn truncate(s: &str) -> String {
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
pub type Tx = Arc<tokio::sync::Mutex<futures_util::stream::SplitSink<
    tokio_tungstenite::WebSocketStream<
        tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
    >,
    Message,
>>>;

pub async fn send_json(tx: &Tx, frame: &Value) {
    if let Err(e) = tx.lock().await.send(Message::text(frame.to_string())).await {
        eprintln!("[client] send failed: {e}");
    }
}

pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

// Frame ids for client-originated requests (cmd_up): epoch-ms + process-local
// counter — unique enough per session, no uuid crate needed.
pub fn new_frame_id() -> String {
    static COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    format!("{:x}-{:x}", now_ms(), n)
}

// --- shared state (Tauri UI reads this; daemon writes it) --------------------

#[derive(Debug, Clone, serde::Serialize)]
pub struct Preset {
    pub name: String,
    pub label: String,
}

// Events pushed to embedders (the desktop app forwards these to the webview).
#[derive(Debug, Clone, serde::Serialize)]
#[serde(tag = "kind", content = "data")]
pub enum Event {
    Status(String),
    Presets(Vec<Preset>),
    Clip { dir: String, detail: String },
    AckUp { id: String, ok: bool, result: Value },
    // v1.8 (Task 3.1): another device mirrored one of its notifications.
    Notify { from: String, app: String, title: String, text: String, ts: u64 },
    // v1.9 (Task 3.2): another device sent remote input; we injected it.
    Input { from: String, kind: String },
    // v0.17.0 (Task 3.4): another device pushed an image clip (preview only —
    // the desktop does not write inbound images to the system clipboard yet).
    ClipImage { from: String, mime: String, b64: String },
    // v0.17.0: another device's now-playing state (media_state fan-out).
    Media { from: String, app: String, title: String, artist: String, playing: bool, ts: u64 },
    // v0.17.0: result of a media_cmd this desktop sent.
    MediaAck { id: String, ok: bool, error: Option<String> },
}

// State shared between the daemon loop and the embedder (Tauri):
// status line, last preset catalog, and the ACTIVE session's WS writer so the
// UI can send cmd_up frames while the daemon keeps hb/ack alive.
pub struct DaemonState {
    pub status: std::sync::RwLock<String>,
    pub presets: std::sync::RwLock<Vec<Preset>>,
    pub active_tx: tokio::sync::Mutex<Option<Tx>>,
    pub events: tokio::sync::broadcast::Sender<Event>,
}

impl Default for DaemonState {
    fn default() -> Self {
        let (events, _) = tokio::sync::broadcast::channel(64);
        Self {
            status: std::sync::RwLock::new("starting".into()),
            presets: std::sync::RwLock::new(Vec::new()),
            active_tx: tokio::sync::Mutex::new(None),
            events,
        }
    }
}

impl DaemonState {
    pub fn emit(&self, e: Event) {
        let _ = self.events.send(e); // no receivers = fine (headless bin)
    }
    pub fn status(&self) -> String {
        self.status.read().map(|s| s.clone()).unwrap_or_default()
    }
    pub fn presets(&self) -> Vec<Preset> {
        self.presets.read().map(|p| p.clone()).unwrap_or_default()
    }
    fn set_status(&self, s: &str) {
        if let Ok(mut w) = self.status.write() {
            if *w != s {
                *w = s.to_string();
                self.emit(Event::Status(s.to_string()));
            }
        }
    }

    /// Send a cmd_up (run preset `preset` on device `target`) over the ACTIVE
    /// session. `id` is returned so the caller can match the ack_up event.
    pub async fn send_cmd_up(&self, target: &str, preset: &str) -> Result<String, String> {
        let tx = self
            .active_tx
            .lock()
            .await
            .clone()
            .ok_or_else(|| "not connected".to_string())?;
        let id = new_frame_id();
        send_json(
            &tx,
            &json!({ "type": "cmd_up", "id": id, "target": target, "preset": preset }),
        )
        .await;
        Ok(id)
    }

    /// v0.17.0 (Task 3.4): send a transport command (play|pause|next|prev) to
    /// the device whose now-playing state the UI is showing. The hub checks
    /// cmd_acl and relays it; the target fires its media notification's
    /// PendingIntent and answers media_ack (emitted as Event::MediaAck).
    pub async fn send_media_cmd(&self, target: &str, action: &str) -> Result<String, String> {
        let tx = self
            .active_tx
            .lock()
            .await
            .clone()
            .ok_or_else(|| "not connected".to_string())?;
        let id = new_frame_id();
        send_json(
            &tx,
            &json!({ "type": "media_cmd", "id": id, "target": target, "action": action }),
        )
        .await;
        Ok(id)
    }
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
    for (k, val) in crate::clip::display_env() {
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

pub async fn run_session(cfg: &Config, cache: &Arc<Cache>, st: &Arc<DaemonState>) -> Result<(), bool> {
    let mut request = cfg
        .ws_url()
        .into_client_request()
        .map_err(|e| { eprintln!("[client] bad hub url {}: {e}", cfg.ws_url()); false })?;
    // Task 3.3: the hub parses CN= out of a forwarded subject DN (Caddy sets
    // this header in production; a direct loopback connection sends the same
    // shape so the legacy x-client-cn path stays usable for local tests).
    request.headers_mut().insert(
        HeaderName::from_static("x-client-cn"),
        format!("CN={}", cfg.device_id)
            .parse()
            .expect("device id is a valid header value"),
    );
    // Task 3.3: direct loopback hub connections need the proxy secret header
    // (production goes through Caddy, which injects it after mTLS).
    let proxy_secret = cfg
        .proxy_secret
        .clone()
        .or_else(|| std::env::var("MIND_PROXY_SECRET").ok())
        .filter(|s| !s.is_empty());
    if let Some(secret) = proxy_secret {
        if let Ok(v) = secret.parse() {
            request
                .headers_mut()
                .insert(HeaderName::from_static("x-mind-proxy"), v);
        }
    }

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
    *st.active_tx.lock().await = Some(Arc::clone(&tx));

    // Task 3.2 (v1.9): the `input` cap is advertised ONLY when an injection
    // backend is available (uinput or XTEST) — the fleet UI keys Control on it.
    let input_on = crate::input::available();
    let mut hello_caps = cfg.caps.clone();
    if input_on && !hello_caps.iter().any(|c| c == "input") {
        hello_caps.push("input".into());
    }
    // Task 3.3 (v1.10): same for `screen` — only when a capture backend exists
    // (X11 ffmpeg/import or Wayland grim). The phone keys its View screen
    // button on this cap.
    let screen_on = crate::screen::available();
    if screen_on && !hello_caps.iter().any(|c| c == "screen") {
        hello_caps.push("screen".into());
    }
    // Handshake: hello within 5 s of connect (hub closes 4401 otherwise).
    send_json(
        &tx,
        &json!({ "type": "hello", "v": 1, "device": cfg.device_id, "caps": hello_caps }),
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
    st.set_status("online");

    // Offline cache: snapshot the hub device list once per connection.
    let snapshot_cache = Arc::clone(cache);
    let (base, path, cn) = (cfg.http_base(), cfg.devices_path.clone(), cfg.device_id.clone());
    let rest_tls = if cfg.tls_for_rest { tls_cfg } else { None };
    tokio::spawn(async move {
        if let Err(e) = crate::daemon::refresh_devices_into(&base, &path, &cn, rest_tls, &snapshot_cache).await {
            eprintln!("[client] /devices refresh skipped: {e}");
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

    // Task 3.3 (v1.10): screen capture. `watching` flips on `screen_watch {on}`
    // from the hub; IDLE means no capture process runs at all. While watched we
    // capture at most every 200 ms (≤5 fps) and send one `screen_frame`.
    let watching = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let mut screen_poll = tokio::time::interval(Duration::from_millis(200));
    screen_poll.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut screen_errors: u64 = 0;

    loop {
        tokio::select! {
            _ = screen_poll.tick() => {
                if !watching.load(std::sync::atomic::Ordering::Relaxed) {
                    continue;
                }
                if !screen_on {
                    continue;
                }
                let res = tokio::task::spawn_blocking(|| crate::screen::shared().capture())
                    .await
                    .unwrap_or_else(|e| Err(format!("capture task: {e}")));
                match res {
                    Ok((jpeg, w, h)) => {
                        use base64::Engine as _;
                        let b64 = base64::engine::general_purpose::STANDARD.encode(&jpeg);
                        if b64.len() > 300 * 1024 {
                            screen_errors += 1;
                            if screen_errors == 1 || screen_errors % 100 == 0 {
                                eprintln!(
                                    "[client] screen frame too large ({} b64 chars > 307200) — skipped",
                                    b64.len()
                                );
                            }
                            continue;
                        }
                        screen_errors = 0;
                        send_json(
                            &tx,
                            &json!({
                                "type": "screen_frame", "jpeg": b64, "w": w, "h": h, "ts": now_ms()
                            }),
                        )
                        .await;
                    }
                    Err(e) => {
                        screen_errors += 1;
                        if screen_errors == 1 || screen_errors % 100 == 0 {
                            eprintln!("[client] screen capture failed: {e}");
                        }
                    }
                }
            }
            _ = clip_poll.tick() => {
                // No backend / empty clipboard → silently skip.
                let Some(text) = crate::clip::read().await else { continue; };
                let h = crate::clip::clip_hash(&text);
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
                    last_sent_hash = h.clone();
                    st.emit(Event::Clip {
                        dir: "pushed".into(),
                        detail: format!("{} chars → fleet", text.len()),
                    });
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
                    Some("presets") => {
                        // v1.1: the hub pushes the preset catalog (names+labels
                        // only, raw shell lives in presets.json) right after
                        // hello_ok. Cache it for the desktop UI's command row.
                        let list: Vec<Preset> = v
                            .get("presets")
                            .and_then(|p| p.as_array())
                            .map(|arr| {
                                arr.iter()
                                    .filter_map(|p| {
                                        Some(Preset {
                                            name: p.get("name")?.as_str()?.to_string(),
                                            label: p
                                                .get("label")
                                                .and_then(|l| l.as_str())
                                                .unwrap_or("")
                                                .to_string(),
                                        })
                                    })
                                    .collect()
                            })
                            .unwrap_or_default();
                        eprintln!("[client] {} presets received", list.len());
                        if let Ok(mut w) = st.presets.write() {
                            *w = list.clone();
                        }
                        st.emit(Event::Presets(list));
                    }
                    Some("ack_up") => {
                        // v1.1: terminal result of a cmd_up WE sent (desktop UI
                        // surfaces it next to the preset button that fired it).
                        let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let ok = v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false);
                        let result = v.get("result").cloned().unwrap_or_else(|| json!({}));
                        eprintln!("[client] ack_up {id}: ok={ok}");
                        st.emit(Event::AckUp { id, ok, result });
                    }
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
                        let image_mime = v.get("image_mime").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let image_b64 = v.get("image_b64").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        if !image_b64.is_empty() {
                            // v0.17.0 (Task 3.4): an image clip. v1 desktop shows
                            // it in the Clipboard panel only — no system
                            // clipboard write (and no image push) yet.
                            eprintln!(
                                "[client] image clip received from {from} ({} b64 chars, {image_mime})",
                                image_b64.len()
                            );
                            st.emit(Event::ClipImage {
                                from: from.clone(),
                                mime: image_mime.clone(),
                                b64: image_b64.clone(),
                            });
                            st.emit(Event::Clip {
                                dir: "received".into(),
                                detail: format!("image ({image_mime}) from {from}"),
                            });
                            continue;
                        }
                        eprintln!("[client] clip received from {from} ({} chars)", text.len());
                        if !text.is_empty() {
                            last_clip_hash = crate::clip::clip_hash(&text);
                        }
                        st.emit(Event::Clip {
                            dir: "applied".into(),
                            detail: format!("{} chars from {from}", text.len()),
                        });
                        tokio::spawn(async move {
                            match crate::clip::write(&text).await {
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
                    Some("screen_watch") => {
                        // v1.10 (Task 3.3): the hub asks us to start/stop
                        // capturing (on:true while a phone is subscribed, false
                        // when the last subscriber left). Idle = no capture.
                        let on = v.get("on").and_then(|x| x.as_bool()).unwrap_or(false);
                        watching.store(on, std::sync::atomic::Ordering::Relaxed);
                        eprintln!(
                            "[client] screen_watch on={on}{}",
                            if screen_on { "" } else { " (no capture backend — ignored)" }
                        );
                    }
                    Some("input_evt") => {
                        // v1.9 (Task 3.2): a fleet device sent us a pointer/key
                        // event. Apply it via the detected backend (uinput or
                        // XTEST) and ack back to the hub → relayed to the sender.
                        let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let kind = v.get("kind").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let from = v.get("from").and_then(|x| x.as_str()).unwrap_or("?").to_string();
                        if id.is_empty() {
                            eprintln!("[client] input_evt without id, ignored");
                            continue;
                        }
                        let tx2 = Arc::clone(&tx);
                        let frame = v.clone();
                        let kind2 = kind.clone();
                        tokio::spawn(async move {
                            let res = tokio::task::spawn_blocking(move || {
                                crate::input::shared().apply(&frame)
                            })
                            .await
                            .unwrap_or_else(|e| Err(format!("inject task: {e}")));
                            let mut ack = json!({ "type": "input_ack", "id": id, "ok": res.is_ok() });
                            if let Err(e) = res {
                                eprintln!("[client] input_evt {kind2} failed: {e}");
                                ack["error"] = json!(e.chars().take(160).collect::<String>());
                            }
                            send_json(&tx2, &ack).await;
                        });
                        eprintln!("[client] input_evt {kind} from {from}");
                        st.emit(Event::Input { from, kind });
                    }
                    Some("media_state") => {
                        // v0.17.0 (Task 3.4): another device's now-playing
                        // state (fan-out or reconnect catch-up). Forward to the
                        // UI media card.
                        let from = v.get("from").and_then(|x| x.as_str()).unwrap_or("?").to_string();
                        let app = v.get("app").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let title = v.get("title").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let artist = v.get("artist").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let playing = v.get("playing").and_then(|x| x.as_bool()).unwrap_or(false);
                        let ts = v.get("ts").and_then(|x| x.as_u64()).unwrap_or(0);
                        eprintln!(
                            "[client] media_state from {from}: {app} — {title} ({artist}) playing={playing}"
                        );
                        st.emit(Event::Media { from, app, title, artist, playing, ts });
                    }
                    Some("media_ack") => {
                        // v0.17.0: result of a media_cmd this desktop sent.
                        let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let ok = v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false);
                        let error = v.get("error").and_then(|x| x.as_str()).map(|s| s.to_string());
                        eprintln!("[client] media_ack {id}: ok={ok}{}", error.as_deref().map(|e| format!(" ({e})")).unwrap_or_default());
                        st.emit(Event::MediaAck { id, ok, error });
                    }
                    Some("notify_evt") => {
                        // v1.8 (Task 3.1): a fleet device mirrored one of its
                        // notifications — log it and forward to the UI feed.
                        let from = v.get("from").and_then(|x| x.as_str()).unwrap_or("?");
                        let app = v.get("app").and_then(|x| x.as_str()).unwrap_or("?");
                        let title = v.get("title").and_then(|x| x.as_str()).unwrap_or("");
                        let text = v.get("text").and_then(|x| x.as_str()).unwrap_or("");
                        let ts = v.get("ts").and_then(|x| x.as_u64()).unwrap_or(0);
                        eprintln!("[client] notify_evt from {from}: {app}: {title} — {text}");
                        st.emit(Event::Notify {
                            from: from.to_string(),
                            app: app.to_string(),
                            title: title.to_string(),
                            text: text.to_string(),
                            ts,
                        });
                    }
                    Some(other) => eprintln!("[client] unknown frame type: {other}"),
                    None => eprintln!("[client] frame without type: {v}"),
                }
            }
        }
    }
}

// --- tiny HTTP/1.1 GET (no reqwest) — plain ws:// loopback OR https via mTLS -

pub async fn http_get_json(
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

// Snapshot the hub device list into the offline cache (used by the daemon on
// every connect and exposed for the desktop Fleet refresh button).
pub async fn refresh_devices_into(
    base: &str,
    path: &str,
    cn: &str,
    tls: Option<Arc<rustls::ClientConfig>>,
    cache: &Arc<Cache>,
) -> Result<(), String> {
    match http_get_json(base, path, cn, tls).await {
        Ok(v) if v.is_array() => {
            let rows: Vec<Value> = v.as_array().cloned().unwrap_or_default();
            cache
                .store_devices(&rows)
                .map_err(|e| format!("cache store_devices: {e}"))?;
            eprintln!("[client] cached {} device rows", rows.len());
            Ok(())
        }
        Ok(_) => Err("/devices gave unexpected shape".to_string()),
        Err(e) => Err(e),
    }
}

// Full /devices fetch for the desktop Fleet panel (fresh rows, not the cache).
pub async fn fetch_devices(cfg: &Config, tls: Option<Arc<rustls::ClientConfig>>) -> Result<Value, String> {
    http_get_json(
        &cfg.http_base(),
        &cfg.devices_path,
        &cfg.device_id,
        if cfg.tls_for_rest { tls } else { None },
    )
    .await
}

// Object-safe read+write over either a TCP or a TLS stream.
trait AsyncReadWrite: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send {}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> AsyncReadWrite for T {}

pub fn dechunk(body: &str) -> String {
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

// --- serve: the reconnect loop ----------------------------------------------

// Runs FOREVER (the pm2 daemon / the Tauri app's background task). The state
// is updated with connecting/online/reconnecting status + presets + events;
// UI embedders read st.status()/st.presets() or subscribe to st.events.
pub async fn serve(cfg: Config, cache: Cache, st: Arc<DaemonState>) {
    let cache = Arc::new(cache);
    eprintln!(
        "[client] start — hub {} device {} (cache: {})",
        cfg.hub_url, cfg.device_id, cfg.cache_path
    );
    // Task 1.8: which desktop clipboard backend is active right now.
    eprintln!("[client] clip backend: {}", crate::clip::describe());
    // Task 3.3: which screen capture backend is active right now.
    eprintln!("[client] screen backend: {}", crate::screen::describe());

    let mut backoff = BACKOFF_MIN; // exponential 1→60 s; reset after a real session
    loop {
        st.set_status("connecting");
        let lived = match run_session(&cfg, &cache, &st).await {
            Ok(()) => true,
            Err(true) => false,  // handshake rejected: device/config problem
            Err(false) => false, // transport failure
        };
        *st.active_tx.lock().await = None;
        if lived {
            backoff = BACKOFF_MIN; // we were registered; a fresh disconnect starts short
        }
        st.set_status("reconnecting");
        eprintln!("[client] reconnecting in {backoff}s");
        tokio::time::sleep(Duration::from_secs(backoff)).await;
        backoff = (backoff * 2).min(BACKOFF_MAX);
    }
}
