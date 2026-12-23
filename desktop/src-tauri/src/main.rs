// Mastermind desktop — Tauri v2 shell on the Rust core (Task 1.4c).
//
// The webview is plain HTML/CSS/JS (ui/) — leo's decision: no framework.
// This process embeds the SAME mastermind-client lib the pm2 rig daemon runs:
//
//   daemon::serve(cfg, cache, st)   — hello/hb/ack/cmd, presets, clip
//                                     auto-sync (2 s poll, echo guard),
//                                     /devices snapshot into the cache
//   shares::*                       — Files panel REST (list/download/upload)
//   DaemonState                     — status/presets/active WS writer; the
//                                     broadcast pump forwards every daemon
//                                     Event to the webview as a `mm` event.
//
// No Trust/Enroll UI in v0.1.0: the workstation enrolls via the CLI
// (`mastermind-client enroll bundle.txt`) and this app just reads
// ~/.config/mastermind/client.toml at startup. If it's missing, the UI shows
// the enroll instructions instead of the panels.

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use mastermind_client::cache::Cache;
use mastermind_client::config::Config;
use mastermind_client::daemon::{self, DaemonState};
use mastermind_client::{enroll, shares};
use serde::Serialize;
use serde_json::Value;
use std::path::PathBuf;
use std::sync::Arc;
use tauri::{Emitter, Manager, State};
use tauri_plugin_dialog::DialogExt;

struct App {
    cfg: Option<Config>,
    st: Arc<DaemonState>,
    tls: Option<Arc<rustls::ClientConfig>>,
}

