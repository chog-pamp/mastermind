// mastermind-client — screen capture (Task 3.3, protocol v1.10)
//
// Backend detection at startup (first call to `shared()`):
//   (a) X11: DISPLAY set + `ffmpeg` (x11grab) → one MJPEG frame per capture,
//       geometry from `xdpyinfo` (omitted when unknown — ffmpeg detects it).
//       Fallback when ffmpeg is missing: `import -window root` (ImageMagick).
//   (b) wlroots Wayland: WAYLAND_DISPLAY set + `grim` → `grim -t jpeg -`.
//   (c) else no backend → the client does NOT advertise the `screen` cap and
//       the daemon ignores `screen_watch`.
//
// `capture()` returns (jpeg_bytes, w, h) where w/h are read back from the JPEG
// SOF header, so they always describe the actual payload. Frames are scaled
// to ≤1280 px wide (quality ~70) — the hub caps a base64 frame at ~300 KB.
//
// Override for tests: MIND_SCREEN_BACKEND = auto (default) | x11 | wayland | none.

use std::io::Write;
use std::sync::OnceLock;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum BackendKind {
    X11,
    Wayland,
    None,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Tool {
    Ffmpeg,
    Import,
    Grim,
}

pub struct Screen {
    kind: BackendKind,
    tool: Tool,
    display: Option<String>,
    wayland_display: Option<String>,
    geometry: Option<(u32, u32)>,
    reason: String,
}

pub const MAX_WIDTH: u32 = 1280;

impl Screen {
    /// Detect the best available capture backend.
    pub fn detect() -> Screen {
        let want = std::env::var("MIND_SCREEN_BACKEND").unwrap_or_default().to_lowercase();
        let display = std::env::var("DISPLAY").ok().filter(|d| !d.is_empty());
        let wl = std::env::var("WAYLAND_DISPLAY").ok().filter(|d| !d.is_empty());

        if want == "none" {
            return Screen::unavailable("disabled by MIND_SCREEN_BACKEND=none");
        }
        let force_x11 = want == "x11";
        let force_wayland = want == "wayland";

        // (a) X11 — ffmpeg x11grab (preferred) or ImageMagick `import`.
        if want != "wayland" {
            if let Some(d) = display.clone() {
                if have("ffmpeg") {
                    let geometry = x11_geometry(&d);
                    eprintln!(
                        "[client] screen backend: x11 (ffmpeg x11grab on DISPLAY={d}, geometry {})",
                        geometry
                            .map(|(w, h)| format!("{w}x{h}"))
                            .unwrap_or_else(|| "auto".into())
                    );
                    return Screen {
                        kind: BackendKind::X11,
                        tool: Tool::Ffmpeg,
                        display: Some(d),
                        wayland_display: None,
                        geometry,
                        reason: String::new(),
                    };
                }
                if have("import") {
                    eprintln!("[client] screen backend: x11 (import -window root on DISPLAY={d})");
                    let geometry = x11_geometry(&d);
                    return Screen {
                        kind: BackendKind::X11,
                        tool: Tool::Import,
                        display: Some(d),
                        wayland_display: None,
                        geometry,
                        reason: String::new(),
                    };
                }
                if force_x11 {
                    return Screen::unavailable("neither ffmpeg nor import found in PATH");
                }
            } else if force_x11 {
                return Screen::unavailable("DISPLAY is not set");
            }
        }

        // (b) wlroots Wayland — grim.
        if let Some(w) = wl.clone() {
            if have("grim") {
                eprintln!("[client] screen backend: wayland (grim on WAYLAND_DISPLAY={w})");
                return Screen {
                    kind: BackendKind::Wayland,
                    tool: Tool::Grim,
                    display: None,
                    wayland_display: Some(w),
                    geometry: None,
                    reason: String::new(),
                };
            }
            if force_wayland {
                return Screen::unavailable("grim not found in PATH");
            }
        } else if force_wayland {
            return Screen::unavailable("WAYLAND_DISPLAY is not set");
        }

        // (c) nothing.
        Screen::unavailable("no X11 display (ffmpeg/import) and no Wayland + grim")
    }

    fn unavailable(why: &str) -> Screen {
        Screen {
            kind: BackendKind::None,
            tool: Tool::Ffmpeg,
            display: None,
            wayland_display: None,
            geometry: None,
            reason: why.to_string(),
        }
    }

    pub fn kind(&self) -> BackendKind {
        self.kind
    }

    pub fn available(&self) -> bool {
        self.kind != BackendKind::None
    }

    /// Human-readable status for the desktop UI Connection card.
    pub fn describe(&self) -> String {
        match self.kind {
            BackendKind::X11 => match self.tool {
                Tool::Ffmpeg => "ready — X11 (ffmpeg x11grab)".into(),
                _ => "ready — X11 (import)".into(),
            },
            BackendKind::Wayland => "ready — Wayland (grim)".into(),
            BackendKind::None => format!("unavailable — {}", self.reason),
        }
    }

    /// Capture ONE frame: (jpeg bytes, width, height). Blocks for the duration
    /// of the capture process — call from `spawn_blocking`.
    pub fn capture(&self) -> Result<(Vec<u8>, u32, u32), String> {
        let jpeg = match self.kind {
            BackendKind::X11 => match self.tool {
                Tool::Import => self.capture_import()?,
                _ => self.capture_ffmpeg()?,
            },
            BackendKind::Wayland => self.capture_grim()?,
            BackendKind::None => return Err(format!("no screen backend ({})", self.reason)),
        };
        if jpeg.len() < 4 || jpeg[0] != 0xff || jpeg[1] != 0xd8 {
            return Err(format!("capture did not return a JPEG ({} bytes)", jpeg.len()));
        }
        let (w, h) = jpeg_dims(&jpeg).ok_or("JPEG has no SOF header")?;
        Ok((jpeg, w, h))
    }

    // ffmpeg -f x11grab -video_size WxH -i $DISPLAY -frames:v 1 -q:v 5 -f mjpeg pipe:1
    fn capture_ffmpeg(&self) -> Result<Vec<u8>, String> {
        let display = self.display.as_deref().unwrap_or(":0");
        let mut args: Vec<String> = vec![
            "-loglevel".into(), "error".into(),
            "-nostdin".into(),
            "-f".into(), "x11grab".into(),
        ];
        if let Some((w, h)) = self.geometry {
            args.push("-video_size".into());
            args.push(format!("{w}x{h}"));
        }
        args.push("-i".into());
        args.push(format!("{display}+0,0"));
        args.push("-frames:v".into());
        args.push("1".into());
        // ≤1280 px wide, keep the aspect ratio (h rounded to even).
        args.push("-vf".into());
        args.push(format!("scale=w='min({MAX_WIDTH},iw)':h=-2"));
        args.push("-q:v".into());
        args.push("5".into());
        args.push("-f".into());
        args.push("mjpeg".into());
        args.push("pipe:1".into());
        let out = run_capture("ffmpeg", &args, &[("DISPLAY", display)])?;
        Ok(out)
    }

    // import -window root -resize '1280x>' -quality 70 jpeg:-
    fn capture_import(&self) -> Result<Vec<u8>, String> {
        let display = self.display.as_deref().unwrap_or(":0");
        let args: Vec<String> = vec![
            "-window".into(), "root".into(),
            "-resize".into(), format!("{MAX_WIDTH}x>"),
            "-quality".into(), "70".into(),
            "jpeg:-".into(),
        ];
        run_capture("import", &args, &[("DISPLAY", display)])
    }

    // grim -t jpeg -   (downscaled through ffmpeg when wider than MAX_WIDTH)
    fn capture_grim(&self) -> Result<Vec<u8>, String> {
        let wl = self.wayland_display.as_deref().unwrap_or("");
        let args: Vec<String> = vec!["-t".into(), "jpeg".into(), "-".into()];
        let jpeg = run_capture("grim", &args, &[("WAYLAND_DISPLAY", wl)])?;
        match jpeg_dims(&jpeg) {
            Some((w, _)) if w > MAX_WIDTH && have("ffmpeg") => {
                let args: Vec<String> = vec![
                    "-loglevel".into(), "error".into(),
                    "-nostdin".into(),
                    "-i".into(), "pipe:0".into(),
                    "-vf".into(), format!("scale=w='min({MAX_WIDTH},iw)':h=-2"),
                    "-q:v".into(), "5".into(),
                    "-f".into(), "mjpeg".into(),
                    "pipe:1".into(),
                ];
                run_capture_with_stdin("ffmpeg", &args, &jpeg)
            }
            _ => Ok(jpeg),
        }
    }
}

/// Process-wide backend (detected once at first use).
pub fn shared() -> &'static Screen {
    static SHARED: OnceLock<Screen> = OnceLock::new();
    SHARED.get_or_init(Screen::detect)
}

