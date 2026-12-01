-- Mastermind 002: command bus (Task 1.2)
-- Extends `commands` for the WS protocol: stable UUID id, ack result,
-- lifecycle timestamps. Applied idempotently at startup (columns added
-- only when missing) so existing DBs upgrade in place.

ALTER TABLE commands ADD COLUMN cmd_id  TEXT;      -- protocol UUID (frame id)
ALTER TABLE commands ADD COLUMN result  TEXT;      -- ack result, JSON
ALTER TABLE commands ADD COLUMN sent_at TEXT;      -- dispatched to device
ALTER TABLE commands ADD COLUMN done_at TEXT;      -- acked / failed / timeout

CREATE UNIQUE INDEX IF NOT EXISTS idx_commands_cmd_id ON commands(cmd_id);
