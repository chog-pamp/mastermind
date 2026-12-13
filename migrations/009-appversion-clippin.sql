-- Task 2.3 (v0.12.0) — additive migration 009. Documented shape; the actual
-- idempotent execution is migrate009() in server.mjs (same pattern as 002/003/007).
-- 1) devices.app_version: hello (protocol v1.6) MAY carry an `app_version`
--    string — stored here so the fleet snapshot shows who is outdated.
-- 2) clip_history.pinned: user-pinned clips (GET /clips, pin/unpin endpoints).
--    Pinned rows are IMMUNE to the 50-row prune.
ALTER TABLE devices ADD COLUMN app_version TEXT;
ALTER TABLE clip_history ADD COLUMN pinned INTEGER DEFAULT 0;
