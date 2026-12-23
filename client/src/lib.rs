// mastermind-client — library crate (Task 1.4c)
//
// Everything the daemon used to keep private now lives here so the Tauri
// desktop app (desktop/src-tauri) can reuse the SAME connection/clip/shares
// code instead of shelling out: config, offline cache, the WS daemon loop,
// clipboard backends, the shares REST client, and the `enroll` bundle decoder.
//
// Entry points for embedders:
//   config::Config::load          — TOML config
//   daemon::serve(cfg, cache, st) — reconnect loop forever (or run one session)
//   DaemonState                   — shared status/presets/tx + broadcast events
//   shares::*                     — REST list/get/put over the same mTLS identity
//   enroll::decode_bundle         — MM1. enrollment bundle → written identity
//   input::shared()               — remote input injection (uinput / XTEST)

pub mod cache;
pub mod clip;
pub mod config;
pub mod daemon;
pub mod enroll;
pub mod input;
pub mod screen;
pub mod shares;

pub use config::Config;
pub use daemon::{Event, Preset, Tx};
