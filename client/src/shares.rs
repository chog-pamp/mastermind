// mastermind-client — shares CLI (Task 2.0b)
//
// One-shot REST commands over the SAME mTLS identity as the WS daemon
// (reuse of load_client_identity / http_base — base URL derived from hub_url):
//   --shares-list                          → GET  /shares
//   --shares-get <share>/<path> <outfile>  → GET  /shares/<share>/file?path=<p>
//   --shares-put <local> <share>/<path>    → PUT  /shares/<share>/file?path=<p>
// Prints one result line per command; exit 0 on success, 1 on failure.
// No new dependencies — the hand-rolled HTTP/1.1 client from main.rs is
// generalized here (GET JSON/bytes + PUT body).

use crate::config::Config;
use serde_json::Value;
use std::io::Write;
use std::path::Path;
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

pub enum Cmd {
    List,
    Get { remote: String, out: String },
    Put { local: String, remote: String },
}

// Scan the argv for a --shares-* flag; returns None when the daemon should run.
// Consumed tokens are skipped for the config-path positional. Accepted shapes:
//   --shares-list
//   --shares-get <share>/<path> <outfile>
//   --shares-put <local> <share>/<path>
pub fn parse_args(args: &[String]) -> Result<Option<Cmd>, String> {
    let mut it = args.iter().enumerate();
    while let Some((i, a)) = it.next() {
        let cmd = match a.as_str() {
            "--shares-list" => Cmd::List,
            "--shares-get" => {
                let remote = args.get(i + 1).ok_or("--shares-get needs <share>/<path> <outfile>")?;
                let out = args.get(i + 2).ok_or("--shares-get needs <share>/<path> <outfile>")?;
                Cmd::Get { remote: remote.clone(), out: out.clone() }
            }
            "--shares-put" => {
                let local = args.get(i + 1).ok_or("--shares-put needs <local> <share>/<path>")?;
                let remote = args.get(i + 2).ok_or("--shares-put needs <local> <share>/<path>")?;
                Cmd::Put { local: local.clone(), remote: remote.clone() }
            }
            _ => continue,
        };
        let _ = it.next();
        return Ok(Some(cmd));
    }
    Ok(None)
}

// Indices a shares command consumed (flag + its operands) so main() can pick
// the config-path positional from what remains.
pub fn used_indices(args: &[String], cmd: &Cmd) -> Vec<usize> {
    let flag = match cmd {
        Cmd::List => "--shares-list",
        Cmd::Get { .. } => "--shares-get",
        Cmd::Put { .. } => "--shares-put",
    };
    let at = match args.iter().position(|a| a == flag) {
        Some(i) => i,
        None => return Vec::new(),
    };
    let extra = match cmd {
        Cmd::List => 0,
        _ => 2,
    };
    (at..=(at + extra).min(args.len() - 1)).collect()
}

