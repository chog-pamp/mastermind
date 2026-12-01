// mastermind-client — config (TOML)
//
// /etc/mastermind/client.toml in production; a chmod-644 example lives in
// client/config.example.toml. The client cert path is a PLACEHOLDER: the hub
// currently authenticates devices via the x-client-cn header (mTLS is
// terminated by Caddy in production later) — the hook is ready, plain WS now.

use serde::Deserialize;

#[derive(Debug, Deserialize)]
pub struct Config {
    /// Hub base URL, ws(s)://host[:port]. "/ws" is appended if missing.
    pub hub_url: String,
    /// Device id — must match the hub inventory row AND the cert CN.
    pub device_id: String,
    /// Capabilities advertised in the hello frame.
    #[serde(default = "default_caps")]
    pub caps: Vec<String>,
    /// Local SQLite offline cache location.
    #[serde(default = "default_cache_path")]
    pub cache_path: String,
    /// mTLS client cert (PEM). Placeholder — unused while transport is plain WS.
    #[serde(default)]
    pub client_cert: Option<String>,
    /// Shell used for the `shell` action.
    #[serde(default = "default_shell")]
    pub shell: String,
    /// Command-execution deadline (ms) — must leave room for the 30 s ack SLA.
    #[serde(default = "default_cmd_deadline_ms")]
    pub cmd_deadline_ms: u64,
    /// Device snapshot refresh path on the hub REST API.
    #[serde(default = "default_devices_path")]
    pub devices_path: String,
}

fn default_caps() -> Vec<String> {
    vec!["ping".into(), "shell".into(), "pm2".into()]
}
fn default_cache_path() -> String {
    "/var/lib/mastermind/cache.db".into()
}
fn default_shell() -> String {
    "/bin/sh".into()
}
fn default_cmd_deadline_ms() -> u64 {
    20_000
}
fn default_devices_path() -> String {
    "/devices".into()
}

impl Config {
    pub fn load(path: &str) -> Result<Self, String> {
        let raw = std::fs::read_to_string(path)
            .map_err(|e| format!("cannot read config {path}: {e}"))?;
        let cfg: Config = toml::from_str(&raw).map_err(|e| format!("bad config {path}: {e}"))?;
        if cfg.hub_url.is_empty() || cfg.device_id.is_empty() {
            return Err("hub_url and device_id are required".into());
        }
        Ok(cfg)
    }

    /// ws URL for the WS endpoint ("/ws" appended unless already present).
    pub fn ws_url(&self) -> String {
        if self.hub_url.ends_with("/ws") {
            self.hub_url.clone()
        } else {
            format!("{}/ws", self.hub_url.trim_end_matches('/'))
        }
    }

    /// http(s) base derived from hub_url (scheme swap) for REST cache refresh.
    pub fn http_base(&self) -> String {
        if let Some(rest) = self.hub_url.strip_prefix("ws://") {
            format!("http://{rest}")
        } else if let Some(rest) = self.hub_url.strip_prefix("wss://") {
            format!("https://{rest}")
        } else {
            self.hub_url.clone()
        }
    }
}