impl App {
    fn cfg(&self) -> Result<&Config, String> {
        self.cfg.as_ref().ok_or_else(|| {
            "not enrolled — run `mastermind-client enroll <bundle.txt>` first (see the Enroll card)"
                .to_string()
        })
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Snapshot {
    enrolled: bool,
    status: String,
    device_id: String,
    hub_url: String,
    presets: Vec<daemon::Preset>,
    clip_backend: String,
    input_backend: String,
    input_ready: bool,
    screen_backend: String,
    screen_ready: bool,
    config_path: String,
}

#[tauri::command]
fn snapshot(state: State<'_, App>) -> Snapshot {
    match state.cfg.as_ref() {
        Some(cfg) => Snapshot {
            enrolled: true,
            status: state.st.status(),
            device_id: cfg.device_id.clone(),
            hub_url: cfg.hub_url.clone(),
            presets: state.st.presets(),
            clip_backend: mastermind_client::clip::describe(),
            input_backend: mastermind_client::input::describe(),
            input_ready: mastermind_client::input::available(),
            screen_backend: mastermind_client::screen::describe(),
            screen_ready: mastermind_client::screen::available(),
            config_path: enroll::default_config_path().display().to_string(),
        },
        None => Snapshot {
            enrolled: false,
            status: "not enrolled".into(),
            device_id: String::new(),
            hub_url: String::new(),
            presets: Vec::new(),
            clip_backend: mastermind_client::clip::describe(),
            input_backend: mastermind_client::input::describe(),
            input_ready: mastermind_client::input::available(),
            screen_backend: mastermind_client::screen::describe(),
            screen_ready: mastermind_client::screen::available(),
            config_path: enroll::default_config_path().display().to_string(),
        },
    }
}

// Fleet: fresh /devices rows from the hub (also what the daemon snapshots into
// the offline cache on every connect).
#[tauri::command]
async fn devices(state: State<'_, App>) -> Result<Value, String> {
    daemon::fetch_devices(state.cfg()?, state.tls.clone()).await
}

// Rig commands: run a preset on a device via cmd_up over the daemon's live WS.
#[tauri::command]
async fn send_cmd(state: State<'_, App>, target: String, preset: String) -> Result<String, String> {
    state.st.send_cmd_up(&target, &preset).await
}

// v0.17.0 (Task 3.4): media transport (play|pause|next|prev) for the device
// whose now-playing state the media card is showing.
#[tauri::command]
async fn media_cmd(state: State<'_, App>, target: String, action: String) -> Result<String, String> {
    state.st.send_media_cmd(&target, &action).await
}

// Files: shares index → {"shares":[...]}
#[tauri::command]
async fn shares_list(state: State<'_, App>) -> Result<Value, String> {
    shares::list_shares(state.cfg()?, &state.tls).await
}

// Files: a folder listing inside a share → {"entries":[...]}
#[tauri::command]
async fn share_files(state: State<'_, App>, share: String, path: String) -> Result<Value, String> {
    shares::list_files(state.cfg()?, &state.tls, &share, &path).await
}

fn downloads_dir() -> PathBuf {
    std::env::var_os("HOME")
        .map(|h| PathBuf::from(h).join("Downloads").join("mastermind"))
        .unwrap_or_else(|| PathBuf::from("Downloads/mastermind"))
}

// Files: download share/<path> to ~/Downloads/mastermind/<share>/<basename>;
// returns where it landed so the UI can show it.
#[tauri::command]
async fn share_download(
    state: State<'_, App>,
    share: String,
    path: String,
) -> Result<String, String> {
    let out = downloads_dir()
        .join(&share)
        .join(path.rsplit('/').next().unwrap_or("file"));
    if let Some(parent) = out.parent() {
        std::fs::create_dir_all(parent).map_err(|e| format!("mkdir {}: {e}", parent.display()))?;
    }
    let size = shares::download_file(state.cfg()?, &state.tls, &share, &path, &out).await?;
    Ok(format!("{} ({} bytes)", out.display(), size))
}

// Files: pick a local file (native dialog), PUT it into share/<path>.
#[tauri::command]
async fn share_upload(
    app: tauri::AppHandle,
    state: State<'_, App>,
    share: String,
    path: String,
) -> Result<String, String> {
    let picked = {
        let app = app.clone();
        tauri::async_runtime::spawn_blocking(move || app.dialog().file().blocking_pick_file())
            .await
            .map_err(|e| format!("dialog: {e}"))?
    };
    let Some(picked) = picked else {
        return Err("no file picked".into());
    };
    let local = picked.into_path().map_err(|e| e.to_string())?;
    shares::upload_file(state.cfg()?, &state.tls, &local, &share, &path).await?;
    Ok(format!("uploaded {} → {share}/{path}", local.display()))
}

// The hub deletes files too — exposed for parity with the phone's Files card.
#[tauri::command]
async fn share_delete(state: State<'_, App>, share: String, path: String) -> Result<String, String> {
    let p = format!("/shares/{}/file?path={}", share, shares::qenc(&path));
    let (code, body) = shares::rest(state.cfg()?, &state.tls, "DELETE", &p, None).await?;
    if code != 200 {
        return Err(format!("HTTP {code}: {}", String::from_utf8_lossy(&body)));
    }
    Ok(format!("deleted {share}/{path}"))
}

fn main() {
    let cfg_path = enroll::default_config_path();
    let cfg = Config::load(&cfg_path.display().to_string()).ok();
    let st = Arc::new(DaemonState::default());
    // TLS identity for the REST surface; the WS daemon builds its own per
    // session inside run_session (same loader).
    let tls = cfg.as_ref().and_then(|c| daemon::load_client_identity(c).ok());
    if let (Some(c), None) = (cfg.as_ref(), tls.as_ref()) {
        eprintln!(
            "[desktop] warning: REST over mTLS unavailable for device {} (cert load failed)",
            c.device_id
        );
    }

    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .manage(App { cfg, st: st.clone(), tls })
        .setup(move |app| {
            // Embedded daemon: identical loop to the pm2 rig daemon, in-process.
            if let Some(cfg) = app.state::<App>().cfg.clone() {
                if let Some(dir) = std::path::Path::new(&cfg.cache_path).parent().map(|p| p.to_path_buf()) {
                    let _ = std::fs::create_dir_all(&dir);
                }
                match Cache::open(&cfg.cache_path) {
                    Ok(cache) => {
                        let st2 = st.clone();
                        tauri::async_runtime::spawn(async move {
                            daemon::serve(cfg, cache, st2).await;
                        });
                    }
                    Err(e) => eprintln!("[desktop] cache open failed: {e}"),
                }
            }

            // Forward every daemon event to the webview (`mm` event).
            let st3 = st.clone();
            let handle = app.handle().clone();
            tauri::async_runtime::spawn(async move {
                let mut rx = st3.events.subscribe();
                loop {
                    match rx.recv().await {
                        Ok(ev) => {
                            let _ = handle.emit("mm", &ev);
                        }
                        Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                        Err(_) => break,
                    }
                }
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            snapshot,
            devices,
            send_cmd,
            media_cmd,
            shares_list,
            share_files,
            share_download,
            share_upload,
            share_delete
        ])
        .run(tauri::generate_context!())
        .expect("error while running Mastermind desktop");
}
