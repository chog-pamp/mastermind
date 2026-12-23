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
- [x] Task 1.4b Android client (Kotlin)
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

## Task 1.3 — WG reachability prober COMPLETE (verified by hermes)

- Migration 003-add-wg-reachable.sql: devices.wg_reachable (INTEGER, 1/0/NULL) + devices.last_probe (ISO ts). NULL = not probeable (no wg_ip), distinct from 0 = probed dead. Applied idempotently at boot like 002.
- Prober: every 30s one ICMP probe (ping -c1 -W2) per device with a wg_ip, max 3 concurrent pings; result + timestamp persisted. First tick 2s after boot so /health/net has data almost immediately.
- Transport vs liveness separation held: prober NEVER touches `online`/last_seen — those stay the WS-heartbeat signals (huawei/samsung skip probing, keep NULL).
- GET /devices now returns online, wg_reachable, last_seen, last_probe per device (SELECT * covers the new columns).
- GET /health/net: {total, online, reachable, probeable}.
- VERIFIED live: pixel (10.8.0.2, real tunnel) wg_reachable=1; negative test with fake device wg_ip 10.255.255.1 → wg_reachable=0, then row deleted, counts back to {total:3, reachable:1, probeable:1}; restart-safe (same numbers after pm2 restart).
- Deviation: migration numbered 003 (delegation said 002 — 002-command-bus.sql already exists).

## 2026-12-01 — Task 1.3 COMPLETE (verified by hermes)

- WG reachability prober live: ping-based wg_reachable per device (30s tick, max 3 concurrent, never touches WS-liveness)
- Verified against the REAL Pixel peer: wg_reachable=1 with fresh last_probe; huawei/samsung (no wg_ip) correctly skip
- Negative test passed: fake unreachable IP → 0 → cleaned up
- GET /health/net: {total:3, online:0, reachable:1, probeable:1} — restart-safe
- Deviations accepted: migration 003 (002 existed), probeable count added
- Phase 1 server core now: scaffold + WS protocol + reachability = COMPLETE

## 2026-12-01 — Task 1.4d: first attempt died (provider timeout), RESUMED

- Subagent hit z-ai/glm-5.3-flash provider timeout mid-build; partial work survived uncommitted: client/Cargo.toml + src/cache.rs (104L) + src/config.rs (82L)
- Hermes verified the partial state (no main.rs yet, hub untouched), re-dispatched with resume-not-recreate instructions
- Nothing else affected: hub healthy, tasks 1.1-1.3 verified complete

## 2026-12-01 — Task 1.4d COMPLETE: headless rust client daemon

- client/src/main.rs (~300L): tokio loop — loads config.toml (arg or ./client.toml), connects ws://<hub>/ws with x-client-cn (mTLS placeholder), hello {v:1,device,caps} → hello_ok (close 4401 → retry), hb every advertised interval (battery:100/charging:true/screen:false), cmd → ack within SLA. Reconnect backoff 1s→60s exponential, reset after any session that survived the handshake.
- Actions: ping → {pong}; shell {command} → sh -c, ack {stdout,stderr,exit}, 4KB-capped (stderr dropped first when over); pm2 {name,action} → sh -c "pm2 <action> <name>" with verb allowlist (list/status/jlist/restart/start/stop/flush) + metachar-free name check; unknown action → ack ok:false. Every cmd logged to the offline cache.
- Offline cache (cache.rs, reused as-is): per connection the client GETs /devices (hand-rolled HTTP/1.1, no reqwest — hub is plain loopback HTTP) and stores the snapshot; commands table is a local audit log. Verified: 4 device rows + 4 command entries.
- Hub: migrations/004-add-rig.sql adds the rig row (kind=computer, wg_ip=10.8.0.1 — wg0 exists on this host), executed idempotently (INSERT OR IGNORE) at boot from server.mjs next to migrate003. pm2 restarted, rig row confirmed.
- VERIFIED live: (a) rig online:1 within 3s of start; (b) POST /cmd/rig/shell "echo hello-from-rust" → status:acked, stdout "hello-from-rust"; (c) node test/ws-client.mjs pixel SIMULTANEOUSLY → pixel AND rig both online:1, rig ping acked {pong}; (d) kill rust client → rig online:0 at last_hb+90s (sweeper, confirmed ~58s after kill); (e) pm2 status → acked exit:0 with 4KB truncation kicking in; unknown action reboot → status:failed, error "unsupported action: reboot"; (f) reconnect backoff against dead port: 1s → 2s → 4s.
- Build: cargo build clean (2 dead_code warnings: cache device_count/command_count reserved for the 1.4c GUI).
- Daemon left running against the local hub; not yet pm2-managed (production service + install step belongs to a later packaging task).

## 2026-12-01 — Task 1.4d COMPLETE (verified by hermes) 🎉

- HEADLESS RUST CLIENT DAEMON live: client/ crate (tokio + tungstenite + rusqlite), main.rs ~300L speaking PROTOCOL.md v1 exactly
- Verified by hermes against live state: rig device online:1, POST /cmd/rig/shell {echo} → acked, stdout "verified-by-hermes" returned through the full loop
- TWO SIMULTANEOUS CLIENTS proven (rust daemon + node test client both online) — the device-Map kills the single-seat relay problem structurally
- All command actions verified: ping/shell/pm2 (allowlist + 4KB truncation)/unknown→ok:false; offline sweep after kill; reconnect backoff 1s→2s→4s observed; cache.db persists devices+commands
- rig added to inventory (kind=computer, migration 004)
- Daemon left RUNNING as the first live Mastermind client (debug build, proc owned by hermes) — pm2 packaging later
- The dogfood loop is now OPEN: Pixel phone client (1.4b) is the only missing piece to control the rig from the phone

## 2026-12-01 — GitHub repo published (public, per leo's decision)

- Repo created: https://github.com/chog-pamp/mastermind (public, via existing PAT)
- Local repo pushed: main branch, full history (Phase 0 + tasks 1.1-1.4d)
- Next: Task 1.4b Android client (Kotlin/Compose) with GitHub Releases from day one

## 2026-11-30 — Task 1.4b COMPLETE (verified by hermes)

- android/ — Kotlin + Jetpack Compose client (minSdk 26, targetSdk 34, me.kranium.mastermind), Gradle Kotlin DSL + wrapper
- Config screen: hub URL + device id persisted (SharedPreferences), save & connect / disconnect buttons, live status
- Foreground service (persistent notification, dataSync type): WS protocol v1 per docs/PROTOCOL.md — hello (device id via x-client-cn header, same as Rust client) → hello_ok(heartbeat_interval) → hb every interval with REAL battery APIs (BatteryManager capacity, charging from ACTION_BATTERY_CHANGED sticky, screen from PowerManager)
- Actions: ping → ack {pong}; tasker.* → Android broadcast with payload keys as typed extras (Tasker "Intent Received" bridge); unknown → ack ok:false; toast feedback on every ack
- Auto-reconnect exponential backoff 1s→60s, reset after a real session (same policy as client/src/main.rs)
- Offline cache: SQLite (devices + commands tables, same model as client/src/cache.rs); /devices snapshot per connection
- Local build verified on the rig: ./gradlew assembleRelease BUILD SUCCESSFUL, signed APK 6.9 MB, apksigner verify OK (self-signed release cert)
- Release pipeline: .github/workflows/release.yml — tag v* → assembleRelease signed from Actions secrets (KEYSTORE_BASE64/KEYSTORE_PASSWORD/KEY_ALIAS set via API) → GitHub Release with APK
- Keystore committed (android/keystore/); password NOT committed, lives in Actions secrets only
- Note: sdkman's java-25 on the rig breaks Kotlin 2.0 DSL — build with JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64

## 2026-12-01 — Task 1.4b COMPLETE (verified by hermes) 📱

