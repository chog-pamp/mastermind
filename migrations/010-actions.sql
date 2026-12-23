-- Task 3.0 (v0.13.0) — additive migration 010. Documented shape; the actual
-- idempotent execution is migrate010() in server.mjs (same pattern as 002/003/007).
-- User-defined ACTIONS: shell commands (rig) + native phone actions (pixel).
-- `spec` is JSON: shell {command, run_mode: supervised|detached};
-- phone {type, params} mapping 1:1 to the Android native action types.
-- Seeded once from presets.json (shell, target rig) + Flashlight/Ping (phone,
-- target pixel); a config flag (actions_seeded_v010) guards the seed so admin
-- edits/deletes survive restarts.
CREATE TABLE IF NOT EXISTS actions (
  id          TEXT PRIMARY KEY,
  label       TEXT NOT NULL,
  kind        TEXT NOT NULL CHECK (kind IN ('shell','phone')),
  target      TEXT NOT NULL,
  spec        TEXT NOT NULL,
  destructive INTEGER NOT NULL DEFAULT 0,
  enabled     INTEGER NOT NULL DEFAULT 1,
  created_by  TEXT,
  created_at  TEXT NOT NULL
);
