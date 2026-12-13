-- Task 1.8: global clipboard sync (protocol v1.2, additive).
-- Latest-known clip store: the hub keeps the last 50 clips so a reconnecting
-- device can catch up instantly (hub pushes the newest row after presets).
-- Pruning (keep last 50) happens in server.mjs on every insert.
CREATE TABLE IF NOT EXISTS clip_history (
  id          TEXT PRIMARY KEY,
  from_device TEXT NOT NULL,
  text        TEXT NOT NULL,
  created_at  TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_clip_history_created ON clip_history(created_at);
