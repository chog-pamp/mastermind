-- Task 3.8 (v0.21.0): AI-agent approval requests (PhoneBox "smart stuff").
-- One row per permission prompt raised by an agent (Claude Code hook etc.).
-- `decision` stays NULL while pending; `always` = allow + remember.
-- The server applies this at every boot with the same CREATE TABLE IF NOT
-- EXISTS pattern (see migrate014 in server.mjs) — this file documents shape.
CREATE TABLE IF NOT EXISTS approvals (
  id         TEXT PRIMARY KEY,
  source     TEXT NOT NULL,
  project    TEXT NOT NULL,
  tool       TEXT NOT NULL,
  detail     TEXT NOT NULL DEFAULT '',
  risk       TEXT NOT NULL DEFAULT 'low' CHECK (risk IN ('low','high')),
  created    TEXT NOT NULL,
  decision   TEXT CHECK (decision IN ('allow','deny','always')),
  decided_at TEXT
);
