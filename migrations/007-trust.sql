-- Task 2.0a: device trust tiers + per-device control matrix (protocol v1.3).
-- Applied idempotently in server.mjs migrate007() (pragma checks + guarded
-- seeding) — this file documents the shape, the in-code migration is what runs.
--
-- TRUST MODEL (leo's decision, personal-only fleet): blast radius, not identity.
-- Every device belongs to leo; the ONE privilege worth gating is enrollment
-- authority (a stolen phone must not mint certs). Control between leo's own
-- devices stays open by default; denials are the explicit exception.
--
-- devices.can_enroll INTEGER DEFAULT 0  — enrollment authority. Seeded 1 for
--   'rig' + 'pixel' ONCE at first boot of this migration (config key
--   trust_seeded_v007 guards the seed so later admin edits survive restarts).
-- devices.pin_hash TEXT NULLABLE        — scrypt hash "scrypt$<salt>$<key>",
--   never the PIN. Set/cleared via POST/DELETE /trust/pin (can_enroll=1 only).
-- cmd_acl                               — per-device control matrix.
--   (source_device, target_device, allowed). Semantics: row ABSENT = ALLOWED
--   (open default for a personal fleet); row present with allowed=0 = DENIED.
--   Seeded ONCE from presets.json 'acl' (static seed, materialized): for every
--   device pair where the source has an acl list that does NOT include the
--   target, a denial row is inserted. After the seed cmd_acl is the live
--   source of record — edited via POST /trust/acl, never re-derived on boot.

ALTER TABLE devices ADD COLUMN can_enroll INTEGER DEFAULT 0;
ALTER TABLE devices ADD COLUMN pin_hash TEXT;

CREATE TABLE IF NOT EXISTS cmd_acl (
  source_device TEXT NOT NULL,
  target_device TEXT NOT NULL,
  allowed       INTEGER NOT NULL DEFAULT 1,
  PRIMARY KEY (source_device, target_device)
);