// Percent-encode a query-parameter value (everything but RFC 3986 unreserved).
pub fn qenc(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' =>
                out.push(b as char),
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

// Generic HTTP/1.1 request over the shared TLS config. `sink` streams a file
// response straight to disk (download); without it the body is returned.
// Returns (status, body-or-empty). Chunked responses are dechunked for JSON.
async fn http_call(
    tls: &Option<Arc<rustls::ClientConfig>>,
    base: &str,
    method: &str,
    path: &str,
    body: Option<Vec<u8>>,
    sink: Option<&Path>,
) -> Result<(u16, Vec<u8>), String> {
    let (scheme, rest) = base.split_once("://").ok_or_else(|| format!("unsupported base: {base}"))?;
    let (host, port_s) = rest.split_once(':').ok_or_else(|| format!("no port in base: {base}"))?;
    let port: u16 = port_s.parse().map_err(|e| format!("bad port in {base}: {e}"))?;

    let tcp = tokio::net::TcpStream::connect((host, port))
        .await
        .map_err(|e| format!("connect: {e}"))?;
    let mut sock: Box<dyn Sock> = match (scheme, tls) {
        ("https", Some(cfg)) => {
            let server_name = rustls::pki_types::ServerName::try_from(host.to_string())
                .map_err(|e| format!("bad server name {host}: {e}"))?;
            let conn = tokio_rustls::TlsConnector::from(Arc::clone(cfg))
                .connect(server_name, tcp)
                .await
                .map_err(|e| format!("tls handshake: {e}"))?;
            Box::new(conn)
        }
        ("http", _) => Box::new(tcp),
        _ => return Err(format!("https base without a client cert (use_tls off?): {base}")),
    };

    let mut head = format!(
        "{method} {path} HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\n"
    );
    if let Some(b) = &body {
        head += &format!(
            "content-type: application/octet-stream\r\ncontent-length: {}\r\n",
            b.len()
        );
    }
    head += "\r\n";
    sock.write_all(head.as_bytes()).await.map_err(|e| e.to_string())?;
    if let Some(b) = &body {
        sock.write_all(b).await.map_err(|e| e.to_string())?;
    }
    sock.flush().await.map_err(|e| e.to_string())?;

    // Read until the header block is complete, then stream/collect the body.
    let mut buf: Vec<u8> = Vec::with_capacity(8 * 1024);
    let mut header_end: Option<usize> = None;
    let mut out: Vec<u8> = Vec::new();
    let mut file: Option<std::fs::File> = sink.map(|p| {
        std::fs::File::create(p).map_err(|e| format!("create {}: {e}", p.display()))
    }).transpose()?;
    loop {
        let mut chunk = [0u8; 64 * 1024];
        let n = tokio::time::timeout(std::time::Duration::from_secs(300), sock.read(&mut chunk))
            .await
            .map_err(|_| "read timeout".to_string())?
            .map_err(|e| e.to_string())?;
        if n == 0 { break; }
        buf.extend_from_slice(&chunk[..n]);
        if header_end.is_none() {
            if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                header_end = Some(pos + 4);
                if let Some(f) = file.as_mut() {
                    f.write_all(&buf[pos + 4..]).map_err(|e| e.to_string())?;
                } else {
                    out.extend_from_slice(&buf[pos + 4..]);
                }
            }
        } else if let Some(f) = file.as_mut() {
            f.write_all(&chunk[..n]).map_err(|e| e.to_string())?;
        } else {
            out.extend_from_slice(&chunk[..n]);
        }
    }
    let head_txt = String::from_utf8_lossy(&buf[..header_end.ok_or("no http head")? - 4]).to_string();
    let status: u16 = head_txt
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .ok_or_else(|| format!("bad status line: {}", head_txt.lines().next().unwrap_or("")))?;
    Ok((status, out))
}

// --- REST surface for embedders (Task 1.4c desktop Files panel) -------------
// Thin typed wrappers over http_call; the CLI run() below and the Tauri app
// share them.

// One REST call against the hub. Returns the raw body on any status so the
// caller can decide; errors are transport-level only.
pub async fn rest(
    cfg: &Config,
    tls: &Option<Arc<rustls::ClientConfig>>,
    method: &str,
    path: &str,
    body: Option<Vec<u8>>,
) -> Result<(u16, Vec<u8>), String> {
    http_call(tls, &cfg.http_base(), method, path, body, None).await
}

// GET /shares → {"shares":[{name, rw, ...}]}
pub async fn list_shares(cfg: &Config, tls: &Option<Arc<rustls::ClientConfig>>) -> Result<Value, String> {
    let (code, body) = rest(cfg, tls, "GET", "/shares", None).await?;
    if code != 200 {
        return Err(format!("HTTP {code}: {}", String::from_utf8_lossy(&body)));
    }
    serde_json::from_slice(&body).map_err(|e| format!("bad /shares json: {e}"))
}