pub fn describe() -> String {
    shared().describe()
}

pub fn available() -> bool {
    shared().available()
}

fn have(bin: &str) -> bool {
    if let Some(path) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path) {
            if dir.join(bin).is_file() {
                return true;
            }
        }
    }
    false
}

// `xdpyinfo` → "dimensions: 1280x1024 pixels". None when unavailable.
fn x11_geometry(display: &str) -> Option<(u32, u32)> {
    if !have("xdpyinfo") {
        return None;
    }
    let out = std::process::Command::new("xdpyinfo")
        .env("DISPLAY", display)
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    for line in text.lines() {
        let line = line.trim();
        if let Some(rest) = line.strip_prefix("dimensions:") {
            let dims = rest.trim().split_whitespace().next().unwrap_or("");
            let (w, h) = dims.split_once('x')?;
            return Some((w.parse().ok()?, h.parse().ok()?));
        }
    }
    None
}

fn run_capture(bin: &str, args: &[String], envs: &[(&str, &str)]) -> Result<Vec<u8>, String> {
    let mut cmd = std::process::Command::new(bin);
    cmd.args(args).stdin(std::process::Stdio::null());
    for (k, v) in envs {
        cmd.env(k, v);
    }
    let out = cmd.output().map_err(|e| format!("{bin} spawn: {e}"))?;
    if !out.status.success() {
        let err = String::from_utf8_lossy(&out.stderr);
        return Err(format!("{bin} failed: {}", err.trim().chars().take(200).collect::<String>()));
    }
    if out.stdout.is_empty() {
        return Err(format!("{bin} produced no output"));
    }
    Ok(out.stdout)
}