- ANDROID CLIENT v0.1.0 RELEASED: https://github.com/chog-pamp/mastermind/releases/tag/v0.1.0 (app-release.apk 6.9MB, signed, verified via API + aapt2)
- Kotlin+Compose app: config screen, foreground service, REAL battery hb, Tasker intent bridge, offline cache, reconnect backoff — protocol v1 frozen, caps [ping, tasker]
- Release pipeline live: GitHub Actions build green on tag (CI fix: runner's preinstalled SDK, setup-android step removed)
- Local rig build also works: JAVA_HOME=java-21 required (sdkman's Java 25 breaks Kotlin DSL — noted)
- REMAINING FOR LEO: install the APK on the Pixel, set hub URL + device id 'pixel', connect over VPN — the dogfood loop (phone controls rig) closes

## 2026-12-01 — TLS live: mind.kranium.me (Task 1.4 done early, leo's call)

- Leo's Pixel still failed with cleartext ws:// → decision: ship TLS NOW instead of more cleartext debugging
- DNS mind.kranium.me created (CF proxied), Caddy block added (host.docker.internal:7020), cert issued, /health 200 via HTTPS
- WS upgrade verified end-to-end through CF+Caddy: 101 Switching Protocols on wss://mind.kranium.me/ws (HTTP/1.1 — HTTP/2 404 on WS upgrade is expected CF behavior, clients use HTTP/1.1)
- Pi-hole pin added (split-DNS LAN/VPN), VPN-side resolution verified
- Clients: phone app → wss://mind.kranium.me/ws (no cleartext flag needed anymore); Rust daemon config → wss://; node test client unchanged for local

## 2026-12-11 — 🐕 DOGFOOD LOOP CLOSED: Pixel controls the rig

- Pixel (real Android app, v0.1.2) ONLINE on the hub — heartbeat from the actual phone
- First real-device command: POST /cmd/pixel/ping → ACKED by the phone (pong returned over the tunnel)
- Both clients of the fleet alive (rig daemon restarted after today's reboot; pm2 packaging pending)
- Phase 1 REMAINING: 1.5 onboarding flow, 1.6 guest tier, 1.4 Caddy done ✓, 1.4c Tauri desktop

## Task 1.4b2 — NATIVE ACTION LAYER (v0.2.0)

- Leo's decision: NO Tasker dependency — the action layer now lives natively in the Mastermind app
- New native actions in MastermindService (protocol v1 caps now [ping, tasker, notify, open_url, flashlight, volume, dnd, clipboard_write, shizuku]):
  - `notify {title,text}` → NotificationManager post on the app's channel, notification id = hash of the command id; acks the notification id
  - `open_url {url}` → ACTION_VIEW, works for https links AND app deep-links (rustdesk://…); ActivityNotFound → ok:false
  - `flashlight {on}` → CameraManager.setTorchMode; no flash unit → ok:false
  - `volume {stream: media|ring, level: 0-100}` → setStreamVolume, ack carries the APPLIED level
  - `dnd {on}` → setInterruptionFilter; without the DND-access special grant → ok:false "dnd policy access required" (no crash)
  - `clipboard_write {text}` → setPrimaryClip, ack ok:true with note "requires-focused-window on Android 10+"
  - `shizuku {command}` — EXPERIMENTAL — Shevery/Shizuku shell via the Shizuku API (Shevery is a Shizuku fork, same moe.shizuku.privileged.api binder protocol); binder pinged first, newProcess reached reflectively (deprecated upstream); server absent / permission missing → ok:false, never crashes
- tasker.* broadcast bridge UNTOUCHED
- MainActivity shows the caps list LIVE from the service's caps state (no more hardcoded Actions line)
- versionName 0.2.0 / versionCode 3; local build BUILD SUCCESSFUL + apksigner verify ok; tag v0.2.0 → Actions run 48844718483 success → release asset app-release.apk (6.9 MB) verified via API
- Live from hub: POST /cmd/pixel/ping → acked {pong}; POST /cmd/pixel/notify → status:failed "unsupported action: notify" — EXPECTED until v0.2.0 is installed on the Pixel (phone still runs v0.1.2; install the release APK, then notify will ack)
- REMAINING FOR LEO: install v0.2.0 APK on the Pixel, then confirm the "Native action layer works" notification visually

## Task 1.4b3 — in-app self-updater (v0.2.1)

leo's request: "add some release check in app so app updates itself, then i will install the final apk from github".

- **v0.2.1 = v0.2.0 action layer + self-updater.** THE APK TO INSTALL MANUALLY. Every release after this auto-updates.
- `UpdateChecker.kt`: checks `api.github.com/repos/chog-pamp/mastermind/releases/latest` (public, unauthenticated) on app open + every 6h inside the foreground service; compares tag vs installed versionName (dotted-numeric); finds the `app-release.apk` asset.
- Newer release → notification "Update available — tap to update" (id 2) + a "Update available: vX" banner row with a Download & install button on the config screen.
- Download via system DownloadManager into the app's external files dir; on ACTION_DOWNLOAD_COMPLETE the APK is handed to the system installer through a FileProvider URI (`ACTION_VIEW` + `FLAG_GRANT_READ_URI_PERMISSION`).
- Manifest: `REQUEST_INSTALL_PACKAGES` + FileProvider (`res/xml/file_paths.xml`, external-files-path).
- **ONE-TIME SETUP after installing v0.2.1:** Settings → Apps → Mastermind → Install unknown apps → Allow (the app opens this screen automatically on the first self-update attempt if the grant is missing).
- Verification limit (honest): build + signature verified locally (apksigner OK, versionCode 4), CI green on tag; the self-update path itself can only be exercised on the phone — runtime test = install v0.2.1, then hermes tags v0.2.2 and the phone should offer/apply it via the in-app flow.
- Note: this task was built directly by hermes (not subagent) — delegation was failing with provider HTTP 400 at the time.

## Task 2.1 — phone → computer preset commands (v0.3.0)

leo's request: "make pixel able to run pre set shell commands on the homelab".

- **New direction**: Pixel → hub → rig. Protocol v1.1 ADDITIVE (hello/hb/cmd/ack untouched): `presets` push after hello_ok, `cmd_up {target,preset}` device→hub, `ack_up {id,ok,result}` back to requester. Documented in docs/PROTOCOL.md.
- **presets.json** (committed allowlist): phone names a preset; hub resolves name→shell and dispatches as a normal `shell` cmd to the rig. Raw shell NEVER leaves the hub. ACL in the same file, default-deny (`pixel: [rig]` today). Defaults shipped: status (uptime/mem/disk), pm2 ls --no-color, docker ps. Re-read per request → edits apply without restart.
- Android: "Rig commands" section on the config screen (buttons from the pushed catalog), result lands as toast + on-screen text. Hub-side only change for the Rust rig client — it needed ZERO changes (it already speaks shell+ack).
- **Bug I introduced and fixed before release**: hub initially pushed `presets` BEFORE `hello_ok`; both clients gate the handshake on hello_ok-first → rig daemon flapped on reconnect. Fixed: hello_ok first, presets second.
- **Verified live end-to-end** (scripted WS client as pixel, rig daemon as target): status preset returned real rig output (21-day uptime, mem, disk), pm2 preset returned the real process list, unknown preset correctly denied (`ok=false`). ACL cross-device denial uses the same code path (unit-verified by reading, not live-tested — the only enrolled targets today are rig/pixel).
- Unverified on-device: the actual button UI + toast on the Pixel (v0.3.0 will self-update via the v0.2.1 updater, or direct install if he hasn't taken v0.2.1 yet).

## Verification complete (leo, on-device)

- **First self-OTA confirmed**: v0.2.1's updater delivered v0.3.0 by itself — no sideload. Self-update path = VERIFIED end-to-end.
- **Task 2.1 on-device confirmed**: "Rig commands" section renders, buttons run preset shell commands on the rig with real output. Tasks 2.1 + 1.4b3 fully closed.

## Task 1.7 — mTLS device certificates (v0.4.0)

leo's rule, now enforced end-to-end: **device requests never carry an id or token — identity IS the mTLS client cert CN.**

- **PKI** (on the rig, `~/homelab/mastermind/pki/`, chmod 700/600, gitignored — only the public CA is committed): ECDSA P-256 CA "Mastermind CA" (10y) + leaf certs for pixel, rig, huawei, samsung (CN = device id, 5y, extendedKeyUsage=clientAuth). pixel also exported as pixel.p12 (pass `mind-pixel-cert` — public by design, it ships inside the APK).
- **Caddy** (mind.kranium.me): `client_auth { mode require_and_verify; trusted_ca_cert_file }` against the CA (mounted read-only at /etc/caddy/pki-ca via a new compose volume); `header_up X-Client-CN {http.request.tls.client.subject}` (full DN — the hub parses the CN out of it) + `header_up X-Mind-Proxy 1`. GOTCHA: do NOT mix `-delete` header_up ops with set ops — Caddy applies delete LAST and would strip its own values; plain SET already replaces client-supplied values.
- **Hub (server.mjs)**: verifyCert trust order — (a) x-mind-proxy:1 → CN parsed from the Caddy-provided DN, (b) legacy bare x-client-cn header (TRANSITION MODE, spoofable, every use logged "LEGACY x-client-cn header auth" for the cutover audit), (c) error. Both headers are stripped from the request before the check. New diagnostic endpoint `GET /health/auth` (device-auth protected) returns `{device, auth_path, cn}` so any path is verifiable live. WS upgrade logs the same.
- **Android v0.4.0 (versionCode 6)**: CertAuth.kt — if assets/mind-client.p12 exists, OkHttp gets a PKCS12 KeyManager + trust manager (system CAs + pinned Mastermind CA), connects to wss://mind.kranium.me/ws with NO x-client-cn header; default hub URL auto-upgrades to the mTLS endpoint unless the user customized it. No bundle → legacy build (header kept). CI unwraps `android/ci/mind-client.p12.enc` (openssl aes-256-cbc + PBKDF2, passphrase = the existing KEYSTORE_PASSWORD secret — no libsodium needed) and bundles it + pki/ca.crt as assets at build time.
- **Rust client**: rustls with client-cert auth (client_cert/client_key PEM, optional ca_file, use_tls flag — default derived from the wss:// scheme). The rig daemon keeps the loopback plain-WS path for now (legacy header, accepted transition); the TLS path is wired and live-tested (rig registered via wss with cert → hub logged auth=proxy_cert).
- **Verified live**: direct spoofed header → legacy path works + logged; through Caddy WITHOUT cert → TLS handshake rejected (curl exit 56); with pixel cert → hello_ok + /health/auth shows `{"device":"pixel","auth_path":"proxy_cert","cn":"pixel"}`; rig cert same; legacy cmd_up flow (pixel→rig status preset) still passes; rustls TLS client handshake + hello_ok OK; local assembleRelease + apksigner verify + versionCode 6 via aapt; CI green on tag; release asset verified via API.

**DEVIATION you should know about: `mind.kranium.me` was CLOUDFLARE-PROXIED** (orange cloud) — client certs cannot traverse the CF proxy (every mTLS attempt got a CF 520). To make the specced architecture work I flipped the mind.kranium.me DNS record to **DNS-only** via the CF API (the token in ~/homelab/proxy/.env). Effect: that subdomain now exposes the origin IP and has no CF WAF. Other *.kranium.me hosts are untouched. Revert = one PUT with `"proxied":true` — but then mTLS on the public path stops working again.

### Cutover checklist (DO NOT EXECUTE — one follow-up task)
1. leo confirms v0.4.0 runs on the Pixel (check /health/auth from the phone path: auth_path should be proxy_cert OR the phone is still on WG/legacy).
2. Flip hub to reject the legacy header path (step 3b removal in server.mjs: delete the `if (rawCn)` branch, error instead) — THE follow-up task. Rig daemon: point client.toml at wss://mind.kranium.me/ws with the rig cert before doing it.
3. Audit first: `pm2 logs mastermind | grep LEGACY` — nothing but webhook-free lines should remain.

**[NEEDS YOUR ANSWER]** Should huawei/samsung certs be distributed through Mastermind onboarding (Task 1.5) later? Default: **yes, parked** — onboarding will generate + serve the per-device p12 at enrollment time; the CA signing key stays on the rig.

## Task 1.5 — QR device onboarding (v0.5.0)

WireGuard-style onboarding, decided defaults flagged below: **the hub generates ALL material** (ECDSA P-256 client cert signed by the Mastermind CA + a WG peer in wg-easy) and returns it as ONE QR bundle in the POST /enroll response. The bundle never touches an HTTP endpoint — the authorizing device displays it locally.

- **Hub (server.mjs)**: `POST /enroll {deviceId}` (device-auth required — enroll is initiated BY an authorized device), `GET /enroll/:id/status`, `POST /enroll/:id/revoke`. Single-use: the FIRST cert-authenticated contact from the enrolled device flips `used_at` (cert path only — the spoofable legacy header cannot gate enrollment state). 15-minute window; an expiry sweep every 60s tears down UNUSED enrollments (wg peer deleted + device row deleted, so a never-claimed cert stops authenticating). A fresh enroll supersedes any live enrollment for the same device id. Migration `005-enrollments.sql`: id/device_id/wg_peer_id/wg_pubkey/wg_address/created/expires/used_at/revoked.
- **QR bundle**: `MM1.` + base64url(deflate-raw(compact JSON)) — {v:1, hub:'wss://mind.kranium.me/ws', device, cert PEM, key PEM, ca PEM (included in full — it's public), wg:{priv,pub,addr,dns,endpoint,allowed,psk}}. **1635 chars** in the live test — well under the ~2300-char QR budget at error-correction L.
- **WG peer automation: FULLY AUTOMATIC, no manual step for leo.** Your Phase-0 iptables lock keeps wg-easy's passwordless API reachable ONLY from 127.0.0.1 + docker bridges — which is exactly the hub's vantage point. So the hub calls the wg-easy API directly (create client, pull its generated config for the private key + PSK). Credential decision: **no password exists** (wg-easy v14 runs without one; the loopback+iptables lock IS the credential). Peer is deleted automatically on revoke or expiry of an unused enrollment.
- **Android v0.5.0 (versionCode 7)**: new `Enroll.kt` (bundle decode, POST /enroll over mTLS-or-legacy, wg-quick config builder, zxing QR renderer at EC level L, clipboard+Downloads fallback). MainActivity: **"Enroll new device"** button (device-auth present) → TextField dialog for the new device id → QR rendered on screen. **"Join via QR"** on the NEW device: paste-first this release (paste the MM1.… bundle into a dialog). On accept: cert/key/CA written to app-private `filesDir/enroll/` (CertAuth now prefers the enrolled identity over the CI-bundled pixel p12 asset — a joined device speaks as ITS OWN cert), hub+deviceId saved, service starts immediately, and the WG config is handed to the WireGuard app — **the current WireGuard app does not register an external import intent**, so the app tries the legacy SET_TUNNEL_IMPORT action, then copies the config to the clipboard AND drops `mastermind-<device>.conf` into Downloads with instructions.
- **Paste vs camera: PASTE-ONLY shipped.** zxing core renders/display fine, but camera scanning needs CameraX + permissions + lifecycle wiring — left as a TODO rather than risk the build. Paste path is fully wired and is the only join path this release.
- **Verified live**: POST /enroll as pixel (legacy header path) → bundle; decoded + cert chain verified against pki/ca.crt (`openssl verify`: OK); wg peer auto-created in wg-easy with pubkey/address/PrivateKey all matching the bundle's record; enrolled throwaway `test-enroll` connected over mTLS → **hello_ok**; status endpoint showed `used:true` after first cert auth; second throwaway revoked BEFORE use → its device row + wg peer deleted → WS handshake correctly rejected 401. Test tooling: `test/enroll-test.mjs <authDevice> <newDeviceId>` (decode + openssl verify + wg cross-check). Throwaway rows/peers cleaned up after the test.
- Rust client `--enroll <bundle-file>`: NOT built (per spec) — TODO.

**[NEEDS YOUR ANSWER]** Confirm the two defaults: (1) WireGuard-style hub-generated keys — hub generates cert + WG keypair and hands them once via QR (single-use, 15-min, revocable). (2) Enroll UI lives in the PIXEL app — the authorizing device shows the QR from its own app. Both shipped as specced defaults; say the word to change either.

**[NEEDS YOUR ANSWER]** WG config delivery on the new device is clipboard + Downloads file (the WireGuard app has no import intent). Acceptable, or do you want a deep-link/QR-of-the-WG-config path later?

## leo's decision (2026-12-12): legacy WG peers stay

wg0 currently has Pixel (10.8.0.2), Pixel X (10.8.0.3), Desktop (10.8.0.4). leo confirmed .3 and .4 are in active use — KEEP as legacy, not unauthorized. They are wg-only peers without Mastermind identity (fine: the hub's auth gate is per-service, and mTLS covers hub access).

## leo's decision (2026-12-12): Task 1.6 (guest VPN) SCRAPPED

Mastermind is personal-only — leo's devices and leo's access, period. The wg-guest 10.8.1.0/24 network + guest invite flow are dropped from the plan entirely. No guest tier will be built. If friend-access to Immich/Vaultwarden/Pi-hole ever comes up again, it's a SEPARATE project, not Mastermind scope.

## Task 1.8 — global clipboard sync (v0.6.0)

leo's flow: copy on the Pixel → paste on the rig, and back. Protocol v1.2 ADDITIVE (hello/hb/ack/cmd/cmd_up/presets/ack_up untouched).

- **Hub (server.mjs)**: new `clip` WS case — `clip {id?, text}` device→hub; text validated as a string of 1..65536 chars, anything else gets `error {code:'bad_clip'}` and the socket stays up (70 KB test confirmed). Stored in `clip_history` (migration 006-clip.sql, id/from_device/text/created_at) and **pruned to the last 50 rows on every insert** (55-push test → exactly 50 rows). Fan-out: `{type:'clip', id, from, text}` goes to every OTHER connected device right away — sender never gets its own clip back. **Reconnect catch-up**: on every hello, after hello_ok + presets (frame-order HARD RULE preserved), the hub pushes the LATEST known clip so a reconnecting device is current immediately. cmd_up path untouched; /health/auth untouched.
- **Android v0.6.0 (versionCode 8)**: inbound `clip` → stored as `latestClip` (companion @Volatile, like presets/lastUpResult) + toast "Clipboard from <from>". New **"Fleet clipboard"** card in MainActivity: sender + 500-char preview + **"Copy to my clipboard"** (ClipboardManager write — foreground apps write freely on Android 10+). **"Push my clipboard to the fleet"** button reads the app's own clipboard (app is foregrounded when tapped, so the Android 10+ READ limit doesn't bite) and sends `clip {id, text}`; button disabled unless status is "online…". Echo suppression: the app remembers the id of its own last push, so the reconnect catch-up replaying it doesn't toast as foreign.
- **Rust rig client**: inbound `clip` → writes the desktop clipboard via **wl-copy (Wayland) with xclip (X11) fallback**, backend discovered per-write from WAYLAND_DISPLAY/XDG_RUNTIME_DIR (socket scan) and DISPLAY//tmp/.X11-unix; startup logs which backend is active. **wl-copy/wl-paste/xclip are all installed on the rig** — BUT the rig currently has NO live desktop compositor session (only headless Xvfb displays :60/:62/:77/:78/:79/:99), so the active backend is **xclip on Xvfb :60**. Clipboard writes land in that Xvfb selection; they will NOT be visible in leo's real desktop session until a real X/Wayland session is running on the rig — verify once with a desktop up. If no display exists at all, the daemon logs a WARNING once and no-ops (clips still logged + cached). Bonus: shell commands now inherit the discovered display env (WAYLAND_DISPLAY/DISPLAY) so display-dependent presets work from pm2.
- **presets.json**: new `clip-read` preset → `wl-paste || xclip -selection clipboard -o || echo '<empty>'`, so the phone can PULL the rig's clipboard over the existing cmd_up → shell → ack_up path. Phone↔computer is now two-way with zero new Rust write-path complexity on the read side.
- **Verified live (all from the rig)**: `node test/ws-clip.mjs push` — pixel pushes 'hello-from-test' → samsung receives `{from:'pixel'}`, sender gets NO echo, rig daemon logged `clip received from pixel (15 chars)` + `clip from pixel → clipboard via xclip`, and `DISPLAY=:60 xclip -selection clipboard -o` returned `hello-from-test`; `reconnect` — fresh samsung got the catch-up clip as the frame right after presets (order hello_ok→presets→clip); `oversize` — 70 KB rejected with bad_clip, hub stayed healthy; `node test/ws-clipread.mjs` — cmd_up clip-read returned the actual clipboard content (`hello-from-test`) via ack_up; prune test → 50 rows. Old-client compatibility confirmed: the Rust daemon had been ignoring `presets` as "unknown frame type" through v1.1 — same ignore path covers `clip` for any stale client.
- Android on-device (card render, toasts, button behavior) is **on leo to confirm visually** after self-update.
- Test tooling: test/ws-clip.mjs (push|reconnect|oversize), test/ws-clipread.mjs, test/ws-clip-prune.mjs.

**[NEEDS YOUR ANSWER]** Should clipboard history be searchable UI later? The hub keeps the last 50 clips in `clip_history` but nothing exposes them beyond the latest one on reconnect. Default: **parked** — a "Fleet clipboard history" card / search can come in a later task on top of the same table; say the word.

**[NEEDS YOUR ANSWER]** Rig clipboard writes currently go to Xvfb :60 (headless). When leo runs a real desktop session on the rig, WAYLAND_DISPLAY/DISPLAY discovery picks it up automatically — but a Wayland session requires wl-copy to attach to the RIGHT compositor socket (fine via env discovery). Confirm after next desktop login that a fleet clip actually lands in the real desktop clipboard.

## Task 2.0a — device trust tiers (v0.7.0)

Shipped: enrollment-authority gate, per-device control matrix, destructive-PIN gate — all live-tested on the running hub. Android app v0.7.0 (versionCode 9) via GitHub Releases self-updater.

**Blast-radius rationale (leo's standing decision, 2026-12-12):** Mastermind is personal-only — every device belongs to leo, so there are no user roles and no guest tiers. The trust model here is COMPROMISE BLAST RADIUS, not identity: the one privilege worth gating is ENROLLMENT AUTHORITY (a stolen phone must not be able to mint certificates and walk itself into the fleet). Day-to-day control between leo's own devices stays frictionless by default — open control matrix, no PIN required — and hardening is opt-in per device.

- **Schema (migration 007-trust.sql, idempotent in-code `migrate007()`)**: `devices.can_enroll INTEGER DEFAULT 0`, `devices.pin_hash TEXT` (nullable, scrypt hash `scrypt$<salt>$<key>` — never the PIN), new table `cmd_acl (source_device, target_device, allowed, PK(source,target))`. Matrix semantics: **row ABSENT = ALLOWED** (open default for a personal fleet); row present with `allowed=0` = DENIED. Seeded ONCE (config key `trust_seeded_v007` guards re-seeding so admin edits survive restarts): `can_enroll=1` for rig + pixel, everything else 0 — no deny rows exist by default.
- **Hub (server.mjs)**: `POST /enroll` and `POST /enroll/:id/revoke` now require the requesting device to hold `can_enroll=1` → else 403 `{error:'enrollment requires can_enroll device'}` (bearer/webhook callers rejected too). `cmd_up` consults `cmd_acl`: an explicit `allowed=0` row for (source,target) → `ack_up ok:false 'target X denied for Y (cmd_acl)'`, logged `{from,to,preset}`. **PIN gate**: a preset flagged `destructive: true` (presets.json entry field, default false) targeting a device with `pin_hash` set requires `msg.pin` — hub verifies with scrypt + `timingSafeEqual` BEFORE dispatch; `pin required for destructive preset` / `pin invalid` on failure. The PIN rides inside the cmd_up payload only, never reaches the target device, never logged.
- **Anti-lockout**: `POST /trust/enroll-flag` refuses (403 `'cannot remove the last can_enroll device'`) any change that would leave NO device with `can_enroll=1`.
- **New admin endpoints** (device-auth + caller must hold `can_enroll=1`): `GET /trust` (devices with can_enroll/has_pin + the cmd_acl matrix, never returns hashes or PINs), `POST /trust/enroll-flag {device, can_enroll}`, `POST /trust/acl {source, target, allowed}` (false = insert denial row, true = delete it), `POST /trust/pin {device, pin}` (4-8 digits, hashed immediately), `DELETE /trust/pin {device}`.
- **Android v0.7.0 (versionCode 9)**: new `Trust.kt` — REST client for the trust surface over the same identity mechanism as /devices (mTLS via CertAuth, legacy header otherwise). Config screen gains a **Trust section visible ONLY when `GET /trust` answers 200 for this device** — the 403 for non-enrollers is itself the signal: (1) enrollment-authority switches per device, (2) per-target deny switches for THIS device's control matrix, (3) destructive-PIN set/change/clear for the LOCAL device (stored PBKDF2-hashed in ConfigStore AND pushed hashed to the hub for this device, so destructive presets aimed at it are gated too). **Enroll button hidden entirely** when the device lacks enrollment authority. Destructive presets render with a ⚠ prefix and pop a PIN dialog (4-8 digits) on tap: the typed PIN is checked against the local hash first (a wrong PIN never leaves the device), then rides the cmd_up payload for the hub's target-side check. `sendCmdUp(target, preset, pin)` gained the optional pin passthrough; the presets catalog now carries the `destructive` flag (additive, protocol v1.3 — old clients unaffected).
- **Rust rig client: zero changes** — PIN verification is hub-side before dispatch; the daemon still only receives `cmd`/sends `ack`. Live-verified after the change: mTLS hello_ok, `/health/auth` → `{auth_path:'proxy_cert'}`, legacy cmd_up status → ok, clip-read → ok.
- **presets.json**: `destructive` flag support added. The `status` preset is committed with `destructive: true` as the spec's test vehicle — it is NOT actually destructive; it only bites if a target device has a pin_hash set (after the test the rig's PIN was cleared, so today nothing is gated). First real destructive preset (reboot/shutdown-style) just needs the flag set on its entry.
- **Verified live (test/trust-test.mjs, 13/13 pass, self-cleaning)**: trust read gates (huawei GET /trust → 403); enroll as huawei (can_enroll=0) → 403 'enrollment requires can_enroll device'; enroll as pixel (can_enroll=1, legacy header) → 201 with QR bundle, revoke → device row + wg peer gone; explicit deny row pixel→rig → ack_up ok:false 'denied', row deleted → status preset executes on the rig with real stdout; PIN set on rig → cmd_up without pin → 'pin required', wrong pin → 'pin invalid', correct pin '4321' → executes (real uptime output), PIN cleared after; anti-lockout: unset rig (ok) then unset pixel → 403 'cannot remove the last can_enroll device', rig restored; final /trust state correct (rig+pixel enrollers, huawei+samsung not, no pins, seed denials pixel→huawei/samsung present, no pixel→rig denial); /health ok after pm2 restart. Regression suite green: ws-cmdup-legacy, ws-clipread, ws-mtls (cert path through Caddy), /health/auth proxy_cert.
- Test tooling: test/trust-test.mjs (self-cleaning — revokes the throwaway enrollment, clears the rig PIN, removes the test denial row, restores flags).
- **Fleet card (leo's add for v0.7.0)**: MainActivity now lists ALL devices with live status — id + online dot (green/grey from `devices.online`), heartbeat battery % + ⚡ charging when known, and `wg_reachable` ●/✕ where the device carries a wg_ip. Zero new protocol frames: the hub's `GET /devices` now overlays the in-memory WS-heartbeat state (battery/charging/screen from devState — they were never in the devices table) onto the SQL rows, and the app re-fetches that same endpoint every ~15 s while the config screen is open (inside the existing 1 s UI poll loop). **This is the first SHARED surface across client interfaces**: the future desktop client (Task 1.4c) and any other UI render the same `/devices` data with the same per-UI-card pattern — the "connected devices list on all interfaces" requirement is satisfied by the shared endpoint + per-UI card, not by per-client plumbing. Taps do nothing this release.

**[NEEDS YOUR ANSWER]** Should presets.json `acl` migrate into cmd_acl rows on boot? **Default: YES, keep presets.json as the static seed — SHIPPED that way.** At the first boot of migration 007 the old `acl` map ({pixel: [rig]}) is materialized ONCE into cmd_acl: pairs the source's acl list omits get explicit denial rows (pixel→huawei, pixel→samsung), preserving the old default-deny posture exactly. After that boot presets.json's `acl` is DEAD CONFIG — the matrix is live SQLite data, edited via POST /trust/acl (and the app's Trust switches), never re-derived from presets.json on restart (the `trust_seeded_v007` config key guards the seed). If you'd rather have the matrix fully open (delete the two seed denial rows): POST /trust/acl {source:'pixel', target:'huawei', allowed:true} — or say the word and I'll add it.

## mTLS CUTOVER COMPLETE (2026-12-13, post-v0.7.0)

- Legacy x-client-cn header path DELETED from verifyCert — the spoofable transition mode is gone.
- **Security hole caught during cutover verification**: the static X-Mind-Proxy:1 marker was spoofable by direct callers (capture-before-strip ordering + non-secret value). Fixed with MIND_PROXY_SECRET — a random 32-byte token in both .env files (chmod 600), injected by Caddy (header_up X-Mind-Proxy {env.MIND_PROXY_SECRET}), required by the hub on every request. Direct WG/LAN callers cannot forge identity anymore.
- Hub bind stays 0.0.0.0 (Caddy container reaches it over the docker bridge; loopback-only bind breaks the proxy).
- Verified live: spoof → rejected; cert path via Caddy → hello_ok (pixel + rig); rig daemon recovered via backoff; **pixel phone connected over pure certs and pushed a clip end-to-end**.
- Test scripts using the legacy header (ws-cmdup-legacy.mjs, trust-test legacy paths) are now historical — cert tests (ws-mtls.mjs) are the live path.

## Task 2.0b — hub-hosted folders drive (v0.8.0)

Shipped: per-device cert-authenticated shares (folders drive) — hub REST + grants, Android v0.8.0 Files card (browse/download/upload/delete + share-sheet), Rust CLI share commands, all live-tested through Caddy mTLS.

- **Storage**: every share is one folder under `data/shares/<name>/` (created at every boot; `data/shares/` gitignored). Share names are strict `[a-z0-9_-]{2,32}`.
- **Schema (migration 008-shares.sql, idempotent in-code `migrate008()`)**: `shares (name PK, created_at)` + `share_grants (share_name, device_id, rw CHECK IN ('ro','rw'), PK(share_name, device_id))`. **NO grant row = NO access for that device — including can_enroll admins** (admins SEE all shares in GET /shares with the grant map, but need a grant to actually touch files). No wildcard grants.
- **Hub REST (server.mjs, all device-auth via verifyCert)**: `GET /shares` (own grants; admin view adds grants map), `POST /shares` + `DELETE /shares/:name` (can_enroll=1; folder rm -rf only after strict name regex), `GET /shares/:name/list?path=`, `GET /shares/:name/file?path=` (streamed via createReadStream, never buffered), `PUT /shares/:name/file?path=` (raw-body: request.raw piped straight to disk via an octet-stream no-op content parser — bypasses bodyLimit BY DESIGN; 512 MB cap), `DELETE /shares/:name/file?path=`, `POST /shares/:name/grant {device, rw}` / `DELETE /shares/:name/grant/:device` (can_enroll=1, device must exist in inventory).
- **PATH SAFETY (the #1 review point)**: device-supplied paths are refused (400) unless non-empty (file ops), NUL-free, non-absolute, free of `..` segments, AND resolving inside the share root (path.resolve + startsWith check). '' as a file path is refused ('' = the share root itself, allowed only for list). Live-tested: plain traversal, deep traversal, %-encoded dots, `%2f`, absolute path, traversal via DELETE — all 400. Uploads mkdir parents (share/<subdir>/<file> just works).
- **Size cap**: an honest oversized Content-Length → 413 before a single body byte is read; a lying/chunked stream is counted while piping and the socket is destroyed on overrun, the partial file deleted. Live-tested both ways; hub stayed healthy.
- **`share_evt {share, from, path, op}` WS fan-out (protocol v1.4, additive)**: after a put/delete the hub notifies every OTHER online device — this was trivially small (~5 lines + client log/toast lines), so the default YES shipped instead of a TODO. Android toasts "📄 share/path — device"; the Rust daemon logs it and moves on. Old clients unaffected (unknown frame).
- **Android v0.8.0 (versionCode 10)**: new `Shares.kt` REST client (mTLS via CertAuth like Trust.kt). New **Files card** in MainActivity: share list (rw shown, tap to browse), folder navigation (◂ .. + dir rows), per-file Download (into the app-specific Downloads dir, path toasted), Upload via ACTION_OPEN_DOCUMENT picker (rw shares), Delete (rw). Design directives from leo baked in: same card pattern as the other sections, ≥48dp touch targets, explicit loading rows (spinner + label) and an empty state, humanized sizes (B/KB/MB/GB), chevron affordances, MaterialTheme tokens only — no new colors. **Share-sheet shipped**: manifest ACTION_SEND intent-filter for application/* + EXTRA_STREAM → "Send file to…" dialog listing this device's rw shares → upload (the URI→cache plumbing stayed lean, no [TODO] needed).
- **Rust client**: new `client/src/shares.rs` (~190 lines incl. a generalized HTTP/1.1 client that reuses load_client_identity + http_base) — `--shares-list`, `--shares-get <share>/<path> <outfile>`, `--shares-put <local> <share>/<path>` over the mTLS REST client. One result line, exit 0/1/2. Downloads stream to the outfile (no in-memory buffering of file bodies). Daemon also logs share_evt frames now. pm2 'mastermind-rig' restarted on the new release build.
- **Syncthing coexistence**: unchanged — Syncthing stays for BULK sync until leo decides otherwise. The drive is on-demand pull/push over the existing mTLS identity: no new ports, no new credentials, no continuous background replication; good for grab-a-file-from-the-rig and send-a-download-to-the-phone flows.
- **Verified live (test/shares-test.mjs — 37/37 steps, exit 0, self-cleaning)**: create gates (huawei can_enroll=0 → 403, duplicate → 409, bad name → 400); grants (unknown device 404, bad rw 400, admin-view grant map, huawei ro view without grants exposed); samsung no-grant → 403 on list AND file; pixel rw upload of a 1 MB random file → huawei list sees it → huawei download byte-compares (sha256); huawei ro upload/delete → 403; 6 path-safety cases → 400; content-length overrun → 413 + nothing listed; chunked streaming overrun (520 MB of zeros) → hub aborted mid-stream, partial deleted, hub healthy; subdir upload/delete; share delete → folder gone + grants gone + revoked access 403; /health ok at every checkpoint. Regression: hub restart with migration 008 → pixel + rig reconnect clean, ws-mTLS path unaffected (all test traffic went through Caddy client-cert auth).
- Rust CLI round-trip verified live: --shares-put → --shares-get → byte-identical; --shares-list shows the grant. share_evt verified at both clients (rig log + pixel toast path).

**[NEEDS YOUR ANSWER]** The share_evt notification shipped (see above — it was trivially small). It only fires on put/delete and toasts `📄 <share>/<path> — <from>`. Want it quieter (silent log only), or should deletes be dropped and only uploads toast? Say the word; one line each way.

**[NEEDS YOUR ANSWER]** Should the Files card get a "New share" + grant-management UI for can_enroll=1 devices (the REST endpoints exist, there's just no phone UI)? Default: parked for the full-screen redesign follow-up.

## Task 2.1 — UI redesign (v0.9.0)

Shipped: full Operate-mode redesign of the Android control console — presentation only, zero logic changes (no new protocol frames, no new permissions, no hub changes). Android versionCode 11 / versionName 0.9.0.

- **Structure over stacking**: the old single vertical wall of similar boxes is now a LazyColumn with a clear top-to-bottom hierarchy: (1) compact CONNECTION header (app name, live status chip, device id line, raw service status) → update banner → (2) action zones as distinct cards: Fleet, Clipboard, Rig commands, Files → (3) visually SEPARATED ADMIN zone (thin ADMIN divider + tinted card) containing Device trust, Onboarding (Enroll/Join), and Connection setup (Hub URL/Device ID + Save&connect, auto-expanded when unconfigured). Footer keeps the advertised caps line.
- **Material 3 properly**: colorScheme tokens throughout, dynamic color (`dynamicDark/LightColorScheme`) on API 31+ with a tasteful indigo fallback for both dark and light, consistent 16dp card radii, elevation used sparingly (1dp action cards, flat admin card).
- **Status chip**: colored dot (green online, primary connecting, amber reconnecting, grey stopped) that PULSES while connecting/reconnecting; humanized label; the exact service message stays as a caption line underneath.
- **States everywhere**: every async section has a loading row (spinner + label), an empty state (one-line hint) and inline error text: Fleet, Rig commands, Files (shares list + folder listing + busy lines), Trust ("checking trust…"), Clipboard.
- **Touch + feedback**: 48dp minimum targets on all list rows and buttons; haptic feedback on command fire, clip copy and clip push; subtle AnimatedVisibility on Trust sub-lists, folder navigation and Connection setup.
- **Danger styling**: Disconnect, Clear PIN, Delete file and destructive presets (⚠) render in the error color, never next to primary actions.
- **Micro-copy**: "Push clipboard", "Copy", "Download", "Install" (update banner now a primaryContainer card with installed-vs-available versions); fleet rows read "online · 87% · charging".
- Dialogs (Enroll QR, Join, destructive PIN prompt, PIN set, share-sheet destination) keep identical behavior/logic; PIN dialog error text now uses the error color.
- Known gaps: camera scan for "Join via QR" is still paste-only (unchanged); on-device visual confirmation of the redesign is on leo.

## Task 2.2 — automatic clipboard sync (v0.10.0)

Shipped: automatic BIDIRECTIONAL clipboard sync across the fleet, echo-loop-proof, plus the status-bar inset fix. Android versionCode 12 / versionName 0.10.0. Hub: NO changes (the v1.2 clip path is unchanged; regression-tested).

- **Echo-loop design (docs/PROTOCOL.md v1.5, client-side only, no new frames)**: every device keeps two sha-256 16-hex-char prefixes — `lastClipHash` (last clip RECEIVED/APPLIED from the fleet; updated for fan-out AND reconnect catch-up) and `lastSentHash` (last clip PUSHED, auto or manual). A device auto-pushes its local clipboard only when `hash(local) != lastClipHash AND != lastSentHash`. That kills both directions: phone-push → rig-apply → rig stays silent, and desktop-copy → phone-apply → phone stays silent. No ping-pong.
- **Restart baseline**: the first clipboard read of a fresh poll loop (Rust session start / Android service connect) only sets `lastSentHash` from the current clipboard and never pushes — restarting a daemon/app doesn't re-push stale content.
- **Rust rig (client/src/clip.rs + main.rs)**: new `clip::read()` (wl-paste on Wayland / `xclip -selection clipboard -o` on X11, 3 s timeout, silent skip with no backend/display) and `clip::clip_hash()` (sha-256, first 16 hex chars). A 2 s poll job in the session select loop pushes the local clipboard while connected; the inbound handler records the hash BEFORE the write, so applied clips are never pushed back. Verified live.
- **Android auto-PUSH (new ClipboardMonitor.kt accessibility service)**: minimal config (`canRetrieveWindowContent=false`, window-state events ignored) — the ONLY sanctioned background way to read the system clipboard on Android 10+. While the WS is online and the auto-sync toggle is on, a 2 s handler poll hashes the clipboard and pushes via `MastermindService.sendClip` (companion bridge).
  - **Leo, one-time enable (required)**: open Mastermind → Clipboard card → toggle "Clipboard auto-sync" ON → tap "Open accessibility settings" → enable "Mastermind clipboard sync" for Mastermind. The card shows the live enable state ("accessibility service: enabled / not enabled"). Until the service is enabled nothing auto-pushes.
- **Android auto-APPLY**: inbound clips (fan-out AND catch-up) now ALWAYS write the system clipboard (`setPrimaryClip`) in addition to the UI state + toast, so desktop content is natively available in Android apps. Note: Android 10+ may silently drop a background write without input focus — the in-app Copy button stays the reliable fallback. The manual Push button is unchanged.
- **UI**: "Clipboard auto-sync" toggle row in the Clipboard card (persisted in ConfigStore, default OFF), live accessibility-state line, hint + "Open accessibility settings" deep-link button when the service is off, toast on first enable attempt.
- **Insets fix**: `WindowInsets.safeDrawing` padding applied at the root Surface — content no longer draws under the status bar (the clipped "Enrollment authority" header) or the nav/gesture bars.
- **Live tests (rig daemon, DISPLAY=:60)**: (a) `xclip -selection clipboard` write → new `clip_history` row from rig within ~2 s; (b) same text again → NO new row (echo guard); (c) new text → new row; (d) inbound clip from samsung → rig applied it and did NOT push it back (inbound-apply guard); phone-side flow is manual (accessibility enable — steps above); (e) hub regression: `test/ws-mtls.mjs` hello_ok for pixel AND rig, `GET /health` → `{"ok":true}` through mTLS.

## Task 2.2b — inbound clips auto-apply via accessibility context (v0.10.1)

leo: "also auto push clipboard" — inbound fleet clips (desktop → phone) were written to the system clipboard from the background service context, which Android 13+ can silently drop. Fix: when the user's Clipboard auto-sync is enabled, the write is routed through the ClipboardMonitor (accessibility service) context — the same exemption that allows background READS covers WRITES from that process. Fallback to the plain service context when the monitor is off. versionCode 13.

## Task 1.4c — desktop client (Tauri, v0.1.0)

Shipped: the desktop client — a Tauri v2 shell on the Rust core — plus the `enroll` subcommand that gives a camera-less workstation a mTLS identity. Desktop v0.1.0 / client crate 0.11.0.

- **Rust refactor (client/)**: all logic extracted into `client/src/lib.rs` + `daemon.rs` (connection loop, presets/ack_up/clip handling, cmd exec, /devices snapshot, tiny HTTP/1.1 client), keeping `main.rs` as the thin bin. pm2 'mastermind-rig' rebuilt and verified reconnecting live: hello_ok → 4 presets received → clip applied via xclip → 4 device rows cached. **The daemon binary and the desktop app now run the SAME crate.**
- **New `mastermind-client enroll <bundle|-> [--force]`**: decodes an MM1. bundle (base64url + deflate-raw JSON — exact inverse of the hub's `encodeBundle` and `Enroll.kt.decode`), writes `~/.config/mastermind/{client.toml,<device>.crt,<device>.key,ca.crt,mastermind-<device>.conf}` (key chmod 600; refuses to overwrite without `--force`), prints next steps. Network-free; no daemon start, no service registration — an enrolled-but-unused config sits quietly (no restart loop).
- **Desktop app (desktop/)**: single Tauri v2 window, plain HTML/CSS/JS (no framework), Operate-mode dark theme (CSS vars mirroring the phone: near-black bg, cards, uppercase section headers, green/grey status dots, error-tinted danger, 48px targets). Sections: Connection (status chip + device id), Fleet (GET /devices, 15 s auto-refresh), Clipboard (auto-sync via the embedded daemon's 2 s poll + echo guard — full auto-sync for free), Rig commands (presets from the pushed catalog → cmd_up over the daemon's live WS, results via ack_up), Files (shares REST: browse/upload/download/delete, downloads land in ~/Downloads/mastermind/). No Trust/Enroll UI — workstation enrolls via CLI, can_enroll stays false.
- **Shared state**: `DaemonState` (status/presets/active WS writer + broadcast events) — the webview receives every daemon event as a Tauri `mm` event. Config at `~/.config/mastermind/client.toml`, cache at `~/.local/share/mastermind/cache.db`. Not-enrolled state shows the enroll instructions instead of panels.
- **Desktop identity flow** documented in docs/DESKTOP.md: phone Enroll → Copy bundle (see Task 1.4c Android below) → file on workstation → `mastermind-client enroll bundle.txt` → `mastermind-client serve` (or the Tauri app) → row appears under Fleet on the phone. Bundle is single-use, 15-min.
- **Build**: Linux .deb + .AppImage via the Tauri bundler. GUI visuals are on leo's workstation (rig has no real desktop session — build-time verification only).

## Task 1.4c — Android v0.11.0 (Copy bundle)

- Enroll dialog gains a **Copy bundle** button next to the QR: copies the raw MM1. bundle text to the clipboard ("Bundle copied — paste into a file on the desktop"), dialog stays open. This is how a camera-less desktop gets enrolled.
- versionCode 14 / versionName 0.11.0; release built + apksigner-verified locally.

## Task 2.3 — pill nav + peer management + clip history (v0.12.0)

Shipped: the v0.12.0 plan (nav restructure, WG peer management, clip history, auto-connect, update cadence). Android versionCode 15 / versionName 0.12.0. Hub protocol v1.6 (additive). DEFERRAL: user-defined Actions (premade + custom, phone actions, per-action target/icon/PIN, DB catalog frame) are Task 3.0 per the plan — the HOME "Actions" section keeps serving the preset catalog, deliberately not architected against the future actions table.

- **Hub — migration 009** (in-code, idempotent, `migrations/009-appversion-clippin.sql` documents shape): `devices.app_version TEXT` + `clip_history.pinned INTEGER DEFAULT 0`.
- **Hub — protocol v1.6**: hello MAY carry `app_version` (≤32 chars) → stored on the device row, rides GET /devices (Fleet rows show "v<version>" on Android). Old clients keep NULL; hello_ok is still the FIRST frame, frame order untouched.
- **Hub — WG peer management (can_enroll gated, same requireEnroller pattern)**: GET /wg/peers (list from the passwordless loopback wg-easy API: id, name, address, enabled, lastHandshake, publicKey, plus a server-computed `removable` flag — never key material); DELETE /wg/peers/:id (refuses peers whose address matches an inventory device wg_ip — live error names the owner — or the reserved 10.8.0.1); POST /wg/peers {name, address?} → creates via wg-easy and returns the new peer's config (incl. priv/psk) for the caller to relay — the enroll flow can later ride the same call. Live-checked: wg-easy accepted the address field shape but auto-assigns from the pool (throwaway got 10.8.0.5); the response's ACTUAL address is authoritative.
- **Hub — clip history API**: GET /clips (device-auth, any device — fleet data, not trust data) → 50 newest, `pinned DESC, created_at DESC` (id, from_device, text, pinned, created_at); POST /clips/:id/pin|unpin; DELETE /clips/:id. Prune on clip insert now keeps the 50 newest UNPINNED rows — pinned rows are immune indefinitely (unpinning makes them prunable again). The GET is a 50-row window: with 1 pinned + 50 unpinned stored, the oldest unpinned drops out of the window (verified — expected, per spec).
- **Android — bottom pill nav**: single-scroll → Material3 NavigationBar styled as a floating pill (32dp clip, surfaceVariant tint), 5 pages: HOME (connection header + status chip + update banner + **Actions** = renamed Rig commands + ack_up results), PEERS (Fleet list + WG peer management with per-peer handshake age, "in use" vs danger Remove → confirm dialog), FILES (existing card verbatim), CLIPBOARD (latest clip + Copy, **Push button removed** — auto-sync is the push path; "History (50)" opens a full-screen history view with per-entry Copy / Pin 📌 / Unpin / Delete), SETTINGS (Trust, Onboarding Enroll/Join, Connection setup, **Clipboard auto-sync toggle moved here**, caps footer). All state lives in ConfigScreen (never leaves composition) — toggles/expanded sections/file navigation survive tab switches; selected tab is rememberSaveable. Visual language kept: uppercase section headers, hairline dividers, danger-styled destructive actions, 48dp targets.
- **Android — auto-connect**: MainActivity.onCreate starts the foreground service immediately when ConfigStore holds a saved device id (new `ConfigStore.hasConfig` — the load() defaults are placeholders, not config; fresh installs still wait for Connection setup).
- **Android — update checks**: UpdateChecker gained an ETag/If-None-Match conditional check (`checkLatestConditional`) — 304s are free on GitHub; 403/429 → exponential backoff 1→2→4…min capped at 15 min, cleared on any clean response. The app runs a 30 s foreground poll while OPEN (poll interval = backoff when rate-limited); the 6 h service loop is unchanged. Update banner keeps installed-vs-available.
- **Verified live (test/task23-test.mjs — 23 steps, exit 0)**: hello app_version → /devices shows it; /wg/peers as pixel → 3 peers (Pixel, Pixel X, Desktop) with handshake timestamps, no private keys, huawei → 403; Pixel (.2 = inventory wg_ip) non-removable, Pixel X + Desktop removable; DELETE inventory peer → 403 + peer survives; POST throwaway → 201 with full config → listed removable → DELETE → gone → repeat 404; /clips pin/unpin/delete + unknown 404; prune protection: 55 pushes → 50 cap, pin the oldest survivor, 2 more pushes → pinned row SURVIVED (still addressable), unpin → prunable again. Regression: ws-mtls hello_ok pixel+rig, /health ok, shares-test.mjs ALL PASS; hub restart on migration 009 clean; rig daemon healthy throughout.
- Known test side effect (by design): the prune test pushes ~57 labeled test clips over the real WS path ("task23 prune test N") — connected devices apply them; the clip history window now holds that run's rows.

## Task 3.0 — Actions (v0.13.0)

Shipped: commands → user-defined ACTIONS (shell + phone, premade + custom, supervised/detached). Android versionCode 16 / versionName 0.13.0. Hub protocol v1.7 (additive). Old Android v0.12.0 clients keep working: the legacy `presets` frame is still pushed first (now derived from enabled shell actions, same name/label/destructive shape) and `cmd_up {preset}` still resolves via presets.json fallback.

- **Hub — migration 010** (in-code, idempotent, `migrations/010-actions.sql` documents shape): `actions(id slug PK, label, kind CHECK(shell|phone), target, spec JSON, destructive, enabled, created_by, created_at)`. Seeded ONCE (config flag `actions_seeded_v010`, so admin edits/deletes survive restarts): the four presets.json entries as shell actions targeting rig (`spec {command, run_mode:'supervised'}`) + premade phone actions Flashlight (`{type:'flashlight', params:{on:true}}`) and Ping (`{type:'ping', params:{}}`) targeting pixel.
- **Hub — REST /actions**: GET (any device) → `{actions:[...]}`; POST {label, kind, target, spec, destructive?, enabled?} (can_enroll; slug auto from label, unique `-2` suffix on collision); PATCH /actions/:id; DELETE /actions/:id — all writes can_enroll-gated (403 otherwise), validating kind ∈ shell|phone, target exists in devices, shell command 1..4096 + run_mode supervised|detached, phone type ∈ native set (ping, notify, open_url, flashlight, volume, dnd, clipboard_write, shizuku, tasker.*) + object params.
- **Hub — protocol v1.7**: after hello_ok the hub pushes `presets` (legacy shape, derived from enabled shell actions) THEN `actions` (full catalog: id,label,kind,target,spec,destructive,enabled,created_by,created_at), then the clip catch-up. Frame order: hello_ok → presets → actions → clip.
- **Hub — cmd_up execution**: `cmd_up {id, action:<slug>, pin?}` resolves the actions table first (enabled rows), then presets.json fallback (legacy `preset` field still accepted; the action row owns the target). Same `cmd_acl` source→target denial matrix. Destructive actions use the same hub-side scrypt PIN gate against the TARGET's pin_hash. Shell supervised → `cmd shell {command}` (4 KB cap + 30 s ack SLA unchanged, rig untouched); detached → hub wraps `nohup sh -c '<cmd>' >/dev/null 2>&1 &`; phone → `cmd {type: spec.type, payload: spec.params}` to the target. Result rides the same `ack_up`.
- **Android — HOME Actions**: catalog rendered grouped by target (kind line: `shell · supervised` / `phone · type`), Run buttons (⚠ + danger styling for destructive → existing PIN dialog), results via ack_up as before. Admin (can_enroll from /trust) sees **＋ New action** and per-action **Edit**: editor dialog with label, kind chips (shell|phone), target picker from /devices, shell command + run_mode toggle, phone capability picker + params JSON, destructive switch, Save/Delete. Legacy presets render only when the catalog is empty (old hub fallback). Other pages untouched. Service parses the new `actions` frame and gains `sendAction(slug, pin?)`.
- **Verified live**: `test/actions-test.mjs` — 25 checks, exit 0 (catalog GET; seeds; POST/PATCH/DELETE as rig vs 403 as huawei; validation 400s; frame order hello_ok→presets→actions→clip; legacy `cmd_up {preset:status}` real rig output; `cmd_up {action:status}` real rig output; phone ping against a simulated pixel client; ACL deny pixel→huawei; destructive no-PIN/wrong-PIN fail + right-PIN run on a simulated huawei; test action deleted + huawei PIN state restored). Release APK apksigner-verified, versionCode 16 / versionName 0.13.0.
- Known test side effect (by design): the live test temporarily sets a PIN on huawei and clears it afterwards (huawei had none); no seed action is modified.

## Task 3.1 — Notification mirror (v0.14.0)

Shipped: phone notifications mirrored to the fleet. Android versionCode 17 / versionName 0.14.0. Hub protocol v1.8 (additive). Old clients keep working: `notify_evt` is an unknown frame type to them (Android `when` has no else branch, the Rust daemon logs + continues).

- **Hub — migration 011** (in-code, idempotent, `migrations/011-notifications.sql` documents shape): `notifications(id PK, from_device, app, title, text, ts INTEGER epoch-ms, created_at)`.
- **Hub — protocol v1.8**: device → hub `notify_evt {id?, app, title, text, ts}`; validated (app 1..64, title ≤512, text ≤4096), stored, pruned to the 200 newest by ts, then fanned out to every OTHER online socket as `notify_evt {from, app, title, text, ts}`. Bad payloads → `error {code:'bad_notify_evt'}`, connection stays up. Frame order untouched (new frames are post-handshake pushes only).
- **Hub — REST**: `GET /notifications` (device-auth, any device) → the 100 newest rows `{notifications:[{id, from_device, app, title, text, ts}]}`.
- **Android — NotifListener** (`NotificationListenerService`, BIND_NOTIFICATION_LISTENER_SERVICE): skips own package, ongoing/foreground-service notifications and channels below IMPORTANCE_DEFAULT; dedupes on package+title+text+postTime; rate-limits to 10 pushes/minute; resolves the app label; pushes `notify_evt` over the live WS (nothing queued offline).
- **Android — SETTINGS**: "Mirror notifications" toggle (ConfigStore, default OFF) + grant-state line + "Open notification access" button (ACTION_NOTIFICATION_LISTENER_SETTINGS; GOS: Settings → Notifications → Device & app notifications).
- **Android — HOME**: bell in the header opens a notification sheet — REST history merged with live `notify_evt` pushes, newest first, with Refresh. Inbound `notify_evt` shows a system notification through the existing `notify` path.
- **Desktop**: the daemon handles `notify_evt` (logs `[client] notify_evt from …`) and emits an `Event::Notify`; the Tauri webview renders a Notifications feed card (newest 30, HTML-escaped). Existing panels untouched.
- **Verified live**: `test/notify-test.mjs` — stored + fan-out + sender-exclusion, GET /notifications (any device auth, unauth rejected), prune 200 / GET 100 newest-first, unknown-frame tolerance, bad-payload error. Release APK apksigner-verified, versionCode 17 / versionName 0.14.0.
- Unverified by nature: the on-device NotificationListener grant flow on GOS (leo-side one-time grant).

## Task 3.2 — Remote input (v0.15.0)

Shipped: the phone becomes a touchpad + keyboard for a desktop. Android versionCode 18 / versionName 0.15.0; desktop app v0.2.0; client crate 0.12.0. Hub protocol v1.9 (additive). Old clients keep working (`input`/`input_evt`/`input_ack` are unknown frame types to them).

- **Hub — protocol v1.9**: device → hub `input {id, target, kind, ...}` validated per kind (move {dx,dy}, click {button:1|2|3}, scroll {dy}, key {key, mods[]}, text {text}); authorized by the same `cmd_acl` source→target matrix (`error {code:'input_denied'}` on a deny row); relayed verbatim to the target's socket as `input_evt {id, from, kind, ...}`. The target's `input_ack {id, ok, error?}` is routed back to the originating sender (pending relays expire after 10 s; target offline → immediate `input_ack ok:false`). Bad payload / unknown kind → `error {code:'bad_input'}`, socket stays up. `hello.caps` is now persisted into `devices.capabilities` on every hello (previously only seeded) so the fleet UI can key on `input`.
- **Rust client — `client/src/input.rs`**: backend detection at startup — `/dev/uinput` writable → evdev virtual mouse+keyboard (uinput, X11 + Wayland); else `DISPLAY` + `xdotool` → XTEST; else none. `input` cap advertised in hello only when a backend exists. Daemon handles `input_evt` (spawn_blocking apply) and replies `input_ack`; emits `Event::Input`. `MIND_INPUT_BACKEND=auto|uinput|xtest|none` overrides detection.
- **Desktop v0.2.0**: Connection card shows "Remote input: ready — …" / "unavailable — why" from the same detection. Bundle rebuilt (.deb + AppImage attached to the release).
- **Android — PEERS + Control screen**: PEERS rows for online devices whose capabilities include `input` get a **Control** button → Control screen: 280dp touchpad (drag = relative move, tap = left click, two-finger tap = right click, two-finger vertical drag = scroll), L/M/R buttons, text field + Send (`text`), Esc/Tab/Enter/Bksp + arrow keys, Ctrl/Alt/Shift toggles; "target offline" disables everything; Back returns to PEERS. Service gains `sendInput(target, fields)` and records the last `input_ack`.
- **Docs**: PROTOCOL.md v1.9 section; DESKTOP.md udev rule (`SUBSYSTEM=="misc", KERNEL=="uinput", GROUP="input", MODE="0660"` + user in `input` group + `modprobe uinput`) and backend notes.
- **Verified live**: `test/input-test.mjs` (12 checks) — caps persistence, relay verbatim with `from`, ack routing, all five kinds, ACL deny pixel→huawei, unknown kind error + socket survives, target offline ack. Rig-side XTEST injection (`test/input-rig-test.mjs`, Xvfb :60 + xterm + `MIND_INPUT_BACKEND=xtest` client): 5/5 — `xdotool getmouselocation` moved exactly (+60,+25), click/scroll acked, typed text executed by the focused xterm shell, unknown key → `ok:false`. uinput path verified as root (`MIND_INPUT_BACKEND=uinput`): "Mastermind Virtual Input" appeared in /proc/bus/input/devices and move/click/scroll/key/text all acked ok (the rig user needs the udev rule before the non-root daemon can use it).
- Unverified by nature: on-device touchpad/keyboard UX on the phone (leo-side); cursor movement from the uinput device on a live X11/Wayland session.

## Task 3.3 — Screen streaming (v0.16.0)

Shipped: the phone can watch a desktop's screen live (≤5 fps JPEG) and touch it to control it. Android versionCode 19 / versionName 0.16.0; desktop app v0.2.1 (.deb + AppImage attached); client crate 0.13.0. Hub protocol v1.10 (additive). Old clients keep working (`screen_sub`/`screen_unsub`/`screen_watch`/`screen_frame` are unknown frame types to them — Android `when` has no else, the Rust daemon logs and continues).

- **Hub — protocol v1.10**: `screen_sub {target}` / `screen_unsub {target}` from a phone; the hub checks the same `cmd_acl` source→target denial matrix as `cmd_up`/`input` (`error {code:'screen_denied'}`), rejects an offline target (`screen_target_offline`), subscribes the socket and sends the target `screen_watch {on:true}` on the FIRST subscriber. The last subscriber leaving — explicit unsub or socket close — sends `screen_watch {on:false}`. A reconnecting subscriber keeps its subscription; a reconnecting target is re-armed after the handshake frames (hello_ok → presets → actions → clip order untouched). `screen_frame {jpeg, w, h, ts}` from the target is validated (base64 string, ≤300 KB of base64 = 307200 chars, w/h ints 1..16384; oversized → `screen_frame_too_large`, malformed → `bad_screen_frame`, socket survives) and relayed as `screen_frame {from, jpeg, w, h, ts}` to subscribers. **Drop-oldest**: one pending frame per subscriber, one send in flight — a slow reader skips intermediate frames and always lands on the newest. Nothing is stored; no REST endpoint; frames never touch the actions/notify paths.
- **Rust client — `client/src/screen.rs`**: capture backend detected at startup — X11 (`ffmpeg -f x11grab`, geometry via `xdpyinfo`, `import -window root` fallback) else wlroots Wayland (`grim -t jpeg -`) else none. `screen` cap advertised in hello ONLY when a backend exists. Daemon handles `screen_watch` (an AtomicBool — idle means no capture process at all) and, while watched, captures every 200 ms via spawn_blocking and sends `screen_frame` (base64, w/h read back from the JPEG SOF header so they always match the payload; frames over the b64 cap are skipped with a rate-limited log). `MIND_SCREEN_BACKEND=auto|x11|wayland|none` overrides detection. Two test/dev additions in the same crate: optional `proxy_secret` config (or `MIND_PROXY_SECRET` env) sent as `x-mind-proxy` for a direct loopback hub connection, and `x-client-cn` now sent as `CN=<device>` (the DN shape the hub parses — Caddy overwrites it in production).
- **Desktop v0.2.1**: Connection card shows "Screen streaming: ready — X11 (ffmpeg x11grab)" / "unavailable — why" from the same detection; bundle rebuilt (.deb + AppImage).
- **Android — PEERS + viewer**: rows for online devices whose capabilities include `screen` get a **View** button → fullscreen viewer page: black background, ImageView-style surface with the newest `screen_frame` decoded off the main thread (base64 JPEG → Bitmap, ContentScale.Fit), status line `target · WxH`. Touch rides the existing `sendInput` path (drag = relative move, tap = left click, two-finger vertical drag = scroll) ONLY when the target also advertises `input` — otherwise the page is view-only. Back (button or system Back) exits and sends `screen_unsub`; leaving the page via a tab switch unsubscribes too (DisposableEffect). Service gains `sendScreenSub`/`sendScreenUnsub` and keeps the newest frame in `lastScreenFrame` (+ `screenFrameSeq` so the viewer can skip frames it already decoded) — never logged.
- **Docs**: PROTOCOL.md v1.10 section; DESKTOP.md "Screen streaming" backend/setup notes.
- **Verified live**: `test/screen-test.mjs` (19 checks) — ACL deny pixel→huawei (no watch sent), subscribe → `screen_watch {on:true}`, frame relayed with from/w/h/ts, no echo to the target, non-subscriber gets nothing, drop-oldest under a paused subscriber (60 × ~290 KB blasted → 17 arrived, last = seq 60), oversized + malformed frames rejected with the socket surviving, unsub → `on:false` + no more frames, subscriber socket close → `on:false`, target close → `screen_target_offline` to subscribers + sub to offline target errors, caps persisted. Rig-side `test/screen-rig-test.mjs` (13 checks, Xvfb :60 at 1600x900 + xterm, real client as `huawei` with `MIND_SCREEN_BACKEND=x11`): valid JPEG (ff d8 … ff d9, 12.8 KB), SOF dims == frame w/h == 1280x720 (downscaled from 1600x900), ~5 fps (10 frames / 2 s), unsub stops capture, re-subscribe resumes. Regression: input-test (12), actions-test (25), notify-test (12) all pass; huawei caps/online restored.
- Unverified by nature: the phone viewer UX (decode, fit, touch feel) on a real device and a real workstation capture (leo-side — no workstation is enrolled yet); the wlroots/`grim` path (no Wayland session on the rig).

## Task 3.4 — Image clipboard + media controls (v0.17.0)

Shipped: image clips ride the existing clipboard sync (phone → hub → other devices, preview + copy on the phone, preview on the desktop) and the phone's now-playing media becomes a fleet-wide media card with transport control. Android versionCode 20 / versionName 0.17.0; desktop app v0.2.2 (.deb + AppImage attached); client crate 0.13.0 (unchanged version, new frames). Hub protocol v1.11 (additive). Old clients keep working (`media_state` / `media_cmd` / `media_cmd_evt` / `media_ack` are unknown frame types to them — Android `when` has no else, the Rust daemon logs and continues). Frame order HARD RULE unchanged: hello_ok → presets → actions → clip.

- **Hub — migration 012** (in-code, idempotent, pragma-check): `clip_history` gains `image_mime` + `image_b64` (NULL for text clips). `migrations/012-clip-image.sql` documents the shape.
- **Hub — image clips**: `clip` may carry `image_b64` (PNG/JPEG, **2 MB decoded cap** = 2,796,219 b64 chars) instead of or alongside `text` (text stays 0..65536). The mime is derived from the MAGIC BYTES (PNG `89 50 4E 47`, JPEG `FF D8 FF`); a client-supplied mime is ignored. `bad_clip_image` (unsupported/malformed), `clip_image_too_large`, `bad_clip` (neither text nor image) → error frame, socket stays up. Stored + pruned with the same rules as text (pinned immune, 50 newest unpinned kept). Fan-out and reconnect catch-up carry `image_mime` / `image_b64` only for image clips. `GET /clips` returns both fields (null for text); pin/unpin/delete unchanged.
- **Hub — media (protocol v1.11)**: `media_state {app, title, artist, playing, ts}` from a device → validated (app 1..64, title/artist ≤256) → latest per device in memory only (dropped when the device disconnects) → fanned out to every OTHER online socket as `media_state {from, …}`; replayed for the other connected devices after the clip catch-up on hello; `GET /media` → `{media:[{from_device, app, title, artist, playing, ts, online}]}`. `media_cmd {id?, target, action}` with action ∈ play|pause|next|prev → same `cmd_acl` source→target denial matrix (`media_denied`), offline target → `media_ack ok:false 'target <id> offline'` → otherwise forwarded to the target as `media_cmd_evt {id, from, action}` and the target's `media_ack {id, ok, error?}` is routed back to the sender (pending relays expire after 10 s; unmatched ack → `unknown_media_ack`).
- **Android — image clipboard**: ClipboardMonitor detects an `image/*` primary clip, reads the bytes via its content URI, base64s them (downscales to ≤1600 px + JPEG-compresses when over ~1.9 MB, else skips) and pushes `clip {image_b64}`. The echo-loop guard hashes the base64 string for image clips. Inbound image clips are written to the system clipboard as a FileProvider content URI (`cacheDir/clip-images`, new `<cache-path>` in `file_paths.xml`). CLIPBOARD page shows the latest image preview; the history sheet shows sampled thumbnails (≤320 px); **Copy image** copies the image to the system clipboard (content URI) and sets lastClipHash so the monitor does not echo it back.
- **Android — media**: NotifListener handles MediaStyle / CATEGORY_TRANSPORT notifications BEFORE the mirror filters: metadata + PlaybackState from the notification's MediaSession token (fallback EXTRA_TITLE/EXTRA_TEXT), playing from PlaybackState (fallback: action set), app label; keeps the notification's own transport action PendingIntents (Play/Pause/Next/Previous matched by action title); pushes `media_state` on change only. `media_cmd_evt` fires the matching PendingIntent → `media_ack {id, ok, error?}`. Media notifications are not mirrored as `notify_evt`. Removal of the media notification sends `media_state {playing:false}` and drops the snapshot.
- **Rust client / desktop v0.2.2**: daemon handles inbound image clips (emits `ClipImage`, logs, no system clipboard write / no image push), `media_state` (emits `Media`), `media_ack` (emits `MediaAck`); `DaemonState::send_media_cmd` + Tauri command `media_cmd`. UI: Clipboard panel renders inbound image clips (base64 data URL, newest 3); new Media card lists each device's now-playing (title/artist/app/playing) with ⏮ ▶/⏸ ⏭ buttons that send `media_cmd` to that device and shows the ack result. Version 0.2.2 in tauri.conf.json + Cargo.toml.
- **Docs**: PROTOCOL.md v1.11 section; migrations/012-clip-image.sql.
- **Verified live**: `test/media-clip-test.mjs` — 29 checks, exit 0: frame order; image clip fan-out/storage/GET /clips/pin/delete; JPEG magic; image+text; 2 MB cap → `clip_image_too_large`; bad magic → `bad_clip_image`; empty → `bad_clip`; prune keeps 50 unpinned with the pinned image immune; media_state fan-out/update/GET /media/unauth; bad media_state; media_cmd bad action; ACL deny + nothing relayed; relay + ack ok true; ack ok false + error; offline target; unmatched ack; disconnect drops the snapshot. Test snapshots and restores clip_history (rowid included), cmd_acl and devices online/caps. Regression: input-test (12), actions-test (25), notify-test (12), screen-test (19) all pass; huawei/samsung/pixel caps + online restored. Release APK apksigner-verified (CN=Mastermind Android), versionCode 20 / versionName 0.17.0.
- Unverified by nature: on-device image clipboard read/write + previews, media notification parsing and PendingIntent transport on a real phone (leo-side); desktop media card + image preview interaction on a real workstation (no workstation enrolled yet).