// GET /shares/:name/list?path=… → {"entries":[{name,size,isDir,...}]}
pub async fn list_files(
    cfg: &Config,
    tls: &Option<Arc<rustls::ClientConfig>>,
    share: &str,
    path: &str,
) -> Result<Value, String> {
    let p = format!("/shares/{}/list?path={}", share, qenc(path));
    let (code, body) = rest(cfg, tls, "GET", &p, None).await?;
    if code != 200 {
        return Err(format!("HTTP {code}: {}", String::from_utf8_lossy(&body)));
    }
    serde_json::from_slice(&body).map_err(|e| format!("bad share listing json: {e}"))
}

// GET /shares/:name/file?path=… streamed to `out`; returns the file size.
pub async fn download_file(
    cfg: &Config,
    tls: &Option<Arc<rustls::ClientConfig>>,
    share: &str,
    path: &str,
    out: &Path,
) -> Result<u64, String> {
    let p = format!("/shares/{}/file?path={}", share, qenc(path));
    let (code, _) = http_call(tls, &cfg.http_base(), "GET", &p, None, Some(out)).await?;
    if code != 200 {
        return Err(format!("HTTP {code} downloading {share}/{path}"));
    }
    Ok(std::fs::metadata(out).map(|m| m.len()).unwrap_or(0))
}

// PUT /shares/:name/file?path=… from a local file; returns the hub's body.
pub async fn upload_file(
    cfg: &Config,
    tls: &Option<Arc<rustls::ClientConfig>>,
    local: &Path,
    share: &str,
    path: &str,
) -> Result<String, String> {
    let data = std::fs::read(local).map_err(|e| format!("read {}: {e}", local.display()))?;
    let p = format!("/shares/{}/file?path={}", share, qenc(path));
    let (code, body) = rest(cfg, tls, "PUT", &p, Some(data)).await?;
    if code != 200 && code != 201 {
        return Err(format!("HTTP {code}: {}", String::from_utf8_lossy(&body)));
    }
    Ok(String::from_utf8_lossy(&body).trim().to_string())
}

// Run a parsed shares command against the hub. Returns the process exit code.
pub async fn run(cfg: &Config, tls: &Option<Arc<rustls::ClientConfig>>, cmd: Cmd) -> i32 {
    let base = cfg.http_base();
    let (code, msg) = match cmd {
        Cmd::List => match http_call(tls, &base, "GET", "/shares", None, None).await {
            Ok((200, body)) => (0, String::from_utf8_lossy(&body).to_string()),
            Ok((s, body)) => (1, format!("HTTP {s}: {}", String::from_utf8_lossy(&body))),
            Err(e) => (1, e),
        },
        Cmd::Get { remote, out } => {
            let (share, rel) = match remote.split_once('/') {
                Some((s, r)) => (s, r),
                None => (remote.as_str(), ""),
            };
            let p = format!("/shares/{}/file?path={}", share, qenc(rel));
            match http_call(tls, &base, "GET", &p, None, Some(Path::new(&out))).await {
                Ok((200, _)) => (0, format!("saved {} → {}", remote, out)),
                Ok((s, body)) => (1, format!("HTTP {s}: {}", String::from_utf8_lossy(&body))),
                Err(e) => (1, e),
            }
        }
        Cmd::Put { local, remote } => {
            let (share, rel) = match remote.split_once('/') {
                Some((s, r)) => (s, r),
                None => (remote.as_str(), ""),
            };
            match std::fs::read(&local) {
                Ok(data) => {
                    let p = format!("/shares/{}/file?path={}", share, qenc(rel));
                    match http_call(tls, &base, "PUT", &p, Some(data), None).await {
                        Ok((200, body)) => (0, format!("uploaded {local} → {remote}: {}",
                            String::from_utf8_lossy(&body).trim())),
                        Ok((s, body)) => (1, format!("HTTP {s}: {}", String::from_utf8_lossy(&body))),
                        Err(e) => (1, e),
                    }
                }
                Err(e) => (1, format!("read {local}: {e}")),
            }
        }
    };
    println!("[client] shares: {msg}");
    code
}

// Object-safe read+write over either a TCP or a TLS stream.
trait Sock: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send {}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> Sock for T {}
