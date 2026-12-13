-- Task 2.0b: hub-hosted folders drive (shares + per-device ro/rw grants).
-- Applied idempotently in server.mjs migrate008() — this file documents the
-- shape, the in-code migration is what runs at every boot.
--
-- TRUST MODEL (continues 007): identity = cert CN. A grant row is the ONLY
-- way a device gets access to a share — NO row = NO access, not even for
-- can_enroll admins (admins see all shares in GET /shares but need a grant
-- to actually browse/download/upload). No wildcard grants exist.
--
-- shares       — the folder registry. One folder per row, created under
--                data/shares/<name>/ at boot and on POST /shares.
-- share_grants — per-device access: rw is 'ro' (browse+download) or 'rw'
--                (also upload+delete). PK prevents duplicate grants; the
--                CHECK keeps the two-tier vocabulary closed.

CREATE TABLE IF NOT EXISTS shares (
  name       TEXT PRIMARY KEY,
  created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS share_grants (
  share_name TEXT NOT NULL,
  device_id  TEXT NOT NULL,
  rw         TEXT NOT NULL CHECK (rw IN ('ro','rw')),
  PRIMARY KEY (share_name, device_id)
);
