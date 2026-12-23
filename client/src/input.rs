// mastermind-client — remote input injection (Task 3.2, protocol v1.9)
//
// Backend detection at startup (first call to `shared()`):
//   (a) /dev/uinput writable → evdev virtual mouse+keyboard (kernel level,
//       works on X11 AND Wayland). Primary.
//   (b) else DISPLAY set and `xdotool` present → XTEST via xdotool (X11/Xvfb).
//   (c) else no backend → the client does NOT advertise the `input` cap.
//
// `apply(&frame)` takes an `input_evt` frame and injects one event:
//   move {dx,dy} · click {button} · scroll {dy} · key {key, mods[]} · text {text}
// The daemon replies `input_ack {id, ok}` (with `error` on failure).
//
// Override for tests: MIND_INPUT_BACKEND = auto (default) | uinput | xtest | none.

use serde_json::Value;
use std::io::Write;
use std::sync::OnceLock;

// --- linux input constants ---------------------------------------------------

const EV_SYN: u16 = 0;
const EV_KEY: u16 = 1;
const EV_REL: u16 = 2;

const REL_X: u16 = 0;
const REL_Y: u16 = 1;
const REL_WHEEL: u16 = 8;

const BTN_LEFT: u16 = 272;
const BTN_RIGHT: u16 = 273;
const BTN_MIDDLE: u16 = 274;

// ioctl numbers (x86_64/arm64: _IOW('U', nr, size))
const UI_DEV_CREATE: libc::c_ulong = 0x5501;
const UI_DEV_SETUP: libc::c_ulong = 0x405c_5503; // _IOW('U', 3, struct uinput_setup) — 92 bytes
const UI_SET_EVBIT: libc::c_ulong = 0x4004_5564; // _IOW('U', 100, int)
const UI_SET_KEYBIT: libc::c_ulong = 0x4004_5565; // _IOW('U', 101, int)
const UI_SET_RELBIT: libc::c_ulong = 0x4004_5566; // _IOW('U', 102, int)

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum BackendKind {
    Uinput,
    Xtest,
    None,
}

pub struct Input {
    kind: BackendKind,
    uinput: Option<std::sync::Mutex<std::fs::File>>,
    display: Option<String>,
    reason: String,
}

impl Input {
    /// Detect the best available injection backend.
    pub fn detect() -> Input {
        let want = std::env::var("MIND_INPUT_BACKEND").unwrap_or_default().to_lowercase();
        let display = std::env::var("DISPLAY").ok().filter(|d| !d.is_empty());
        let force_uinput = want == "uinput";
        let force_xtest = want == "xtest";

        if want == "none" {
            return Input::unavailable("disabled by MIND_INPUT_BACKEND=none");
        }

        // (a) /dev/uinput — kernel-level, X11 + Wayland.
        if want != "xtest" {
            match open_uinput() {
                Ok(f) => {
                    eprintln!("[client] input backend: uinput (/dev/uinput)");
                    return Input {
                        kind: BackendKind::Uinput,
                        uinput: Some(std::sync::Mutex::new(f)),
                        display,
                        reason: String::new(),
                    };
                }
                Err(e) => {
                    if force_uinput {
                        eprintln!("[client] input backend: uinput requested but failed: {e}");
                        return Input::unavailable(&e);
                    }
                    // fall through to XTEST
                    let _ = e;
                }
            }
        }

        // (b) XTEST via xdotool (needs DISPLAY + the binary).
        if let Some(d) = display.clone() {
            if xdotool_present() {
                eprintln!("[client] input backend: xtest (xdotool on DISPLAY={d})");
                return Input {
                    kind: BackendKind::Xtest,
                    uinput: None,
                    display: Some(d),
                    reason: String::new(),
                };
            }
            if force_xtest {
                return Input::unavailable("xdotool not found in PATH");
            }
        } else if force_xtest {
            return Input::unavailable("DISPLAY is not set");
        }

        // (c) nothing.
        Input::unavailable("no /dev/uinput access and no DISPLAY+xdotool")
    }

    fn unavailable(why: &str) -> Input {
        Input {
            kind: BackendKind::None,
            uinput: None,
            display: None,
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
            BackendKind::Uinput => "ready — uinput virtual device".into(),
            BackendKind::Xtest => "ready — XTEST via xdotool".into(),
            BackendKind::None => format!("unavailable — {}", self.reason),
        }
    }

    /// Apply one `input_evt` frame (kind + fields). Never panics; errors are
    /// returned to the caller for the `input_ack { ok:false, error }` reply.
    pub fn apply(&self, frame: &Value) -> Result<(), String> {
        let kind = frame.get("kind").and_then(|k| k.as_str()).unwrap_or("");
        match self.kind {
            BackendKind::Uinput => {
                let f = self.uinput.as_ref().ok_or("uinput backend missing")?;
                let mut f = f.lock().map_err(|_| "uinput lock poisoned".to_string())?;
                apply_uinput(&mut f, kind, frame)
            }
            BackendKind::Xtest => apply_xtest(self.display.as_deref().unwrap_or(""), kind, frame),
            BackendKind::None => Err(format!("no input backend ({})", self.reason)),
        }
    }
}

