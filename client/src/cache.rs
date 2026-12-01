// mastermind-client — offline cache (SQLite via rusqlite)
//
// Persisted while connected, readable offline:
//   devices  — last-known device list snapshot (raw hub JSON per device row)
//   commands — every command we received + what we acked (local audit log)
// This is the foundation for offline rendering later (Task 1.4c GUI reuses it).

use rusqlite::Connection;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

pub struct Cache {
    conn: Mutex<Connection>,
}

fn now_iso() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    // RFC3339 without external crates: seconds precision is fine for a cache.
    let days = secs / 86_400;
    let rem = secs % 86_400;
    let (h, m, s) = (rem / 3600, (rem % 3600) / 60, rem % 60);
    // civil-from-days (Howard Hinnant's algorithm) — no chrono dependency.
    let z = days as i64 + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let mth = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if mth <= 2 { y + 1 } else { y };
    format!("{y:04}-{mth:02}-{d:02}T{h:02}:{m:02}:{s:02}Z")
}

impl Cache {
    pub fn open(path: &str) -> Result<Self, String> {
        if let Some(dir) = std::path::Path::new(path).parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let conn = Connection::open(path).map_err(|e| format!("cache open {path}: {e}"))?;
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             CREATE TABLE IF NOT EXISTS devices (
               id         TEXT PRIMARY KEY,
               json       TEXT NOT NULL,
               updated_at TEXT NOT NULL
             );
             CREATE TABLE IF NOT EXISTS commands (
               id         INTEGER PRIMARY KEY AUTOINCREMENT,
               created_at TEXT NOT NULL,
               action     TEXT NOT NULL,
               ok         INTEGER NOT NULL,
               result     TEXT
             );",
        )
        .map_err(|e| format!("cache init: {e}"))?;
        Ok(Self { conn: Mutex::new(conn) })
    }

    /// Replace the whole device snapshot with a fresh hub list.
    pub fn store_devices(&self, devices: &[serde_json::Value]) -> Result<(), String> {
        let conn = self.conn.lock().unwrap();
        let ts = now_iso();
        let tx = conn.unchecked_transaction().map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM devices", []).map_err(|e| e.to_string())?;
        for d in devices {
            let id = d.get("id").and_then(|v| v.as_str()).unwrap_or("");
            if id.is_empty() {
                continue;
            }
            tx.execute(
                "INSERT OR REPLACE INTO devices (id, json, updated_at) VALUES (?, ?, ?)",
                rusqlite::params![id, d.to_string(), ts],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn store_command(&self, action: &str, ok: bool, result: &serde_json::Value) {
        let conn = self.conn.lock().unwrap();
        let _ = conn.execute(
            "INSERT INTO commands (created_at, action, ok, result) VALUES (?, ?, ?, ?)",
            rusqlite::params![now_iso(), action, ok as i64, result.to_string()],
        );
    }

    pub fn device_count(&self) -> usize {
        let conn = self.conn.lock().unwrap();
        conn.query_row("SELECT COUNT(*) FROM devices", [], |r| r.get::<_, i64>(0))
            .unwrap_or(0) as usize
    }

    pub fn command_count(&self) -> usize {
        let conn = self.conn.lock().unwrap();
        conn.query_row("SELECT COUNT(*) FROM commands", [], |r| r.get::<_, i64>(0))
            .unwrap_or(0) as usize
    }
}
