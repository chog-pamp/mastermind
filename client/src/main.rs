// mastermind-client — thin CLI bin (Task 1.4c)
//
// All logic lives in lib.rs/daemon.rs/enroll.rs/shares.rs; this binary only
// parses argv and dispatches:
//
//   mastermind-client [serve] [config]     daemon loop (pm2 'mastermind-rig')
//   mastermind-client enroll <path|-> [--force]
//                                          decode an MM1. bundle → identity in
//                                          ~/.config/mastermind/ (no daemon
//                                          start, no restart loop — enrollment
//                                          and serving are separate steps)
//   mastermind-client --shares-list|--shares-get|--shares-put …
//                                          one-shot shares REST (Task 2.0b)
//
// Config path resolution (rig-compatible): an explicit positional wins;
// otherwise ./client.toml if it exists (the pm2 daemon passes ./client.toml
// explicitly, cwd client/); otherwise the desktop default
// ~/.config/mastermind/client.toml written by `enroll`.

use mastermind_client::cache::Cache;
use mastermind_client::config::Config;
use mastermind_client::{daemon, enroll, shares};
use std::path::Path;

fn resolve_config(explicit: Option<&str>) -> String {
    if let Some(p) = explicit {
        return p.to_string();
    }
    if Path::new("./client.toml").exists() {
        return "./client.toml".into();
    }
    enroll::default_config_path().display().to_string()
}

#[tokio::main]
async fn main() {
    let argv: Vec<String> = std::env::args().skip(1).collect();

    // enroll subcommand (Task 1.4c): decode the MM1. bundle, write the
    // identity, print next steps. Never touches the network, never spawns a
    // daemon — the rig's pm2 service cannot be disturbed by enrollments.
    if argv.first().map(|a| a.as_str()) == Some("enroll") {
        let mut path: Option<&str> = None;
        let mut force = false;
        for a in argv.iter().skip(1) {
            match a.as_str() {
                "--force" => force = true,
                p if path.is_none() && !p.starts_with("--") => path = Some(p),
                other => {
                    eprintln!("fatal: unknown enroll argument: {other}");
                    std::process::exit(2);
                }
            }
        }
        match path {
            Some(p) => std::process::exit(enroll::run_cli(p, force)),
            None => {
                eprintln!("fatal: enroll needs a bundle file path ('-' for stdin)");
                eprintln!("usage: mastermind-client enroll <bundle.txt | -> [--force]");
                std::process::exit(2);
            }
        }
    }

    // One-shot shares CLI flags short-circuit the daemon loop — they run a
    // single REST call over the same mTLS identity and exit.
    let shares_cmd = match shares::parse_args(&argv) {
        Ok(s) => s,
        Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
    };
    // Config path: the first positional that is not 'serve', not a shares flag
    // nor one of the values a shares flag consumed (old argv[1] behavior kept).
    let used: Vec<usize> = match &shares_cmd {
        Some(c) => shares::used_indices(&argv, c),
        None => Vec::new(),
    };
    let cfg_explicit = argv.iter().enumerate()
        .find(|(i, a)| !used.contains(i) && !a.starts_with("--") && a.as_str() != "serve")
        .map(|(_, a)| a.clone());
    let cfg_path = resolve_config(cfg_explicit.as_deref());

    let cfg = match Config::load(&cfg_path) {
        Ok(c) => c,
        Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
    };
    if let Some(cmd) = shares_cmd {
        if !cfg.tls_enabled() {
            eprintln!("fatal: shares commands need the mTLS endpoint (wss:// hub_url + client_cert)");
            std::process::exit(2);
        }
        let tls = match daemon::load_client_identity(&cfg) {
            Ok(t) => Some(t),
            Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
        };
        std::process::exit(shares::run(&cfg, &tls, cmd).await);
    }

    // Daemon loop (infinite). A headless daemon uses a plain shared state;
    // the Tauri app embeds daemon::serve directly with its own DaemonState.
    let st = std::sync::Arc::new(daemon::DaemonState::default());
    match Cache::open(&cfg.cache_path) {
        Ok(cache) => daemon::serve(cfg, cache, st).await,
        Err(e) => { eprintln!("fatal: {e}"); std::process::exit(2); }
    }
}