fn run_capture_with_stdin(bin: &str, args: &[String], input: &[u8]) -> Result<Vec<u8>, String> {
    let mut child = std::process::Command::new(bin)
        .args(args)
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .spawn()
        .map_err(|e| format!("{bin} spawn: {e}"))?;
    if let Some(mut stdin) = child.stdin.take() {
        // A closed pipe (ffmpeg exited early) is not fatal — read the result.
        let _ = stdin.write_all(input);
    }
    let out = child.wait_with_output().map_err(|e| format!("{bin} wait: {e}"))?;
    if !out.status.success() {
        let err = String::from_utf8_lossy(&out.stderr);
        return Err(format!("{bin} failed: {}", err.trim().chars().take(200).collect::<String>()));
    }
    if out.stdout.is_empty() {
        return Err(format!("{bin} produced no output"));
    }
    Ok(out.stdout)
}

// Width/height from the JPEG SOF0/SOF1/SOF2 marker (0xFFC0..0xFFC3).
pub fn jpeg_dims(jpeg: &[u8]) -> Option<(u32, u32)> {
    if jpeg.len() < 4 || jpeg[0] != 0xff || jpeg[1] != 0xd8 {
        return None;
    }
    let mut i = 2usize;
    while i + 3 < jpeg.len() {
        if jpeg[i] != 0xff {
            i += 1;
            continue;
        }
        let marker = jpeg[i + 1];
        // Standalone markers (no length field).
        if marker == 0xd8 || marker == 0x01 || (0xd0..=0xd7).contains(&marker) || marker == 0xff {
            i += if marker == 0xff { 1 } else { 2 };
            continue;
        }
        if marker == 0xd9 || marker == 0xda {
            break; // EOI / start of scan — no SOF before the entropy data
        }
        let len = ((jpeg[i + 2] as usize) << 8) | jpeg[i + 3] as usize;
        if len < 2 {
            return None;
        }
        if matches!(marker, 0xc0 | 0xc1 | 0xc2 | 0xc3) && i + 9 <= jpeg.len() {
            let h = ((jpeg[i + 5] as u32) << 8) | jpeg[i + 6] as u32;
            let w = ((jpeg[i + 7] as u32) << 8) | jpeg[i + 8] as u32;
            if w > 0 && h > 0 {
                return Some((w, h));
            }
            return None;
        }
        i += 2 + len;
    }
    None
}
