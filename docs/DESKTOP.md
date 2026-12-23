# Mastermind desktop client (Task 1.4c)

The desktop client is a **Tauri v2 shell on the Rust core** (`client/` crate —
the same lib the pm2 `mastermind-rig` daemon runs; no forked logic). UI is
plain HTML/CSS/JS (leo's decision: no framework in the webview), dark
Operate-mode theme mirroring the phone.

## Identity flow (workstation enrollment, no camera needed)

1. **Phone**: Mastermind app → Fleet → **Enroll new device** → id
   `workstation` → **Create QR** → tap **Copy bundle** (v0.11.0+).
2. **Get the bundle text onto the workstation** — any channel works (Signal
   saved messages, `scp`, paste). It is **SINGLE-USE and expires after 15
   minutes**, so do this right after enrolling.
3. **Workstation**:
   ```sh
   mastermind-client enroll bundle.txt     # '-' reads stdin instead
   # → writes ~/.config/mastermind/{client.toml,workstation.crt,
   #   workstation.key,ca.crt} (key chmod 600)
   mastermind-client serve                 # headless, OR
   mastermind-desktop                      # the Tauri app (same identity)
   ```
4. The device row appears under **Fleet** on the phone as soon as hello_ok
   lands.

`enroll` never touches the network and never starts a daemon — enrollment and
serving are separate steps, and an enrolled-but-unused config sits quietly
(no restart loop, nothing registered as a service).

## What the app does

| Section  | Source of truth |
|----------|-----------------|
| Connection | daemon status events (starting → connecting → online → reconnecting) |
| Fleet    | `GET /devices` over mTLS via `daemon::fetch_devices` |
| Clipboard | the embedded daemon's 2 s poll auto-push + inbound auto-apply (sha-256 echo guard, PROTOCOL.md v1.5) — needs `wl-copy`/`wl-paste` or `xclip` on the workstation |
| Rig commands | preset catalog pushed by the hub after hello_ok → `cmd_up` over the daemon's live WS; results via `ack_up` events |
| Files    | shares REST (`GET /shares`, `/shares/:name/list`, file GET/PUT/DELETE) into `shares.rs` |

Trust/Enroll UI is deliberately **not** in v0.1.0: the workstation enrolls via
CLI and `can_enroll` stays `false` for it (Task 1.5 territory).

## Build

```sh
cd desktop && npx @tauri-apps/cli build   # needs libwebkit2gtk-4.1-dev etc.
```
Artifacts: `desktop/src-tauri/target/release/bundle/{deb,appimage}/`.

Config path: `~/.config/mastermind/client.toml` (written by `enroll`), cache
at `~/.local/share/mastermind/cache.db`.

## Remote input (v0.2.0 / protocol v1.9)

The desktop app (and the headless `mastermind-client serve` daemon) injects
pointer/keyboard events relayed from the phone. The backend is detected once
at startup:

1. `/dev/uinput` writable → a kernel evdev virtual device ("Mastermind
   Virtual Input") — works on X11 **and** Wayland.
2. else `DISPLAY` set and `xdotool` installed → XTEST via xdotool (X11/Xvfb).
3. else no backend → the client does NOT advertise the `input` capability and
   the desktop Connection card shows "Remote input: unavailable".

The Connection card shows "Remote input: ready — uinput virtual device" or
"… — XTEST via xdotool" when a backend is active.

### One-time workstation setup for uinput (recommended)

```sh
# 1) load the module now and at boot
sudo modprobe uinput
echo uinput | sudo tee /etc/modules-load.d/uinput.conf

# 2) udev rule: /dev/uinput group input, mode 0660
echo 'SUBSYSTEM=="misc", KERNEL=="uinput", GROUP="input", MODE="0660"' \
  | sudo tee /etc/udev/rules.d/60-mastermind-uinput.rules
sudo udevadm control --reload-rules && sudo udevadm trigger /dev/uinput

# 3) your user in the input group (re-login afterwards)
sudo usermod -aG input "$USER"
```

Test override (used by the rig test): `MIND_INPUT_BACKEND=uinput|xtest|none`.
On X11 without uinput, `sudo apt install xdotool` is enough (no udev rule).

## Screen streaming (v0.2.1, protocol v1.10)

The desktop client captures its own screen while a phone is watching it and
relays JPEG frames through the hub. Capture backends, detected at startup:

1. X11 — `DISPLAY` set and `ffmpeg` present → `ffmpeg -f x11grab` (geometry
   from `xdpyinfo`, omitted when unknown); if `ffmpeg` is missing, ImageMagick
   `import -window root` is used instead.
2. wlroots Wayland — `WAYLAND_DISPLAY` set and `grim` installed → `grim -t jpeg -`.
3. else no backend → the client does NOT advertise the `screen` capability, the
   Connection card shows "Screen streaming: unavailable — …" and `screen_watch`
   from the hub is ignored.

While watched: ≤5 fps, JPEG ≤1280 px wide at quality ~70. Idle (nobody
subscribed): no capture process runs at all. The Connection card shows
"Screen streaming: ready — X11 (ffmpeg x11grab)" / "… — Wayland (grim)".

Test override: `MIND_SCREEN_BACKEND=auto|x11|wayland|none`.
On X11 the only dependency is `ffmpeg` (already present on the rig);
`xdpyinfo` (x11-utils) is optional. On wlroots install `grim`.

Nothing needs to be installed or granted beyond that — there is no portal
prompt, because the client reads the display directly as your user.
