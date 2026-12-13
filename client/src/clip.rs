// Task 1.8 — desktop clipboard write backend (Wayland wl-copy, X11 xclip).
//
// Discovery happens lazily on every clip write (sessions come and go), but
// the STARTUP probe is what gets logged once so the operator knows which
// backend is active:
//   1. Wayland: wl-copy + WAYLAND_DISPLAY from the env, else any wayland-*
//      socket found in $XDG_RUNTIME_DIR (pm2 sets XDG_RUNTIME_DIR but not
//      WAYLAND_DISPLAY, so the socket scan is the normal path here).
//   2. X11 fallback: xclip + DISPLAY from the env, else the first socket in
//      /tmp/.X11-unix (Xvfb displays count — they accept clipboard writes).
//   3. Neither usable → the caller logs a clear warning ONCE and no-ops.
use std::path::Path;

#[derive(Debug, PartialEq, Clone)]
pub struct Backend {
    pub program: &'static str, // "wl-copy" or "xclip"
    pub wayland: bool,
    pub display: String, // WAYLAND_DISPLAY value or ":N" for X11
}

fn which(name: &str) -> bool {
    let Ok(path) = std::env::var("PATH") else { return false };
    path.split(':').any(|dir| {
        !dir.is_empty() && Path::new(dir).join(name).is_file()
    })
}

// WAYLAND_DISPLAY from env, else the first wayland-* socket in XDG_RUNTIME_DIR.
fn wayland_display() -> Option<String> {
    if let Ok(d) = std::env::var("WAYLAND_DISPLAY") {
        if !d.is_empty() {
            return Some(d);
        }
    }
    let dir = std::env::var("XDG_RUNTIME_DIR").ok()?;
    let mut hits: Vec<String> = std::fs::read_dir(&dir)
        .ok()?
        .flatten()
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|n| n.starts_with("wayland-") && !n.ends_with(".lock"))
        .collect();
    hits.sort();
    hits.into_iter().next()
}

// DISPLAY from env, else the first socket in /tmp/.X11-unix → ":N".
fn x_display() -> Option<String> {
    if let Ok(d) = std::env::var("DISPLAY") {
        if !d.is_empty() {
            return Some(d);
        }
    }
    let mut nums: Vec<u32> = std::fs::read_dir("/tmp/.X11-unix")
        .ok()?
        .flatten()
        .filter_map(|e| e.file_name().into_string().ok())
        .filter_map(|n| n.strip_prefix("X")?.parse::<u32>().ok())
        .collect();
    nums.sort_unstable();
    nums.first().map(|n| format!(":{n}"))
}

// Which backend would run right now? None = no usable desktop session.
pub fn discover() -> Option<Backend> {
    if which("wl-copy") {
        if let Some(d) = wayland_display() {
            return Some(Backend { program: "wl-copy", wayland: true, display: d });
        }
    }
    if which("xclip") {
        if let Some(d) = x_display() {
            return Some(Backend { program: "xclip", wayland: false, display: d });
        }
    }
    None
}

// One-line status for the startup log ("clip backend: …" / "none").
pub fn describe() -> String {
    match discover() {
        Some(b) if b.wayland => format!("wl-copy (WAYLAND_DISPLAY={})", b.display),
        Some(b) => format!("xclip (DISPLAY={})", b.display),
        None => "NONE — no wayland/X display found; inbound clips will be logged and dropped".into(),
    }
}

// Display env for shell commands that need the desktop session (e.g. the
// hub's `clip-read` preset running wl-paste/xclip). Only sets keys the child
// does not already have.
pub fn display_env() -> Vec<(String, String)> {
    match discover() {
        Some(b) if b.wayland => {
            let mut v = vec![("WAYLAND_DISPLAY".into(), b.display)];
            if let Ok(dir) = std::env::var("XDG_RUNTIME_DIR") {
                v.push(("XDG_RUNTIME_DIR".into(), dir));
            }
            v
        }
        Some(b) => vec![("DISPLAY".into(), b.display)],
        None => Vec::new(),
    }
}

// Write text to the desktop clipboard. Returns Err(reason) when no backend
// exists or the spawned tool failed — the caller logs it, never crashes.
pub async fn write(text: &str) -> Result<&'static str, String> {
    let b = discover().ok_or_else(|| "no clipboard backend (no wayland/X display)".to_string())?;
    let mut cmd = tokio::process::Command::new(b.program);
    if b.wayland {
        cmd.env("WAYLAND_DISPLAY", &b.display);
        if let Ok(dir) = std::env::var("XDG_RUNTIME_DIR") {
            cmd.env("XDG_RUNTIME_DIR", dir);
        }
        cmd.arg(text); // wl-copy takes the text as an argument, stays resident
    } else {
        cmd.env("DISPLAY", &b.display)
            .args(["-selection", "clipboard", "-i"])
            .stdin(std::process::Stdio::piped());
        cmd.stdout(std::process::Stdio::null());
        cmd.stderr(std::process::Stdio::null());
    }
    let mut child = cmd.spawn().map_err(|e| format!("spawn {}: {e}", b.program))?;
    if !b.wayland {
        // xclip -i: feed text on stdin; it daemonizes and the parent exits 0.
        use tokio::io::AsyncWriteExt;
        let mut stdin = child.stdin.take().ok_or("xclip stdin unavailable")?;
        stdin.write_all(text.as_bytes()).await.map_err(|e| format!("xclip stdin: {e}"))?;
        stdin.shutdown().await.map_err(|e| format!("xclip stdin close: {e}"))?;
        drop(stdin);
        match tokio::time::timeout(std::time::Duration::from_secs(5), child.wait()).await {
            Ok(Ok(st)) if st.success() => {}
            Ok(Ok(st)) => return Err(format!("xclip exited {st}")),
            Ok(Err(e)) => return Err(format!("xclip wait: {e}")),
            Err(_) => return Err("xclip timed out".into()),
        }
    }
    Ok(b.program)
}
