-- Mastermind 005: QR enrollment records (Task 1.5)
-- enrollments  : single-use enrollment issued by an authorized device
--                (POST /enroll). The QR bundle itself never lives here —
--                only the identity/linkage fields it was built from:
--   id          : enrollment id (uuid), addressed by /enroll/:id/*
--   device_id   : device the bundle enrolls (device row is created at
--                 issue time so the cert can authenticate immediately)
--   wg_peer_id  : wg-easy client uuid (peer deleted on revoke/expire)
--   wg_pubkey   : peer public key (matches wg-easy's record)
--   wg_address  : 10.8.0.x address assigned by wg-easy
--   created / expires : issue time + 15-minute validity window
--   used_at     : set the FIRST time the new device's cert authenticates
--                 (any cert-auth success for that device id)
--   revoked     : 1 = dead (revoked by an authorized device or expired unused)

CREATE TABLE IF NOT EXISTS enrollments (
  id          TEXT PRIMARY KEY,
  device_id   TEXT NOT NULL,
  wg_peer_id  TEXT,
  wg_pubkey   TEXT,
  wg_address  TEXT,
  created     TEXT NOT NULL,
  expires     TEXT NOT NULL,
  used_at     TEXT,
  revoked     INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_enrollments_device ON enrollments(device_id);
