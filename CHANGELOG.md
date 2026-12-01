# Mastermind Changelog

Leo: if you're reading this after sleeping — everything that happened is below, newest last. Questions that went unanswered are marked **[NEEDS YOUR ANSWER]** and will also be re-asked when you're back.

## 2026-12-01 — Phase 0 COMPLETE

- Created ~/homelab/mastermind/ (git repo) with devices.json inventory
- devices.json: pixel=10.8.0.2 (enrolled, Shevery active), huawei+peers removed, to re-onboard via Mastermind onboarding flow
- Deleted WireGuard peers: Huawei (.3) and Desktop (.4) per leo's answers
- Pixel = the only enrolled device, handshake verified live
- SECURITY FIX: wg-easy's passwordless API on :51821 was reachable from LAN — locked to localhost + docker bridges (iptables via WG_POST_UP), verified: LAN-direct refused, Caddy path + tunnel unaffected
- wg-easy container restart-loop incident during iptables change — fixed, healthy
- PLAN.md finalized in repo: Fastify+SQLite hub, mTLS per-device client certs (no tokens in requests), Rust core + headless daemon + Tauri desktop + Kotlin/Compose Android, offline cache model

## 2026-12-01 — Phase 1 STARTED (this session)

- [x] Task 1.1 Fastify scaffold (subagent)
- [ ] Task 1.2 WS protocol + command bus
- [ ] Task 1.3 heartbeat
- [ ] Task 1.4b Android client (Kotlin)
- [ ] Task 1.4c Rust core + Tauri desktop
- [ ] Task 1.4d headless client daemon
- [ ] Task 1.5 onboarding flow (absorbs wg.kranium.me)
- [ ] Task 1.4 Caddy + mind.kranium.me exposure

## 2026-12-01 — Task 1.1 COMPLETE (verified by hermes)

- Fastify scaffold live: pm2 'mastermind' on 127.0.0.1:7020
- SQLite (WAL) state: devices/acl/commands/config tables, devices.json bootstrapped, restart-safe
- Auth: mTLS-first hook (x-client-cn placeholder until Caddy cert pass-through), MIND_TOKEN bearer as webhook fallback only
- Verified: /health ok, /devices 3 devices, no-auth 403, restart no duplicate import

## 2026-12-01 — Task 1.2 COMPLETE (verified by hermes)

- WS protocol v1 live: /ws handshake (hello→hello_ok, device-identity Map, newest-wins on duplicate)
- Command bus verified END-TO-END with test/ws-client.mjs: hello_ok → hb registered (pixel online:1) → POST /cmd/pixel/ping → ack received with pong result → command persisted with status "acked"
- Offline sweeper test running (device should flip offline ~90s after client stop)
- docs/PROTOCOL.md written + FROZEN by hermes (subagent response got truncated; its code was complete and committed — spec reconstructed from verified live behavior)
- Note: subagent status=failed was a REPORT truncation, not a build failure — all core work landed and verified
- DECISION (leo, awake): Android client ships via GitHub Releases from day one (no debug-sideload loop)
- Sweeper VERIFIED: pixel online:1 → client stopped → online:0 after ~90s. Task 1.2 fully complete.
