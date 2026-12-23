-- Task 3.1 (v0.14.0) — additive migration 011. Documented shape; the actual
-- idempotent execution is migrate011() in server.mjs (same pattern as 010).
-- Notification mirror: one row per mirrored device notification (notify_evt).
-- Prune keeps the 200 newest by source ts; GET /notifications serves the 100
-- newest. `ts` is the source notification's post time (epoch ms).
CREATE TABLE IF NOT EXISTS notifications (
  id          TEXT PRIMARY KEY,
  from_device TEXT NOT NULL,
  app         TEXT NOT NULL,
  title       TEXT NOT NULL DEFAULT '',
  text        TEXT NOT NULL DEFAULT '',
  ts          INTEGER NOT NULL,
  created_at  TEXT NOT NULL
);
