-- Mastermind 003: WireGuard-layer reachability prober (Task 1.3)
-- wg_reachable : 1 = last ping probe of wg_ip answered, 0 = it timed out,
--                NULL = no wg_ip (device not enrolled / not probeable)
-- last_probe   : ISO timestamp of the last completed probe attempt
-- NOTE: this is the TRANSPORT check (ICMP over the tunnel). It never
-- overrides `online`, which stays the WS-heartbeat liveness signal.

ALTER TABLE devices ADD COLUMN wg_reachable INTEGER;
ALTER TABLE devices ADD COLUMN last_probe   TEXT;
