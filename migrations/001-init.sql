-- Mastermind 001: initial schema
-- devices        : fleet inventory (bootstrap-imported from devices.json)
-- acl            : per-device action allowlist (device='*' = fleet default)
-- commands       : command bus log (filled by Task 1.2 WS protocol)
-- config         : key/value server config

CREATE TABLE IF NOT EXISTS devices (
  id            TEXT PRIMARY KEY,
  wg_ip         TEXT,
  role          TEXT NOT NULL,
  kind          TEXT NOT NULL DEFAULT 'phone',
  capabilities  TEXT,          -- JSON array
  vpn_enrolled  INTEGER NOT NULL DEFAULT 0,
  cert_cn       TEXT UNIQUE,
  online        INTEGER NOT NULL DEFAULT 0,
  last_seen     TEXT
);

CREATE TABLE IF NOT EXISTS acl (
  device   TEXT NOT NULL,
  action   TEXT NOT NULL,
  allowed  INTEGER NOT NULL DEFAULT 1,
  PRIMARY KEY (device, action)
);

CREATE TABLE IF NOT EXISTS commands (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  device      TEXT NOT NULL,
  action      TEXT NOT NULL,
  payload     TEXT,            -- JSON
  status      TEXT NOT NULL DEFAULT 'queued',
  created_at  TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
);

CREATE TABLE IF NOT EXISTS config (
  key    TEXT PRIMARY KEY,
  value  TEXT
);
