-- Mastermind 004: bootstrap the 'rig' headless computer client (Task 1.4d)
-- rig runs the rust client daemon (client/ crate) speaking protocol v1.
-- wg_ip = 10.8.0.1 — the hub host itself sits on the WireGuard server address,
-- so the 1.3 prober pings the tunnel endpoint. Idempotent: INSERT OR IGNORE,
-- safe to replay on every boot via the migrate004() pragma-style check.

INSERT OR IGNORE INTO devices (id, wg_ip, role, kind, capabilities, vpn_enrolled, cert_cn)
VALUES ('rig', '10.8.0.1', 'computer', 'computer', '["ping","shell","pm2"]', 1, 'rig');
