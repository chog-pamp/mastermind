// mastermind-client — config (TOML)
//
// /etc/mastermind/client.toml in production; a chmod-644 example lives in
// client/config.example.toml. The client cert path is a PLACEHOLDER: the hub
// currently authenticates devices via the x-client-cn header (mTLS is
// terminated by Caddy in production later) — the hook is ready, plain WS now.

use serde::Deserialize;

#[derive(Debug, Clone, Deserialize)]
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
    /// mTLS client cert chain (PEM) + key (PEM). REQUIRED when use_tls is
    /// true (Task 1.7): the cert CN is the device identity at the hub.
    #[serde(default)]
    pub client_cert: Option<String>,
    #[serde(default)]
    pub client_key: Option<String>,
    /// Explicit TLS switch. None → derive from the hub_url scheme
    /// (wss:// = TLS, ws:// = plain). Set `use_tls = false` to force the LAN
    /// plain-WS fallback (loopback testing on the rig).
    #[serde(default)]
    pub use_tls: Option<bool>,
    /// Extra CA file (PEM) to trust IN ADDITION to system roots — e.g. the
    /// Mastermind CA when testing against a non-LE endpoint.
    #[serde(default)]
    pub ca_file: Option<String>,
    /// Optional mTLS for the REST /devices refresh too (reuses the same cert).
    #[serde(default = "default_true")]
    pub tls_for_rest: bool,
    /// Task 3.3 (test/dev only): secret for a DIRECT loopback hub connection —
    /// sent as the `x-mind-proxy` header (in production Caddy injects that
    /// header itself after mTLS, so this stays unset there). The env var
    /// MIND_PROXY_SECRET is honored when the field is absent.
    #[serde(default)]
    pub proxy_secret: Option<String>,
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
fn default_true() -> bool {
    true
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

    /// Whether the WS connection should use TLS: explicit flag wins, else the
    /// hub_url scheme decides (wss:// = TLS, ws:// = plain).
    pub fn tls_enabled(&self) -> bool {
        self.use_tls.unwrap_or_else(|| self.hub_url.starts_with("wss://"))
    }

    /// http(s) base derived from hub_url (scheme swap) for REST cache refresh.
    pub fn http_base(&self) -> String {
        // strip a trailing /ws so "wss://host/ws" becomes "https://host";
        // add the default port explicitly when none is present (the REST
        // client derives its port from the URL string and otherwise skips).
        let strip_ws = |s: &str| s.trim_end_matches("/ws").to_string();
        let with_port = |s: String| -> String {
            let after_scheme = s.split_once("://").map(|x| x.1).unwrap_or(&s);
            if after_scheme.contains(':') { s } else if s.starts_with("https://") {
                format!("{}:443", s)
            } else if s.starts_with("http://") {
                format!("{}:80", s)
            } else { s }
        };
        if let Some(rest) = self.hub_url.strip_prefix("ws://") {
            with_port(format!("http://{}", strip_ws(rest)))
        } else if let Some(rest) = self.hub_url.strip_prefix("wss://") {
            with_port(format!("https://{}", strip_ws(rest)))
        } else {
            self.hub_url.clone()
        }
    }
}
