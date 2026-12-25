-- Task 3.6 (v0.19.0): control-panel widgets.
-- One row per widget on a device grid page. `id` is a slug PK (seeded
-- defaults use the type name). `config` is a JSON object; `size` is the
-- column span hint ('sm' | 'md' half width, 'wide' spans both columns).
-- The server applies this at every boot with the same CREATE TABLE IF NOT
-- EXISTS + config-flag pattern (see migrate013 in server.mjs) — this file
-- documents the shape. Seed rows (page 0, all nine built-in types) are
-- inserted once and later admin edits/deletes survive restarts.
CREATE TABLE IF NOT EXISTS widgets (
  id          TEXT PRIMARY KEY,
  type        TEXT NOT NULL,
  title       TEXT NOT NULL,
  config      TEXT NOT NULL DEFAULT '{}',
  page        INTEGER NOT NULL DEFAULT 0,
  position    INTEGER NOT NULL DEFAULT 0,
  size        TEXT NOT NULL DEFAULT 'md',
  enabled     INTEGER NOT NULL DEFAULT 1,
  created_at  TEXT NOT NULL
);
