// mastermind-client — enroll subcommand (Task 1.4c)
//
// Desktop enrollment without a camera: the phone shows the MM1. bundle as a
// QR (Enroll.kt) AND offers 'Copy bundle' (Android v0.11.0); the raw bundle
// text travels to the workstation by any channel (scp, Signal, paste — it is
// SINGLE-USE and expires after 15 min), lands in a file, and:
//
//   mastermind-client enroll bundle.txt
//   mastermind-client serve            (or the Tauri app)
//
// The bundle is "MM1." + base64url(deflate-raw(JSON)) — the exact inverse of
// the hub's encodeBundle and Enroll.kt decode (Inflate, no zlib header).
// Writing files, never network: the identity only ever rides the bundle.

use std::io::Write;
use std::path::{Path, PathBuf};

#[derive(Debug)]
pub struct Bundle {
    pub v: i64,
    pub hub: String,
    pub device: String,
    pub cert: String,
    pub key: String,
    pub ca: String,
    pub wg: Option<WgSection>,
}

#[derive(Debug)]
pub struct WgSection {
    pub priv_: String,
    pub pub_: String,
    pub addr: String,
    pub dns: String,
    pub endpoint: String,
    pub allowed: String,
    pub psk: Option<String>,
}

// Mirror of Enroll.kt decode: trim, strip the MM1. prefix, base64url
// (padding-optional) → raw-deflate inflate → JSON field checks.
pub fn decode_bundle(text: &str) -> Result<Bundle, String> {
    use base64::Engine;
    let t = text.trim().replace('\n', "");
    let payload = t.strip_prefix("MM1.").unwrap_or(&t);
    if payload.is_empty() {
        return Err("empty bundle".into());
    }
    let deflated = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(payload.trim_end_matches('='))
        .map_err(|e| format!("not a decodable enrollment bundle (base64): {e}"))?;

    let mut json_bytes = Vec::new();
    {
        use flate2::read::DeflateDecoder;
        use std::io::Read;
        // RAW deflate, no zlib header — exactly what zlib.deflateRawSync /
        // Java Inflater produce and expect.
        let mut inflater = DeflateDecoder::new(&deflated[..]);
        inflater
            .read_to_end(&mut json_bytes)
            .map_err(|e| format!("not a decodable enrollment bundle (deflate): {e}"))?;
    }
    let json = String::from_utf8_lossy(&json_bytes);

    let o: serde_json::Value = serde_json::from_str(json.trim_end_matches('\0'))
        .map_err(|e| format!("bad bundle JSON: {e}"))?;
    let get = |k: &str| -> Result<String, String> {
        o.get(k)
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .ok_or_else(|| format!("bundle missing {k}"))
    };
    let v = o.get("v").and_then(|x| x.as_i64()).unwrap_or(0);
    if v != 1 {
        return Err(format!("unsupported bundle version {v}"));
    }
    let wg = o.get("wg").map(|w| {
        let g = |k: &str| -> Result<String, String> {
            w.get(k)
                .and_then(|x| x.as_str())
                .map(|s| s.to_string())
                .ok_or_else(|| format!("bundle missing wg.{k}"))
        };
        Ok::<WgSection, String>(WgSection {
            priv_: g("priv")?,
            pub_: g("pub")?,
            addr: g("addr")?,
            dns: g("dns")?,
            endpoint: g("endpoint")?,
            allowed: g("allowed")?,
            psk: w.get("psk").and_then(|x| x.as_str()).map(|s| s.to_string()),
        })
    });

    Ok(Bundle {
        v,
        hub: get("hub")?,
        device: get("device")?,
        cert: get("cert")?,
        key: get("key")?,
        ca: get("ca")?,
        wg: wg.transpose()?,
    })
}

fn home_dir() -> PathBuf {
    std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/"))
}

// ~/.config/mastermind — the desktop identity home (config + PEMs + cache).
pub fn identity_dir() -> PathBuf {
    home_dir().join(".config/mastermind")
}

pub fn default_config_path() -> PathBuf {
    identity_dir().join("client.toml")
}

// Default SQLite cache location for desktop installs (/var/lib/mastermind is
// root-owned and the Tauri app must never need sudo).
pub fn default_cache_path() -> String {
    home_dir()
        .join(".local/share/mastermind/cache.db")
        .display()
        .to_string()
}

