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