/// Process-wide backend (detected once at first use).
pub fn shared() -> &'static Input {
    static SHARED: OnceLock<Input> = OnceLock::new();
    SHARED.get_or_init(Input::detect)
}

pub fn describe() -> String {
    shared().describe()
}

pub fn available() -> bool {
    shared().available()
}

fn xdotool_present() -> bool {
    if let Some(path) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path) {
            if dir.join("xdotool").is_file() {
                return true;
            }
        }
    }
    false
}

// --- uinput ------------------------------------------------------------------

fn open_uinput() -> Result<std::fs::File, String> {
    use std::os::unix::io::AsRawFd;
    let f = std::fs::OpenOptions::new()
        .write(true)
        .open("/dev/uinput")
        .map_err(|e| format!("/dev/uinput not writable: {e}"))?;
    let fd = f.as_raw_fd();
    unsafe {
        let set = |req: libc::c_ulong, val: libc::c_int| -> Result<(), String> {
            if libc::ioctl(fd, req as _, val as libc::c_int) < 0 {
                Err(format!(
                    "ioctl 0x{req:x} failed: {}",
                    std::io::Error::last_os_error()
                ))
            } else {
                Ok(())
            }
        };
        set(UI_SET_EVBIT, EV_KEY as libc::c_int)?;
        set(UI_SET_EVBIT, EV_REL as libc::c_int)?;
        set(UI_SET_EVBIT, EV_SYN as libc::c_int)?;
        for k in 1..=0x2ff {
            set(UI_SET_KEYBIT, k)?;
        }
        for r in [REL_X, REL_Y, REL_WHEEL] {
            set(UI_SET_RELBIT, r as libc::c_int)?;
        }
        // struct uinput_setup { struct input_id {u16 bus,vendor,product,version};
        //                       char name[80]; __u32 ff_effects_max; }
        let mut setup = [0u8; 92];
        setup[0..2].copy_from_slice(&0x03u16.to_le_bytes()); // BUS_USB
        setup[2..4].copy_from_slice(&0x1d6bu16.to_le_bytes());
        setup[4..6].copy_from_slice(&0x0101u16.to_le_bytes());
        setup[6..8].copy_from_slice(&1u16.to_le_bytes());
        let name = b"Mastermind Virtual Input";
        setup[8..8 + name.len()].copy_from_slice(name);
        if libc::ioctl(fd, UI_DEV_SETUP as _, setup.as_ptr()) < 0 {
            return Err(format!(
                "UI_DEV_SETUP failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        if libc::ioctl(fd, UI_DEV_CREATE as _) < 0 {
            return Err(format!(
                "UI_DEV_CREATE failed: {}",
                std::io::Error::last_os_error()
            ));
        }
    }
    // The kernel needs a beat to register the device node before events land.
    std::thread::sleep(std::time::Duration::from_millis(200));
    Ok(f)
}

// struct input_event on 64-bit: timeval(16) + type u16 + code u16 + value i32.
fn write_event(f: &mut std::fs::File, typ: u16, code: u16, value: i32) -> Result<(), String> {
    let mut buf = [0u8; 24];
    buf[16..18].copy_from_slice(&typ.to_le_bytes());
    buf[18..20].copy_from_slice(&code.to_le_bytes());
    buf[20..24].copy_from_slice(&value.to_le_bytes());
    f.write_all(&buf).map_err(|e| format!("uinput write: {e}"))?;
    Ok(())
}

fn syn(f: &mut std::fs::File) -> Result<(), String> {
    write_event(f, EV_SYN, 0, 0)
}

fn key_tap(f: &mut std::fs::File, code: u16, mods: &[u16]) -> Result<(), String> {
    for m in mods {
        write_event(f, EV_KEY, *m, 1)?;
    }
    write_event(f, EV_KEY, code, 1)?;
    write_event(f, EV_KEY, code, 0)?;
    for m in mods.iter().rev() {
        write_event(f, EV_KEY, *m, 0)?;
    }
    syn(f)
}

fn apply_uinput(f: &mut std::fs::File, kind: &str, frame: &Value) -> Result<(), String> {
    let int = |k: &str| frame.get(k).and_then(|v| v.as_i64()).unwrap_or(0);
    match kind {
        "move" => {
            let (dx, dy) = (int("dx") as i32, int("dy") as i32);
            write_event(f, EV_REL, REL_X, dx)?;
            write_event(f, EV_REL, REL_Y, dy)?;
            syn(f)
        }
        "click" => {
            let code = match int("button") {
                1 => BTN_LEFT,
                2 => BTN_RIGHT,
                3 => BTN_MIDDLE,
                b => return Err(format!("unsupported button {b}")),
            };
            write_event(f, EV_KEY, code, 1)?;
            write_event(f, EV_KEY, code, 0)?;
            syn(f)
        }
        "scroll" => {
            let dy = int("dy") as i32;
            // dy > 0 = scroll down (wheel down = negative REL_WHEEL).
            let n = dy.abs().min(50).max(1);
            for _ in 0..n {
                write_event(f, EV_REL, REL_WHEEL, if dy > 0 { -1 } else { 1 })?;
                syn(f)?;
            }
            Ok(())
        }
        "key" => {
            let name = frame.get("key").and_then(|v| v.as_str()).unwrap_or("");
            let code = keycode(name).ok_or_else(|| format!("unknown key: {name}"))?;
            let mut mods = Vec::new();
            if let Some(arr) = frame.get("mods").and_then(|v| v.as_array()) {
                for m in arr {
                    if let Some(s) = m.as_str() {
                        mods.push(modcode(s).ok_or_else(|| format!("unknown modifier: {s}"))?);
                    }
                }
            }
            key_tap(f, code, &mods)
        }
        "text" => {
            let text = frame.get("text").and_then(|v| v.as_str()).unwrap_or("");
            for ch in text.chars() {
                match char_key(ch) {
                    Some((code, shift)) => {
                        let mods: &[u16] = if shift { &[KEY_LEFTSHIFT] } else { &[] };
                        key_tap(f, code, mods)?;
                    }
                    None => { /* unmappable char (non-ASCII) — skip */ }
                }
            }
            Ok(())
        }
        other => Err(format!("unknown input kind: {other}")),
    }
}

// --- XTEST via xdotool -------------------------------------------------------

fn apply_xtest(display: &str, kind: &str, frame: &Value) -> Result<(), String> {
    let int = |k: &str| frame.get(k).and_then(|v| v.as_i64()).unwrap_or(0);
    let run = |args: &[String]| -> Result<(), String> {
        let out = std::process::Command::new("xdotool")
            .env("DISPLAY", display)
            .args(args)
            .output()
            .map_err(|e| format!("xdotool spawn: {e}"))?;
        if out.status.success() {
            Ok(())
        } else {
            Err(format!(
                "xdotool failed: {}",
                String::from_utf8_lossy(&out.stderr).trim()
            ))
        }
    };
    match kind {
        "move" => run(&[
            "mousemove_relative".into(),
            "--".into(),
            int("dx").to_string(),
            int("dy").to_string(),
        ]),
        "click" => {
            let b = int("button");
            if ![1, 2, 3].contains(&b) {
                return Err(format!("unsupported button {b}"));
            }
            run(&["click".into(), b.to_string()])
        }
        "scroll" => {
            let dy = int("dy");
            // dy > 0 = scroll down → wheel button 5; dy < 0 → button 4.
            let button = if dy > 0 { "5" } else { "4" };
            let n = dy.abs().min(50).max(1);
            for _ in 0..n {
                run(&["click".into(), button.into()])?;
            }
            Ok(())
        }
        "key" => {
            let name = frame.get("key").and_then(|v| v.as_str()).unwrap_or("");
            if keycode(name).is_none() {
                return Err(format!("unknown key: {name}"));
            }
            let mut combo = String::new();
            if let Some(arr) = frame.get("mods").and_then(|v| v.as_array()) {
                for m in arr {
                    if let Some(s) = m.as_str() {
                        let xkb = match s.to_lowercase().as_str() {
                            "ctrl" | "control" | "control_l" => "ctrl",
                            "shift" | "shift_l" => "shift",
                            "alt" | "alt_l" => "alt",
                            "meta" | "super" | "win" | "super_l" => "super",
                            other => return Err(format!("unknown modifier: {other}")),
                        };
                        combo.push_str(xkb);
                        combo.push('+');
                    }
                }
            }
            combo.push_str(name);
            run(&["key".into(), combo])
        }
        "text" => {
            let text = frame.get("text").and_then(|v| v.as_str()).unwrap_or("");
            if text.is_empty() {
                return Ok(());
            }
            run(&[
                "type".into(),
                "--delay".into(),
                "12".into(),
                "--".into(),
                text.into(),
            ])
        }
        other => Err(format!("unknown input kind: {other}")),
    }
}

// --- xkb key names → linux keycodes -----------------------------------------

const KEY_LEFTSHIFT: u16 = 42;

fn modcode(s: &str) -> Option<u16> {
    match s.to_lowercase().as_str() {
        "ctrl" | "control" | "control_l" => Some(29),
        "control_r" => Some(97),
        "shift" | "shift_l" => Some(KEY_LEFTSHIFT),
        "shift_r" => Some(54),
        "alt" | "alt_l" => Some(56),
        "alt_r" => Some(100),
        "meta" | "super" | "win" | "super_l" => Some(125),
        "super_r" => Some(126),
        _ => None,
    }
}

fn keycode(name: &str) -> Option<u16> {
    // letters: KEY_A=30 … KEY_Z=44 (not contiguous with Q..P; map explicitly)
    let letters: [(&str, u16); 26] = [
        ("a", 30), ("b", 48), ("c", 46), ("d", 32), ("e", 18), ("f", 33),
        ("g", 34), ("h", 35), ("i", 23), ("j", 36), ("k", 37), ("l", 38),
        ("m", 50), ("n", 49), ("o", 24), ("p", 25), ("q", 16), ("r", 19),
        ("s", 31), ("t", 20), ("u", 22), ("v", 47), ("w", 17), ("x", 45),
        ("y", 21), ("z", 44),
    ];
    let lower = name.to_lowercase();
    for (l, c) in letters {
        if lower == l {
            return Some(c);
        }
    }
    if name.len() == 1 {
        let ch = name.chars().next().unwrap();
        if ch.is_ascii_digit() {
            return Some(match ch {
                '1' => 2, '2' => 3, '3' => 4, '4' => 5, '5' => 6,
                '6' => 7, '7' => 8, '8' => 9, '9' => 10, '0' => 11,
                _ => return None,
            });
        }
    }
    Some(match name {
        "Return" | "Enter" | "KP_Enter" => 28,
        "Escape" | "Esc" => 1,
        "BackSpace" | "Backspace" => 14,
        "Tab" => 15,
        "space" | "Space" => 57,
        "Up" => 103,
        "Down" => 108,
        "Left" => 105,
        "Right" => 106,
        "Home" => 102,
        "End" => 107,
        "Page_Up" | "Prior" => 104,
        "Page_Down" | "Next" => 109,
        "Insert" => 110,
        "Delete" | "Del" => 111,
        "minus" => 12,
        "equal" => 13,
        "bracketleft" => 26,
        "bracketright" => 27,
        "backslash" => 43,
        "semicolon" => 39,
        "apostrophe" => 40,
        "grave" => 41,
        "comma" => 51,
        "period" => 52,
        "slash" => 53,
        "Caps_Lock" => 58,
        "F1" => 59, "F2" => 60, "F3" => 61, "F4" => 62,
        "F5" => 63, "F6" => 64, "F7" => 65, "F8" => 66,
        "F9" => 67, "F10" => 68, "F11" => 87, "F12" => 88,
        "Control_L" | "Control" => 29,
        "Control_R" => 97,
        "Shift_L" | "Shift" => 42,
        "Shift_R" => 54,
        "Alt_L" | "Alt" => 56,
        "Alt_R" => 100,
        "Super_L" | "Super" => 125,
        "Super_R" => 126,
        _ => return None,
    })
}

// ASCII char → (keycode, needs_shift) for the uinput text path.
fn char_key(ch: char) -> Option<(u16, bool)> {
    if ch == '\n' {
        return Some((28, false));
    }
    if ch == '\t' {
        return Some((15, false));
    }
    if ch.is_ascii_lowercase() {
        return keycode(&ch.to_string()).map(|c| (c, false));
    }
    if ch.is_ascii_uppercase() {
        return keycode(&ch.to_string().to_lowercase()).map(|c| (c, true));
    }
    if ch.is_ascii_digit() {
        return keycode(&ch.to_string()).map(|c| (c, false));
    }
    let shifted = match ch {
        '!' => ("1", true), '@' => ("2", true), '#' => ("3", true),
        '$' => ("4", true), '%' => ("5", true), '^' => ("6", true),
        '&' => ("7", true), '*' => ("8", true), '(' => ("9", true),
        ')' => ("0", true), '_' => ("minus", true), '+' => ("equal", true),
        '{' => ("bracketleft", true), '}' => ("bracketright", true),
        '|' => ("backslash", true), ':' => ("semicolon", true),
        '"' => ("apostrophe", true), '~' => ("grave", true),
        '<' => ("comma", true), '>' => ("period", true),
        '?' => ("slash", true), ' ' => ("space", false),
        '-' => ("minus", false), '=' => ("equal", false),
        '[' => ("bracketleft", false), ']' => ("bracketright", false),
        '\\' => ("backslash", false), ';' => ("semicolon", false),
        '\'' => ("apostrophe", false), '`' => ("grave", false),
        ',' => ("comma", false), '.' => ("period", false),
        '/' => ("slash", false),
        _ => return None,
    };
    keycode(shifted.0).map(|c| (c, shifted.1))
}