// Write the enrolled identity: client.toml + <device>.crt/.key + ca.crt
// (+ a wg-quick .conf for the optional tunnel). Refuses to overwrite an
// existing identity unless force=true. Returns the config path.
pub fn write_identity(b: &Bundle, force: bool) -> Result<PathBuf, String> {
    let dir = identity_dir();
    let cfg_path = default_config_path();
    if cfg_path.exists() && !force {
        return Err(format!(
            "{} already exists — refusing to overwrite (delete it or re-run with --force)",
            cfg_path.display()
        ));
    }
    std::fs::create_dir_all(&dir).map_err(|e| format!("mkdir {}: {e}", dir.display()))?;

    let write = |name: &str, content: &str, mode600: bool| -> Result<PathBuf, String> {
        let p = dir.join(name);
        let mut f = std::fs::File::create(&p).map_err(|e| format!("create {}: {e}", p.display()))?;
        f.write_all(content.as_bytes()).map_err(|e| format!("write {}: {e}", p.display()))?;
        if mode600 {
            use std::os::unix::fs::PermissionsExt;
            let mut perm = std::fs::metadata(&p)
                .map_err(|e| format!("stat {}: {e}", p.display()))?
                .permissions();
            perm.set_mode(0o600);
            std::fs::set_permissions(&p, perm).map_err(|e| format!("chmod {}: {e}", p.display()))?;
        }
        Ok(p)
    };

    let dev = b.device.clone();
    let cert_p = write(&format!("{dev}.crt"), &b.cert, false)?;
    let key_p = write(&format!("{dev}.key"), &b.key, true)?;
    let ca_p = write("ca.crt", &b.ca, false)?;

    let mut toml = format!(
        "# mastermind-client — written by `mastermind-client enroll` (bundle v{})\n\
         hub_url = \"{}\"\n\
         device_id = \"{}\"\n\
         client_cert = \"{}\"\n\
         client_key  = \"{}\"\n\
         ca_file     = \"{}\"\n\
         cache_path  = \"{}\"\n",
        b.v,
        b.hub,
        b.device,
        cert_p.display(),
        key_p.display(),
        ca_p.display(),
        default_cache_path(),
    );
    // Desktop rides the public mTLS endpoint, so TLS must be ON even though
    // the URL scheme already implies it — explicit beats derived.
    if b.hub.starts_with("wss://") {
        toml.push_str("use_tls = true\n");
    }
    std::fs::write(&cfg_path, toml).map_err(|e| format!("write {}: {e}", cfg_path.display()))?;

    // Optional: the WG peer ships in the bundle for completeness — the desktop
    // normally talks to the hub directly over wss, so this is best-effort.
    if let Some(wg) = &b.wg {
        let conf = format!(
            "[Interface]\nPrivateKey = {}\nAddress = {}\nDNS = {}\n\n\
             [Peer]\nPublicKey = {}\n{}AllowedIPs = {}\nEndpoint = {}\nPersistentKeepalive = 25\n",
            wg.priv_,
            wg.addr,
            wg.dns,
            wg.pub_,
            wg.psk
                .as_deref()
                .map(|p| format!("PresharedKey = {p}\n"))
                .unwrap_or_default(),
            wg.allowed,
            wg.endpoint,
        );
        let _ = write(&format!("mastermind-{dev}.conf"), &conf, true);
    }
    Ok(cfg_path)
}

// CLI entry: `enroll <path|-> [--force]`. Returns the process exit code.
pub fn run_cli(path: &str, force: bool) -> i32 {
    let raw = if path == "-" {
        let mut buf = String::new();
        use std::io::Read;
        match std::io::stdin().read_to_string(&mut buf) {
            Ok(_) => buf,
            Err(e) => {
                eprintln!("fatal: read stdin: {e}");
                return 1;
            }
        }
    } else {
        match std::fs::read_to_string(Path::new(path)) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("fatal: cannot read bundle {path}: {e}");
                return 1;
            }
        }
    };
    let bundle = match decode_bundle(&raw) {
        Ok(b) => b,
        Err(e) => {
            eprintln!("fatal: {e}");
            return 1;
        }
    };
    match write_identity(&bundle, force) {
        Ok(_cfg) => {
            println!("[client] enrolled device '{}' for hub {}", bundle.device, bundle.hub);
            println!("[client] identity written to {}", identity_dir().display());
            println!("[client] next steps:");
            println!("  1. start the daemon:   mastermind-client serve");
            println!("     (or launch the Mastermind desktop app — same identity)");
            println!("  2. the device row appears under Fleet on the phone once hello_ok lands");
            0
        }
        Err(e) => {
            eprintln!("fatal: {e}");
            1
        }
    }
}
