# Kranium Mastermind — Three-Phone Control Plane Implementation Plan

> **For Hermes:** Use subagent-driven-development skill to implement this plan task-by-task.

**Goal:** Build a self-hosted device control plane on the kranium rig that unifies three Android phones (Pixel 11 Pro + Huawei Mate 20 Pro as daily phones, Samsung as an always-plugged-in desk satellite with AI voice + PhoneBox panel) into one Windows-Phone-Link-style system — device status, remote screen control, Tasker/script triggering, hotspot toggling, and AI assistant access — all inside leo's WireGuard VPN, zero third-party cloud.

**Architecture:** Thin-server-over-fat-clients. The rig (Hermes + Fastify, per the house convention) owns the control plane: a Fastify `mastermind` service (`pm2 mastermind :7020`) that talks to phones through our OWN Android client app (Kotlin, WS protocol with per-device identity — Task 1.4b) plus Shevery/ADB for privileged actions, scrcpy for screen mirroring, wg-easy's WireGuard for reachability, and Home Assistant for IoT. The legacy Hermes bridge (:8766) remains Hermes-agent tooling only — not a mastermind dependency. PhoneBox runs on the Samsung as the *local* desk panel pointing its Home-Assistant/webhook widgets at the rig. No new cross-device sync protocol is built (ClipDeck PLAN.md already covers native clipboard/file sync); this plan is the *command* layer, ClipDeck is the *data* layer.

**Tech Stack:** Fastify + pm2 (server), existing Hermes android relay bridge (WS, :8766), scrcpy + ADB over VPN (screen control), **Shevery** (Apache-2.0 Shizuku fork — watchdog-managed Shizuku + biometric gate + Device Owner support) on all three phones (Pixel currently runs stock Shizuku → migrate), PhoneBox in **agent-free HA/webhook mode** (panel device configurable, default Samsung), Home Assistant (IoT + phone sensors), WireGuard with client-to-client traffic enabled (flat L3 "mesh" — no extra mesh software).

**Decisions (leo, 2026-12-01 — supersede earlier wording):**
- **Frontend: React SPA** served by the Fastify backend (server-rendered EJS was an option, now dropped). API-first so a future **React Native app** reuses the same endpoints.
- **Auth: per-device mTLS client certificates.** No id/token EVER in requests — a leaked bearer on an unsafe network must not compromise the fleet. Caddy verifies client certs; mastermind maps cert CN to device. One cert revocable, fleet unaffected. Secrets visible only at enrollment (WG QR + cert download over the onboarding TLS session). Legacy bearer MIND_TOKEN retained ONLY for server-to-server webhooks (PhoneBox has no cert store).
- **State: SQLite (better-sqlite3)** — devices, peers, ACLs, command log. devices.json retired as inventory (kept only as a bootstrap import source).
- **Clients: NATIVE EVERYWHERE (leo, 2026-12-01).** Android = Kotlin + Jetpack Compose; desktop (Linux/Windows) = Tauri v2 (~10 MB native shell, not Electron); shared **Rust core crate** = protocol client + offline cache + pairing, used by every platform. **HEADLESS client (leo, 2026-12-01): the Rust core as a daemon — installable on the rig or any VPS; it is the FIRST live client and the desktop GUI is just headless + Tauri later.** Each client keeps a local SQLite cache (calendar/schedule, device status, file indexes) rendered offline; refreshed on reconnect. Files ride Syncthing. React SPA demoted to optional web fallback, not the primary surface. Motivation: real remote-desktop protocols without browser sandbox limits + true offline capability.

**Panel-vs-phone differentiation:** the control plane treats devices by `role` — `satellite` (docked, agent-free PhoneBox via HA/webhooks, biometric-gated) vs `phone` (fully controllable: bridge, scrcpy, Tasker). The panel device is CONFIGURABLE in devices.json (default Samsung); if the Huawei is docked instead, its **IR blaster** becomes a first-class `tv_power` capability on the docked panel.

---

## Phase 0 — Device Roles & VPN Enrollment (config, ~1 evening)

### Task 0.1: Assign fixed WireGuard identities per device
**Objective:** Every phone gets a stable 10.8.0.x identity so the control plane can address them deterministically.

**Files:**
- Create: `~/homelab/mastermind/devices.json`

**Step 1: Write devices.json** (current known state: Pixel = 10.8.0.2)

```json
{
  "pixel":   { "wg_ip": "10.8.0.2", "role": "phone", "shizuku": true },
  "huawei":  { "wg_ip": "10.8.0.3", "role": "phone", "shizuku": "pending" },
  "samsung": { "wg_ip": "10.8.0.4", "role": "satellite", "shizuku": "pending" }
}
```

**Step 2: Create the peers in wg-easy UI** (`wg.kranium.me`, leo does the taps — hermes holds no wg admin creds by design)
Verify from the rig: `docker exec wg-easy wg show | grep -c peer` → expected: ≥3 peers

**Step 3: Commit**

```bash
cd ~/homelab/mastermind && git init && git add devices.json && git commit -m "feat: device inventory with VPN identity per phone"
```

### Task 0.2: Enroll Samsung + Huawei WireGuard peers
**Objective:** All three phones reachable through the tunnel.

**Step 1:** leo downloads configs from `wg.kranium.me` (one per device, named `samsung`, `huawei`).
**Step 2:** leo imports each into the WireGuard app on that device and toggles on.
**Step 3:** hermes verifies from the rig:
Run: `ping -c 3 10.8.0.3 && ping -c 3 10.8.0.4`
Expected: 3/3 packets from each. FAIL → check peer endpoint/handshake in the wg-easy UI.
**Step 4:** Commit the device-inventory update (`shizuku` status flags).

### Task 0.3: Shevery enrollment on all three phones
**Objective:** Replace stock Shizuku with Shevery (HmnDev-Tech/shevery, Apache-2.0 Shizuku fork) so the Shizuku-dies-on-reboot problem is SOLVED, and so every phone carries a biometric-gated privilege layer.

**Why Shevery over stock Shizuku (verified from repo):**
- **ErrorProtect Watchdog & Starter Recovery** — auto-restarts the ADB/shell server after reboot; stock Shizuku needs manual re-arming per reboot (the exact pain leo flagged)
- **Biometric/PIN master switch** with configurable timeouts + granular action protection — the security gate for the room-panel threat model (guests in the room)
- **Device Owner mode (Dhizuku-compatible)** — DPM-assisted ADB makes the ADB server self-sustaining (no PC pairing dance after each reboot)
- **Tasker plugin + intents reference docs** — native fit with the Tasker trigger architecture (Phase 2)
- CI builds on every push (debug + release artifacts) — active, 1100+ commits, Android 16/17 targets

**Step 1:** leo installs Shevery release APK on all three (F-Droid later if listed); enroll each phone's ADB server via wireless debugging pairing (leo already OK'd wireless-debugging pairing as a flow).
**Step 2:** Pixel: uninstall/migrate stock Shizuku → point existing Shizuku-permission grants at Shevery's server process.
**Step 3:** Samsung + Huawei: enroll Shevery; on the Samsung ALSO set Device Owner via ADB (`dpm set-device-owner`) since it is a dedicated satellite — this makes its ADB server fully self-sustaining.
**Step 4:** Enable the biometric master switch on the Samsung panel profile (guests in the room = the threat); leave permissive on personal daily phones (leo's own hands).
**Step 5:** Reboot-test each phone: verify Shevery server auto-recovered (ErrorProtect log) and mastermind commands still execute without manual re-pairing.
Run: `curl -s -X POST http://127.0.0.1:7020/cmd/<device>/screenshot` after each reboot → expected: success.
**Step 6:** Update devices.json `shizuku` fields to `shevery:true`; commit.

### Task 0.4: Enable WireGuard client-to-client traffic (the "mesh" — done right)
**Objective:** Phones can reach EACH OTHER (not just the rig) without running mesh software. leo asked whether a mesh VPN (Tailscale-style) would help — verdict: NO, it solves a routing problem we do not have. All peers already terminate on the rig; we just need the rig to forward peer→peer packets. The relay single-phone issue is bridge session state, NOT routing — mesh changes nothing there.

**Step 1:** In wg-easy UI (leo taps): enable "client to client traffic allowed" (v14 setting; equivalent to accept-forwarding between wg peers).
**Step 2:** Verify peer→peer: from the Pixel (10.8.0.2) `ping 10.8.0.4` (Samsung) — expected replies.
**Step 3:** SECURITY NOTE: client-to-client means a compromised phone can probe other phones. Mitigation = per-peer ACLs are NOT in wg-easy v14 core; acceptable for personal fleet (all devices are leo's, all behind his X25519 per-peer keys). Revisit only if a device leaves his control.
**Step 4:** Commit inventory note.

---

## Phase 1 — Mastermind Server (the control plane, ~1 weekend)

### Task 1.1: Scaffold the Fastify mastermind service
**Objective:** Minimal pm2-managed server with device inventory + health endpoint.

**Files:**
- Create: `~/homelab/mastermind/server.mjs`
- Create: `~/homelab/mastermind/package.json`

**Step 1: package.json**

```json
{ "name": "mastermind", "type": "module",
  "dependencies": { "fastify": "^4", "ws": "^8" } }
```

**Step 2: server.mjs** (mastermind API — reads devices.json, exposes /devices, /health)

```js
import Fastify from 'fastify';
import { readFileSync } from 'node:fs';
const app = Fastify({ logger: true });
const devices = JSON.parse(readFileSync('./devices.json', 'utf8'));

app.get('/devices', async () =>
  Object.entries(devices).map(([id, d]) => ({ id, ...d })));

app.get('/health', async () => ({ ok: true }));

const start = async () => { await app.listen({ port: 7020, host: '127.0.0.1' }); };
start();
```

**Step 3: Run + verify**
Run: `cd ~/homelab/mastermind && npm i && pm2 start server.mjs --name mastermind && sleep 2 && curl -s http://127.0.0.1:7020/health`
Expected: `{"ok":true}`

**Step 4: Commit**

```bash
git add server.mjs package.json && git commit -m "feat: mastermind scaffold"
```

### Task 1.2: Command bus (Mastermind WS protocol — our own client app)
**Objective:** mastermind speaks its OWN WebSocket protocol to the Mastermind Android client (Task 1.4b) — server keeps Map<deviceId, socket>, one WS endpoint, N devices. The legacy Hermes bridge (:8766) stays Hermes-agent-only, untouched.

**Files:**
- Modify: `~/homelab/mastermind/server.mjs`
- Test: `~/homelab/mastermind/test/relay.test.mjs`

**Step 1: Write failing integration probe**

```js
// test/relay.test.mjs  (node --test test/)
import { test } from 'node:test';
import assert from 'node:assert';
test('relay reachable', async () => {
  const r = await fetch('http://127.0.0.1:8766/ping', { headers: { Authorization: `Bearer ${process.env.ANDROID_BRIDGE_TOKEN}` } });
  assert.equal(r.status, 200);
});
```

Run: `cd ~/homelab/mastermind && ANDROID_BRIDGE_TOKEN=$(grep ANDROID_BRIDGE_TOKEN ~/homelab/infra/.env | cut -d= -f2) node --test test/relay.test.mjs`
Expected: FAIL if the token path differs — fix the path, then PASS.

**Step 2: Add relay proxy route in server.mjs**

```js
const BRIDGE = 'http://127.0.0.1:8766';
const BRIDGE_TOKEN = process.env.ANDROID_BRIDGE_TOKEN;
app.post('/cmd/:device/:action', async (req, reply) => {
  const body = req.body ?? {};
  const r = await fetch(`${BRIDGE}/${req.params.action}`, {
    method: 'POST',
    headers: { 'content-type': 'application/json',
               Authorization: `Bearer ${BRIDGE_TOKEN}` },
    body: JSON.stringify({ device: req.params.device, ...body })
  });
  reply.code(r.status).send(await r.json().catch(() => ({})));
});
```

NOTE: the relay currently serves ONE paired phone at a time. Device multiplexing is a Phase 3 task (relay protocol extension, or pragmatic fix: one relay instance per phone on separate ports). Until then, `/cmd/:device` returns 409 when device is not the active-bridge device. Write that guard.

**Step 3: Verify**
Run: `curl -s -X POST http://127.0.0.1:7020/cmd/pixel/screenshot -H 'content-type: application/json' -d '{}'`
Expected: JSON from bridge (screenshot path) or 409 with reason. Commit.

### Task 1.3: Status heartbeat from each phone
**Objective:** mastermind knows which phones are online right now.

**Files:**
- Modify: `~/homelab/mastermind/server.mjs`

**Step 1:** Add a ping-prober that pings each `wg_ip` every 30 s and caches liveness in memory; expose it at `GET /devices` (adds `online: true/false`).
**Step 2:** Verify: with only the Pixel's VPN on, `curl -s http://127.0.0.1:7020/devices | python3 -m json.tool` → pixel `online: true`, others false.
**Step 3:** Commit.

### Task 1.4: Expose mastermind through Caddy + Pi-hole pin
**Objective:** Reachable as `mind.kranium.me`, still VPN/LAN-only by split-DNS.

**Step 1:** Add the Caddy block (same own-auth convention as Immich/Odysseus — bearer token is the gate):

```
mind.kranium.me {
  reverse_proxy 127.0.0.1:7020
}
```

Add `MIND_TOKEN` to `~/homelab/mastermind/.env` (chmod 600) and a bearer check in server.mjs.
**Step 2:** Validate + restart Caddy (the rig's custom caddy image with the cloudflare module — the one that needed the CF token env last time).
Run: caddy validate, restart caddy, then `curl -sI https://mind.kranium.me/health -H "Authorization: Bearer $MIND_TOKEN"` → 200. Without token → 401.
**Step 3:** Add `mind` to the Pi-hole pins via the pihole-pin-all.py flow (stop FTL → edit toml → start).
**Step 4:** Commit.

### Task 1.4b: Mastermind Android client app (replaces the Hermes Bridge dependency) ⭐
**Objective:** leo's decision (2026-12-01): the Hermes Bridge app is Hermes-agent tooling, NOT installed on the Pixel and not part of Mastermind. Mastermind gets its OWN Android client — which natively solves the relay single-seat problem (device ID travels in the WS handshake; server keeps a Map of deviceId→socket instead of one global session).

**Stack decision:** Native **Kotlin + Jetpack Compose** (aligned with the ClipDeck research: F-Droid policy, foreground-service battery rules, native clipboard/ADB APIs — no RN/Electron wrappers). WebSocket to `mind.kranium.me` over WireGuard with mTLS client cert from onboarding.

**Step 1: MVP scope (commands inbound):** ping/heartbeat, screenshot (MediaProjection), send Android intent (Tasker bridge = free hotspot automation), toast/notify (ack feedback), run as foreground service with persistent notification (survives doze), auto-reconnect with backoff.
**Step 2: MVP scope (events outbound):** heartbeat (battery, charging, screen state), command acks/results.
**Step 3: Deferred (later tasks):** accessibility-service screen reads, clipboard sync (Android 10+ foreground-only constraint per ClipDeck plan), scrcpy-equivalent mirroring, file inbox.
**Step 4:** Shevery integration: privileged ADB actions go through Shevery's shell API (Shevery is already active on the Pixel — first dogfood target).
**Step 5:** Verify on the Pixel: connect over VPN → dashboard shows it online → fire a test intent → ack received.

### Task 1.4c: Shared Rust core crate + desktop client (Tauri) ⭐
**Objective:** One protocol implementation for ALL clients. The Kotlin app embeds the core via JNI (or mirrors it — decide at build time); desktop clients are Tauri v2 shells over the same Rust core.

**Step 1:** `~/homelab/mastermind/core/` — Rust crate: WS protocol client, mTLS identity handling, offline cache (SQLite via rusqlite), sync queue with retry.
**Step 2:** Tauri v2 desktop app (Linux first — it runs on the rig and your workstation): device list, command buttons, offline-cached schedule/files viewer.
**Step 3:** Offline acceptance test: airplane-mode the desktop → schedule still renders from cache; reconnect → cache refreshes.
**Step 4:** Verify + commit.

### Task 1.4d: Headless client (Rust core daemon) ⭐ — FIRST live client
**Objective:** leo's decision (2026-12-01): a headless client, installable anywhere (rig, VPS). It is the Rust core as a systemd daemon — same protocol, same offline cache, zero GUI. Desktop clients (1.4c) are later just this daemon + Tauri interface.

**Step 1:** `core/` builds TWO artifacts: `mastermind-client` (headless daemon binary) + the library the Tauri shell embeds. Daemon config: enrollment cert + hub URL + device name, in `/etc/mastermind/client.toml` (chmod 600).
**Step 2:** First deployment target = THE RIG ITSELF (headless — the dogfood party): install as `mastermind-client.service`, enroll it, it appears on the dashboard as device `rig`.
**Step 3:** Command surface (headless-appropriate): shell exec (PIN-gated), pm2 service restart, wg/pihole quick actions, file-drop notice. Screenshot/media actions = not-applicable, omitted by capability.
**Step 4:** THE TEST (before any GUI exists): Pixel phone client → hub → rig headless client executes → ack returns to the phone. Full loop proven with zero GUI code.
**Step 5:** Verify + commit.

### Task 1.5: Device onboarding = WireGuard onboarding (wg.kranium.me absorbed) ⭐ TOP PRIORITY
**Objective:** leo's decision — retire the wg-easy UI as a separate surface. Mastermind's device onboarding flow CREATES the WireGuard peer. One onboarding = device enrolled in VPN + control plane + inventory at once.

**Step 1:** mastermind adds `POST /onboard/device {name, role}` → calls wg-easy's API (wg-easy v14 REST, session cookie or API key from `~/homelab/wg-easy/.env`) to create the peer, returns the client config + QR (render server-side, qrcode npm pkg) — leo never opens wg.kranium.me again.
**Step 2:** The onboarding payload also generates the device's scoped `MIND_TOKEN` and writes it into devices.json with role + wg_ip (next free 10.8.0.x).
**Step 3:** Verify: POST → scan QR on a phone → tunnel up (wg show) → device appears in GET /devices with online status. One flow, end to end.
**Step 4:** Deprecate: remove the `wg.kranium.me` Caddy block + DNS record after onboarding flow proves out (keep `vpn.kranium.me` — that is the tunnel endpoint, NOT the admin UI; it stays).
**Step 5:** Commit.

**NOTE:** This task makes Phase 0 Task 0.1/0.2 partially manual-run-once (the first three phones can still be enrolled by hand OR through this flow — prefer through this flow so it is dogfooded immediately).

### Task 1.6: Guest access tier (VPN-only peers + invite flow) — **SCRAPPED (leo, 2026-12-12)**

> Mastermind is personal-only: leo's devices, leo's access, period. wg-guest 10.8.1.0/24 and the invite flow are dropped. Friend access to homelab services, if ever, is a separate project — not Mastermind scope.
**Objective:** leo's decisions (2026-12-01): guests get VPN access to SERVICES (Immich/Vaultwarden/Pi-hole-DNS) without device-control membership; guests live on a SEPARATE WireGuard interface (10.8.1.0/24) with zero visibility into personal devices.

**Step 1:** Second WG interface wg-guest (10.8.1.0/24, separate port e.g. 51821-udp→51822) — guests reach the rig only; NO route to 10.8.0.0/24 or 192.168.0.0/24. Device peers stay on wg0 with client-to-client as-is.
**Step 2:** devices/acl schema: guests get role=guest, no cert_cn, never pass the mTLS hook (403 on everything mastermind).
**Step 3:** Onboarding screen gets mode selector: "Enroll device" (WG peer + cert + client app) vs "Invite guest" (guest WG peer + service accounts — Immich user API + Vaultwarden invite — + one QR/links payload).
**Step 4:** Revocation = one action: delete guest peer + disable service accounts.
**Step 5:** Verify: guest peer CAN reach photos.kranium.me / vault.kranium.me, CANNOT reach 10.8.0.x devices or mind.kranium.me; revoke kills both access paths.
**Step 6:** Commit.

---

## Phase 2 — Remote Control Features (~1 weekend)

### Task 2.0: Computer-control surface (phones → computers) ⭐
**Objective:** leo's clarification (2026-12-01): phones must control COMPUTERS too. The interface already exists — the Mastermind dashboard is a React SPA that installs as a PWA on any phone; computer actions ride the same hub API in reverse.

**Step 1 (revised per native-everywhere decision):** phone-side control surface = the native Android client's control tab (Task 1.4b/1.4c core), NOT a PWA. Optional web fallback dashboard may still exist for emergencies, but it is not the primary interface.
**Step 2:** Computer device entries in inventory (`kind: computer`): rig (commands are local — shutdown/reboot/services via systemd, PIN-gated), desktop workstation (SSH-over-VPN exec or a tiny agent later), skol-laptop (via its tunnel).
**Step 3:** Routes: `POST /cmd/<computer>/shutdown|reboot|restart-service|rustdesk-open` — rig actions local, remote computers via SSH from the rig. RustDesk deep-link opens a screen-control session on the phone (Task 2.4).
**Step 4:** Verify: from the Pixel PWA, restart a pm2 service on the rig and open a RustDesk session to the rig. Commit.

### Task 2.1: Screen control — scrcpy over VPN
**Objective:** Mirror + control any phone's screen from the rig.

**Files:**
- Create: `~/homelab/mastermind/scripts/scrcpy-connect.sh`

**Step 1: Script** (wireless debugging over wg; per-phone Shizuku/ADB grants handled at enrollment)

```bash
#!/usr/bin/env bash
# usage: scrcpy-connect.sh <10.8.0.x> [pair-port pair-code]
IP=$1
if [ -n "$2" ]; then adb pair "$IP:$2"; fi
adb connect "$IP:5555"
exec scrcpy -s "$IP:5555" --window-title "kranium-$IP"
```

Run: `sudo apt install -y scrcpy adb` first.
**Step 2:** Verify against the Pixel (leo enables Wireless debugging, gives pair port+code on demand):
Run: `bash scripts/scrcpy-connect.sh 10.8.0.2 <port> <code>`
Expected: scrcpy window shows the Pixel. Commit.

### Task 2.2: Tasker/automation trigger endpoint
**Objective:** mastermind can fire Tasker events / Android intents on a phone.

**Files:**
- Modify: `~/homelab/mastermind/server.mjs`

**Step 1:** Add `/cmd/:device/tasker` → bridge `send_intent` with `{ action: 'net.dinglisch.android.tasker.EVENTS.<EVENT>' }` — leo registers the matching Tasker event profile per phone.
**Step 2:** Verify: create a Tasker profile on the Pixel that shows a notification when the event fires; POST to `/cmd/pixel/tasker`; expected: notification appears. Commit.
**NOTE:** Huawei without Google services still runs Tasker fine; verify intent delivery per device during the Task 0.2 follow-up.

### Task 2.3: Mobile hotspot toggle + device actions
**Objective:** One-button hotspot/ap-mode toggles per phone.

**Step 1:** Tasker profiles on each phone: "Hotspot On/Off" listening for the mastermind intent.
**Step 2:** Panel buttons call `POST /cmd/<device>/tasker {action: HOTSPOT_ON}`.
**Step 3:** Verify the hotspot actually enables on the Pixel; note any Samsung/Huawei OEM restrictions (Samsung OneUI restricts hotspot automation without an ADB grant — document, do not hack around). Commit.

### Task 2.4: Remote desktop to rig servers/laptops
**Objective:** From any phone, jump into RustDesk for the rig or a laptop.

**Step 1:** No code — install the RustDesk Android client on all three, pre-configure rig ID + password (RustDesk is already self-hosted per vault).
**Step 2:** Add a mastermind `/launch/:device/:app` deep-link route (bridge `open_url` with `rustdesk://connection/new/<id>`).
**Step 3:** Verify from the Pixel over VPN. Commit.

---

## Phase 3 — Samsung Satellite Station (~1 weekend + hardware order)

### Task 3.1: Samsung always-on station setup
**Objective:** Samsung becomes a docked, always-on desk node.

**Step 1:** Settings: keep plugged in, disable battery optimization for bridge + PhoneBox + Termux, enable "Stay awake while charging" (developer options), screen timeout 30 min or always-on with dark theme.
**Step 2:** Enroll in wg (Task 0.2) and Syncthing folders per the ClipDeck plan.
**Step 3:** Verify the phone survives 24 h without dying → `ping 10.8.0.4` over 24 h or an HA uptime sensor. Commit.

### Task 3.2: PhoneBox desk panel — agent-free mode (decision: no Linux agent)
**Objective:** PhoneBox running WITHOUT its desktop agent. leo weighed using PhoneBox's Linux agent vs building his own PhoneBox — verdict: NEITHER. PhoneBox's HA-widget + webhook mode works agent-free, and the control plane already treats panel-devices (`role: satellite`) differently from regular phones. Zero wheel reinvention; if PhoneBox later proves limiting, the agent-free integration surface means our own panel app is a clean swap, not a rewrite.

**Step 1:** Install PhoneBox on the docked panel device (default: Samsung — configurable; if the Huawei is docked instead, it gains the TV controls below).
**Step 2:** Configure PhoneBox to HA widgets → `home.kranium.me` and webhooks → `mind.kranium.me` (agent-free paths only; skip the PC-monitoring widgets that require the desktop agent).
**Step 3:** Verify: HA toggles + webhook actions render and fire from the panel. Commit.

### Task 3.3: Panel security gate (the guest problem)
**Objective:** A guest in leo's room must not be able to power off the homelab via the docked panel.

**Step 1:** mastermind server: classify commands by destructive-ness — `DESTRUCTIVE_ACTIONS = ['shutdown', 'reboot', 'wg_down', 'wipe', 'hostoff']` etc.; these require a fresh PIN/nonce issued via the biometric/PIN gate.
**Step 2:** Samsung: Shevery biometric master switch ON (Task 0.3); panel PIN prompt = Shevery's gate + mastermind's own short-lived action token (60 s TTL) so a stolen token ≠ standing power.
**Step 3:** Non-destructive actions (status readouts, lights, music, TV on) stay un-gated — the panel stays USEFUL for guests/ambient use.
**Step 4:** Verify: destructive POST without token → 403; with expired token → 403; with fresh token → 200. Commit.

### Task 3.4: TV control via IR blaster (Huawei capability)
**Objective:** Remote TV on/off — leo's reason to consider the Huawei as the panel.

**Step 1:** mastermind adds a `tv_power` action routed to whichever device is docked as panel and has an IR blaster (Huawei: `com.mediatek.ir` / OEM IR service via bridge intent; Samsung has NO IR blaster — document this as THE reason the panel-device choice matters).
**Step 2:** Tasker profile on Huawei: "IR TV Power" intent handler; expose in mastermind as `/cmd/<panel>/tv_power`.
**Step 3:** Verify: TV toggles from the panel (and via PhoneBox webhook). Commit. NOTE: keep the Huawei registered as `role: phone` with capability `ir` — panel device is whoever is DOCKED, not a hardware property.

### Task 3.5: AI voice satellite (Hermes voice, room-mode)
**Objective:** Samsung runs the existing Hermes voice PWA full-screen as a room assistant.

**Step 1:** Install the Alfred/voice PWA (hermes-dashboard :9119 voice surface — STT gpt-4o-mini-transcribe, TTS edge sv-SE-Mattias) as a PWA on the Samsung, full-screen kiosk mode.
**Step 2:** Verify wake → STT → response loop over LAN (the satellite is always home; VPN is only for remote reach).
**Step 3:** Commit config notes to the vault (no secrets).

---

## Phase 4 — IoT via Home Assistant (~parallel track)

### Task 4.1: HA integration surface
**Objective:** New IoT devices land in HA; mastermind and PhoneBox both surface them.

**Step 1:** Confirm HA is reachable at `home.kranium.me` (already in the Pi-hole pins).
**Step 2:** For each new IoT device: adopt into HA (Zigbee/WiFi per hardware — defer the hardware choice to purchase time; NOTE leo owns no cameras and Frigate is permanently retired — do not propose cameras).
**Step 3:** Add a mastermind `/ha/:entity/:service` proxy route → HA REST API (token in `~/homelab/mastermind/.env`).
**Step 4:** Verify a toggle round-trip from a phone. Commit.

---

## Phase 5 — Hardening & Docs

### Task 5.0: Pi-hole becomes local-only under the mastermind network ⭐ TOP PRIORITY
**Objective:** leo's decision — Pi-hole gets absorbed into the mastermind trust boundary. Devices that are onboarded (VPN peer + MIND_TOKEN) get Pi-hole DNS + its split-DNS pins; untrusted LAN/guest devices do NOT get the pins.

**Step 1:** Verify current state: Pi-hole listens on :53 LAN-wide today (that is how the hairpin pins reach the router-DNS devices). The pins (32 kranium subdomains → 192.168.0.81) are what make the LAN work WITHOUT hairpin NAT — so FULL local-only (bind :53 to wg0 only) would break LAN devices that use the router as resolver. HONEST NOTE: full absorption requires either (a) router DHCP DNS → 192.168.0.81 so every LAN device is on Pi-hole anyway, or (b) accept pins stay LAN-readable (they only resolve kranium.me — harmless to guests) while Pi-hole's ADMIN surface (per leo) goes VPN/LAN-local.
**Step 2:** Implement (b) now, (a) later: Pi-hole admin UI (`pihole.kranium.me`, :8080) — remove from public Caddy exposure, gate behind MIND_TOKEN proxy route (`mind.kranium.me/pihole/*` → 127.0.0.1:8080 with token check) OR keep pihole.kranium.me but wire it to Authentik-gate like wg UI. DNS :53 stays serving (it is not a web surface; blocking ads for the LAN is a feature, not a leak).
**Step 3:** mastermind exposes Pi-hole as a first-class integration: `GET /pihole/stats` (query volume, block %, top blocked), `POST /pihole/toggle {state}` (5-min disable for debugging), and the per-device DNS assignment (VPN peers already get 192.168.0.81 via WG_DEFAULT_DNS — verified live).
**Step 4:** Future task when router DNS is switched (blocked on leo's router access): DHCP DNS → Pi-hole for the whole LAN, then remove the router-resolver caveat entirely.
**Step 5:** Verify: pihole stats round-trip through mastermind API; toggle works; admin surface requires the gate; regular DNS + ad-blocking unaffected.
**Step 6:** Commit.


### Task 5.1: Secrets & access audit
**Step 1:** All tokens in `.env` chmod 600; no secrets in chat; vault note `1-wiki/operations/mastermind.md` updated (hermes may edit 1-wiki per the standing rule, logged in 2-digest).
**Step 2:** Verify: `grep -c MIND_TOKEN ~/homelab/mastermind/.env` → 1, and `stat -c %a ~/homelab/mastermind/.env` → 600.

### Task 5.2: Update script tier
**Step 1:** Add `mastermind` to the auto tier in `~/homelab/ops/compose-update.sh` inventory (it is pm2, not compose — add a pm2-restart healthcheck line instead of a compose pull).
**Step 2:** Verify next Sunday 05:30 report includes mastermind.

---

## Key Risks (honest)
- **Relay bridge is single-device** — UNCHANGED by mesh VPN (the bottleneck is bridge session state, not routing; Task 0.4 kills the mesh detour). Pragmatic fix stands: one relay instance per phone on different ports (~30 lines), command bus fans out by device.
- **Shevery is a fork of stock Shizuku** — power without the ecosystem trust stock Shizuku has. It is Apache-2.0, 1100+ commits, CI-built, and solves leo's two named pains (reboot death, guest security). Risk accepted deliberately; rollback = stock Shizuku APK, same protocol.
- **Samsung/Huawei OEM restrictions** on hotspot automation and background clipboard reads (Android 10+ constraint documented in the ClipDeck plan) — Shevery's DPM-assisted ADB on the Samsung mitigates the worst; Huawei intent delivery must be verified per Task 2.2.
- **Client-to-client VPN traffic** widens lateral surface between phones — acceptable while all devices are leo's; revisit with per-peer ACLs if that changes.
- **Panel PIN gate** protects destructive actions, not the screen itself — the docked Samsung's SCREEN is still touchable by anyone in the room; Shevery's biometric gate covers privileged apps, but ambient info widgets are readable by design. If that ever matters, add a proximity/wake-gate later (YAGNI now).
- **Sefirah is inspiration, not adoption** — its Windows companion would put the control plane on a Windows box, against the architecture. We take its ADB/Shizuku clipboard approach into the existing bridge instead.

---

## Phase 6 — Umbrella integrations (Mastermind orchestrates, never absorbs) ⭐ TOP PRIORITY at device-onboarding time
**Objective:** leo's decision — Mastermind is the SUITE: device management + DNS ad blocking + data sync + VPN, one dashboard. Existing engines keep their own state; Mastermind reads their APIs and issues commands. These tasks are the top priority the moment device onboarding (Task 1.5) works — a new device's first screen should already show its whole life: VPN, DNS, sync, backups.

### Task 6.1: WireGuard status surface
**Step 1:** mastermind reads wg-easy's API: per-peer handshake age, transfer totals, online/offline → rendered per device on the dashboard (merges with the heartbeat from Task 1.3).
**Step 2:** Verify: a peer toggles VPN off → its card flips to offline within one poll interval. Commit.

### Task 6.2: Pi-hole dashboard surface
**Step 1:** Consume the Task 5.0 API routes: live query volume, block %, top-blocked list, quick-disable button (PIN-gated if destructive per Task 3.3 classification — it is NOT destructive, stays un-gated).
**Step 2:** Per-device DNS view: which peers use Pi-hole (all of them via WG_DEFAULT_DNS).
**Step 3:** Verify: numbers match Pi-hole's own UI. Commit.

### Task 6.3: Sync/backup health surface
**Step 1:** Syncthing REST (localhost:8384): folder connection states + last-sync times per device → device cards show "synced 2 min ago" / "stalled".
**Step 2:** Immich API: last backup timestamp per device (API key in `~/homelab/mastermind/.env`).
**Step 3:** Vaultwarden backup check: newest file age in `~/homelab/vaultwarden/backup/` (local read — it is the rig's own disk).
**Step 4:** Verify: introduce a stalled folder → card shows stalled; restore → green. Commit.

### Task 6.4: Unified device onboarding screen
**Step 1:** One page at `mind.kranium.me/onboard`: enter device name + role → generates in ONE response: WireGuard QR (Task 1.5), MIND_TOKEN, Syncthing folder invites (auto-accept watcher already live), and enrollment checklist (Shevery install, bridge pairing code, Immich app sign-in).
**Step 2:** Verify: enroll a fresh device end-to-end in under 5 minutes using only this screen. Commit.

---

## Out of scope
- Native clipboard/file sync → ClipDeck PLAN.md (separate track, Rust core)
- Immich/Vaultwarden/Syncthing TRANSPORTS stay as the engines; Mastermind only surfaces their status (Task 6.3) — never re-implements them
- Email/calendar → MXroute track
- Router DHCP DNS change → blocked on leo's router access (Task 5.0 step 4)

---

# Plan v0.12.0 — nav restructure, peer management, clipboard history, update cadence

 leo's direction (2026-12-14): bottom pill nav instead of one stacked page; peer management page; file share page; clipboard sync page; settings page; homepage keeps connection + actions; auto-connect on start; update check every 30 s; no Push button (latest entry + history w/ copy/pin/delete); commands → "actions" later (phonebox-esque, premade + user-created, phone actions too). Step 1: desktop enrollment must work; step 2: file share setup.

## Findings that motivated this plan
- pixel IS can_enroll (DB verified) — the "not admin" experience was an old-app-version artifact → app_version reporting + faster update checks fix the class.
- An enroll attempted from an old app version created an orphaned device row + WG peer (cleaned up manually). Root cause: old app had no Copy bundle + no version visibility.
- No peer-removal surface exists; hub can drive the wg-easy API (passwordless, loopback-locked).

## Changes
1. Hub — protocol v1.6 additive: hello carries `app_version`; /devices + Fleet UI show it. Version visibility becomes first-class.
2. Hub — WG peer management (can_enroll gated): GET /wg/peers (name, address, pubkey, last handshake, enabled), DELETE /wg/peers/:id, POST /wg/peers {name} via the wg-easy loopback API. Never expose keys in responses.
3. Hub — clip history API: GET /clips (50 newest, pinned first), POST /clips/:id/pin|unpin (pinned column; pinned rows immune to prune), DELETE /clips/:id.
4. Android — bottom pill nav: HOME (connection header + actions), PEERS (fleet list + WG peer management), FILES, CLIPBOARD (latest entry; history sheet with copy/pin/delete), SETTINGS (Trust, Onboarding, Connection setup, auto-sync toggles). Remove Push clipboard button.
5. Android — auto-connect on app start (service auto-start when config present) + update check every 30 s using ETag conditional requests (GitHub: 304s don't count against rate limits; backoff on 429/403).
6. Android — update banner strengthened: current vs available version visible in header.

## Deferred (next plan, Task 3.0 "Actions")
- commands → "actions": premade library + user-created; kinds: shell (rig), phone actions (notify, open_url, flashlight, volume, dnd, clipboard_write, hotspot via shizuku), phonebox-style device actions; per-action target + icon + PIN flag; stored in DB, synced via a catalog frame (like presets but richer). Designed AFTER v0.12.0 ships and gets dogfooded.

---

# Plan v0.13.0 — Task 3.0 "Actions" (commands → user-defined actions)

leo's vision: commands become **actions** — premade library + user-created, not limited to shell (phone actions too, phonebox-esque). Steal from Anchor: supervised vs detached run modes; only host-saved things are triggerable; "run" from any device.

## Data model (migration 010)
- `actions(id TEXT PK slug, label TEXT, kind TEXT CHECK(kind IN ('shell','phone')), target TEXT, spec TEXT JSON, destructive INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1, created_by TEXT, created_at TEXT)`
- shell spec: `{"command":"…","run_mode":"supervised"|"detached"}` (detached wraps `nohup … >/dev/null 2>&1 &`, returns immediately; supervised runs synchronously, 30s ack SLA, 4KB output cap)
- phone spec: `{"type":"flashlight","params":{…}}` — maps 1:1 to the existing Android native action types (ping, notify, open_url, flashlight, volume, dnd, clipboard_write, shizuku, tasker.*)
- Seed: presets.json entries become shell actions (target rig, status/pm2/docker/clip-read); two premade phone actions (Flashlight, Ping) targeting pixel.

## Hub API
- GET /actions (any device auth) → full catalog
- POST /actions {label, kind, target, spec, destructive?} (can_enroll) — validate kind, spec shape, target exists, slug auto from label
- PATCH /actions/:id, DELETE /actions/:id (can_enroll)
- Execution stays on the existing cmd_up/ack_up frames: `cmd_up {id, action:<slug>, pin?}` → hub resolves action → ACL check (cmd_acl source→target) → destructive PIN scrypt gate → shell: `cmd {type:'shell'}` to target; phone: `cmd {type:spec.type, ...spec.params}` to target → `ack_up {id, ok, result}` back to requester. Legacy preset names in cmd_up still resolve via presets.json fallback (compat).
- Protocol v1.7: after hello_ok push `presets` (derived from enabled shell actions, old shape — old clients keep working) THEN new `actions` frame (full catalog objects: id,label,kind,target,spec,destructive). Order: hello_ok → presets → actions → clip.

## Android (HOME page)
- "Actions" section: list grouped by target (shell actions + phone actions), Run buttons, results as today; admin (can_enroll) sees ＋ New action → editor dialog: label, kind (shell|phone), target picker (from /devices), shell: command + run_mode toggle; phone: capability picker + params JSON; destructive toggle; edit/delete.
- Destructive actions → PIN dialog (existing flow). All other pages unchanged.

## Out of scope (desktop v0.1.0 keeps working via presets compat frame)
- Desktop Actions UI, action scheduling, run history (next iteration).

# Plan v0.14.0 — Task 3.1 Notification mirror (phone → other devices)

- Android: `NotifListener : NotificationListenerService` (BIND_NOTIFICATION_LISTENER_SERVICE; user grants in Settings → Notification access; skip own app, skip ongoing, dedupe by key+ts, rate-limit 10/min) → WS `notify_evt {id, app, title, text, ts}` to hub. Toggle in SETTINGS.
- Hub: protocol v1.7 additive frame `notify_evt`; table `notifications` (id, from_device, app, title, text, ts; prune keep 200); fan-out to OTHER online devices as `notify_evt {from, app, title, text, ts}`; REST GET /notifications (last 100).
- Android: HOME header bell → sheet listing recent notifications; inbound notify_evt shows a system toast/notification via existing notify path.
- Desktop: daemon surfaces inbound notify_evt (Tauri notification or in-app feed — minimal: in-app feed line + desktop notification if Tauri API available).
- Unverified by nature: real NotificationListener grant flow on GOS — leo confirms.

## Anchor steals deferred
Screen streaming + remote input (big, own plan), image clipboard, media controls (MPRIS2/MediaSession), SMS from rig, phone-as-webcam, Ctrl+K palette, custom theme sync.

---

# Plan v0.15.0 — Task 3.2 Remote input (phone as touchpad + keyboard for a desktop)

Anchor steal, phase 1 of the "big one". Screen streaming follows as v0.16.0 and reuses the same input path.

## Protocol v1.9 (additive)
- `input {id, target, ...}` device→hub: phone sends pointer/key events for a target device. Hub validates via cmd_acl (source→target), forwards to target's socket as `input_evt {id, from, kind, ...}`; target replies `input_ack {id, ok}` back to sender.
- Event kinds: `move {dx, dy}` (relative, ints), `click {button: 1|2|3}`, `scroll {dy}`, `key {key, mods[]}` (xkb-style key names: Return, BackSpace, Tab, Escape, arrows, letters), `text {text}` (type a string).
- Capability: Rust client advertises `input` in hello caps when an injection backend is available; hub stores it (devices.capabilities already exists). Android PEERS shows "Control" only for devices advertising `input`.

## Rust client (workstation side; runs inside desktop app + rig daemon)
- New `client/src/input.rs`: backend detection at startup — (a) `/dev/uinput` writable → uinput evdev virtual mouse+keyboard (works X11 + Wayland, kernel level); (b) else `DISPLAY` set and `xdotool` present → XTEST via xdotool (X11/Xvfb test path); (c) none → no `input` cap.
- Handles `input_evt` frames, maps kinds to backend, replies `input_ack`. Pointer move = relative deltas; click = button down+up; scroll = wheel events; key = key down+up with modifiers; text = type string.
- Desktop UI: Connection card shows "Remote input: ready" (or "unavailable" + why).
- One-time workstation setup (docs/DESKTOP.md): udev rule granting user access to /dev/uinput (`SUBSYSTEM=="misc", KERNEL=="uinput", GROUP="input", MODE="0660"` + user in `input` group, modprobe uinput) — leo-side.

## Hub
- WS `input` handling + relay + ACL; no REST needed. Docs: PROTOCOL.md v1.9 section.

## Android
- PEERS page: device rows advertising `input` get a **Control** button → Control screen: big touchpad area (drag = relative move, tap = left click, two-finger tap = right click, two-finger vertical drag = scroll), mouse button row (L/R/middle), text input field + send (types via `text`), compact key row (Esc, Tab, Enter, Backspace, arrows, Ctrl/Alt/Shift toggles). Back returns to PEERS. Disable UI with "target offline" state.

## Tests (live)
- `test/input-test.mjs`: simulated phone + simulated desktop WS sockets through the hub: input relayed verbatim with `from`; input_ack returns to sender; ACL deny pixel→huawei rejected; unknown kind → error frame, socket survives.
- Rig-side injection check: run a client instance against Xvfb :60 with `MIND_INPUT_BACKEND=xtest` (xdotool), send move/click/text, verify with `xdotool getmouselocation` + a focused xterm/xdotool type echo — or if /dev/uinput writable on rig, verify uinput device creation.
- Regression: actions-test + notify-test still pass.

## Release
- Android v0.15.0 (versionCode 18); desktop app v0.2.0 rebuilt with .deb + AppImage attached; client crate 0.12.0; rig daemon restarted.

# Plan v0.16.0 — Task 3.3 Screen streaming (view + touch control)

- Desktop client captures: detect backend — X11 (`ffmpeg -f x11grab` or `import`/xwd), wlroots Wayland (`grim`), else report unavailable. v1 = MJPEG frames (quality ~70, ≤1280px wide, 5 fps idle / 10 fps while viewing), base64 in WS `screen_frame {jpeg, w, h, ts}`.
- Phone subscribes with `screen_sub {target}` / `screen_unsub`; hub relays latest frame only (drop-oldest) to subscribers; phone shows fullscreen ImageView + touch→relative input_evt (reuses v0.15.0 path).
- Requires desktop app v0.2.x running; capability `screen` advertised in hello.
- Tests: hub relay + drop-oldest; rig-side frame generation on Xvfb :60 verified by file size/JPEG magic; phone UI unverified (leo-side).

# Plan v0.17.0 — Task 3.4 Image clipboard + media controls

- Clipboard: `clip` frame accepts `image_b64` (PNG/JPEG, cap ~2 MB) alongside text; history stores thumbnails; Android clipboard card renders image previews; Android push of image clips.
- Media controls: Android `MediaSession` listener (or MediaStyle notification from NotifListener) → `media_state {app, title, artist, playing, art_b64?}` → hub → desktop MPRIS2 (playerctl); phone UI transport buttons → `media_cmd {action: play|pause|next|prev}`; desktop→phone control via existing notify path.

---

# Plan v0.18.0 — Task 3.5 Phone→phone control (PhoneBox-style: Graphene → Huawei)

leo's goal: control the Huawei (Android 10 / EMUI, API 29) from the Pixel (GrapheneOS) — view its screen, tap/swipe/type, Home/Back/Recents. No root, no PC. Reuses the v1.9 input relay and v1.10 screen relay — both already device-agnostic on the hub; the missing parts are Android-side capture + injection.

## Prerequisite (leo, 5 min)
- Huawei must be enrolled: Pixel app → Settings → Onboarding → Enroll new device → id `huawei` → Copy bundle → install v0.17.0 APK on Huawei (minSdk 26 → Android 10 OK) → paste bundle → connect. Huawei then shows in PEERS.

## New Android (target phone = Huawei)
- **Screen source** `ScreenSourceService`: MediaProjection capture (user grants the system "start recording" dialog once per session; persistent notification). ImageReader/VirtualDisplay → Bitmap → JPEG ≤720p, 2–4 fps, q≈60 → WS `screen_frame` on `screen_watch`. Cap `screen_src` advertised in hello when capture is available. EMUI: prompt leo to allow background/battery-unrestricted for the app.
- **Input sink**: extend the existing accessibility service (`ClipboardMonitor` → `MastermindAccessibility`) with `dispatchGesture` (tap, long-press, swipe paths) in absolute coords, `performGlobalAction` BACK/HOME/RECENTS, and text typing via `ACTION_SET_TEXT` on the focused node. Cap `input_sink` advertised when accessibility is enabled. No Shizuku needed for touch.

## Hub (protocol v1.12 additive note, no frame changes)
- `screen_sub {target}` accepts targets advertising `screen_src` (in addition to Rust client's `screen`); `input {target, kind}` accepts targets with `input_sink`. Pass-through relay unchanged.
- New absolute input kinds relayed verbatim: `tap {x, y}`, `longpress {x, y}`, `swipe {x1, y1, x2, y2, ms}`, `global {action: back|home|recents}`.

## Viewer (Pixel side)
- Existing fullscreen viewer works for any `screen_src` target; touch mapping switches to ABSOLUTE for phone sources (view point → frame w/h coords → tap/swipe events); nav row Back/Home/Recents → `global` events. Desktop Rust client ignores the new absolute kinds (relay is verbatim; unknown kinds rejected by hub only if invalid).

## Tests (live, hub-side with simulated phone source/sink)
- screen_sub to a `screen_src` target → watch on, frames relayed; input tap/swipe/global relayed + acked; ACL deny; caps gating (target without screen_src refused).
- Regressions: input/actions/notify/screen/media tests.

## Unverified (leo-side)
- Real MediaProjection dialog + EMUI background behaviour on the Huawei; accessibility gesture dispatch on EMUI; touch mapping feel on the Pixel.

---

# Plan v0.19.0 — Task 3.6 Control panel (PhoneBox-style widget dashboard)

leo: "a control panel with a similar look to phonebox's widget system" — cloud-first (hub), not LAN-only like PhoneBox. Phone side renders a grid of widget cards fed by the hub.

## Hub (migration 013)
- Table `widgets(id TEXT PK, type TEXT, title TEXT, config TEXT JSON, page INTEGER DEFAULT 0, position INTEGER, size TEXT DEFAULT 'md', enabled INTEGER DEFAULT 1, created_at TEXT)`.
- Widget type registry (hub constant): `connection` (status card), `actions` (quick-run actions), `fleet` (devices), `system` (rig uptime/mem/disk/load), `pm2` (pm2 jlist summary), `docker` (container count), `media` (now-playing), `clip` (latest clip), `notifications` (last 5). Each: {type, name, description, size, default_config}.
- Seed defaults page 0: connection, actions, fleet, system, pm2, media, clip, notifications.
- REST (device-auth): GET /widgets → {types:[...], widgets:[...]}; POST /widgets {type,title?,config?}; PATCH /widgets/:id {title?,config?,size?,enabled?}; DELETE /widgets/:id; POST /widgets/reorder {order:[ids]}. Writes can_enroll-gated.
- Data: GET /widgets/data → { ts, data: { <widget_id>: {...payload} } } computed hub-side on demand (5s cache):
  - connection: {online, device, app_version, hub}
  - actions: enabled actions [{id,label,kind,target,destructive}]
  - fleet: [{id, online, battery?, charging?, app_version, caps[]}]
  - system: {uptime_s, mem_used_pct, mem_total, disk_used_pct, disk_free, load1} (os + statvfs; hub runs on the rig)
  - pm2: {online, total, names[]} (execFile `pm2 jlist`)
  - docker: {running, total} or null (execFile `docker ps -q` / `docker ps -aq`; null if docker missing)
  - media: [{device, app, title, artist, playing}]
  - clip: {text, from, ts, has_image, pinned}
  - notifications: [{app,title,text,ts,from}]

## Android (v0.19.0, versionCode 22)
- PANEL tab replaces HOME as the first bottom-nav tab (tabs: PANEL · PEERS · FILES · CLIPS · SETTINGS): scrollable grid of widget cards (2 columns, `wide`/`sm` variants), each card: uppercase title, big value, sub-line, tap → navigate (fleet→PEERS, clip→CLIPS, notifications→sheet, media→transport, actions→run with PIN dialog if destructive).
- `connection` widget = status chip + device id + app version (replaces HOME header). `actions` widget = quick-run buttons (from /actions catalog).
- Poll GET /widgets/data every 15 s while PANEL visible + pull-to-refresh; 5s cache hub-side.
- Widget manager (admin only, from PANEL ⋮ → Edit panel): list of current widgets (reorder up/down, remove, toggle) + add from type catalog. Server-persisted.
- Existing pages unchanged.

## Out of scope v0.19.0
- Desktop panel (future), third-party widget sources (GitHub/HN/HA/Bambu — own tasks), sparkline charts.

## Tests (live)
- test/widgets-test.mjs: registry + seeds; CRUD + reorder (can_enroll vs 403); data shapes for every provider (system numbers sane, pm2 names, fleet entries, clip/media/notifications from existing tables); auth 403 without proxy; regressions (input/actions/notify/screen/media-clip/phone-control).

---

# Plan v0.20.0 — Task 3.7 PhoneBox-look restyle + processes/clock widgets

leo sent PhoneBox screenshots: wants Mastermind's UI to look like PhoneBox's widget system.

## Design tokens (Android theme, applied app-wide)
- Background #0B100E (near-black, faint green), card #161C19, hairline border #232B26, radius 20dp, muted text #8B938F, primary text #FFFFFF.
- Accent hot pink #FF4D8F for eyebrows + progress bars; per-metric accents: teal #3DD6C6 (CPU), green #6EE7A0 (GPU/NET ok), lavender #B79CFF (RAM), amber #FFB454 (NETWORK), pink #FF4D8F (SWAP), pale blue #A9C7FF (DISK).
- Eyebrow labels: uppercase, bold, italic, letter-spaced 0.1em, small (11sp), accent color.
- Values: large bold white; sub-lines 12sp muted. Thin pill progress bars 4dp, track #1F2723, rounded.
- Letter avatars: 32dp circle, saturated pastel color hashed from name, dark letter.
- Segmented pill toggle (CPU | RAM) style.
- Bottom nav: pill-shaped bar with active pill glow (page-dot feel).

## Hub (widget registry additions; migration-free: registry constant + seed-if-missing)
- New type `processes`: provider runs `ps -eo comm,pcpu,pmem,rss --sort=-pcpu` (execFile, top 16) → [{name, cpu, mem_mb, count}] (aggregate same comm: count + summed cpu/mem; also `total_cpu`).
- New type `clock`: no hub data (client renders local time/date); registry entry only.
- Seed both if absent (guarded insert by type, don't disturb existing order).

## Android (v0.20.0, versionCode 23)
- PANEL restyle: top hero = status line (green dot · device/hostname · battery %) + giant thin clock (HH:MM) + date; widgets grid below in PhoneBox style.
- Renderers restyled: connection (status line), fleet (letter-avatar rows), system → "MEMORY" card (uptime header + RAM/SWAP?/DISK rows with colored bars; skip swap if no data), pm2, docker, media (rounded art placeholder, big white play circle, seek bar, transport row), clip, notifications, actions (pill buttons), processes (2-col card list: avatar, name + ×count, CPU% big right, mem small, pink bar scaled to max; CPU|RAM segmented toggle sorts client-side).
- App-wide theme colors → the tokens above (nav bar, backgrounds, accents).

## Tests
- widgets-test additions: processes provider shape (name/cpu/mem_mb/count, total_cpu), clock type in registry, seeds.
- Regressions; release v0.20.0 (versionCode 23); Android only.

---

# Plan v0.21.0 — Task 3.8 Enrollment fix + PhoneBox "smart stuff" (approvals)

## A. Enrollment is broken — root cause found
Hub logs show EVERY enrollment since 12-23 expired unused (galaxy, huawei2, lya, desktop): the new device never reached the hub. Bug: `CertAuth.pkcs8EcKey` expects the PKCS#8 privateKey OCTET STRING to be the raw 32-byte EC scalar, but `openssl genpkey -algorithm EC` emits an inner **ECPrivateKey SEQUENCE** (RFC 5915: INTEGER 1, OCTET STRING d, [0] params, [1] pubkey) → `require(d.size == 32)` throws → `tls()` catches → null → legacy `x-client-cn` path → hub (cert-only) rejects → joining phone never connects. The pixel works only because it uses the CI p12 asset; the Rust enroll works because it parses PEM with openssl.

Fix:
- `pkcs8EcKey`: parse PKCS#8 properly — after AlgorithmIdentifier, read OCTET STRING, then parse the inner DER: if it is a SEQUENCE → read INTEGER version, OCTET STRING d (32 bytes) → ECPrivateKeySpec; else accept raw 32 bytes. Also accept SEC1 "BEGIN EC PRIVATE KEY".
- JVM unit test (`android/app/src/test/.../CertAuthKeyTest.kt`) with an openssl-genpkey fixture: parse → sign+verify with the matching public key (proves the key is right).
- UX: "Share bundle" button (ACTION_SEND) next to Copy bundle in the enroll dialog; "Paste from clipboard" button in the Join dialog; optional camera QR scan in Join (CameraX + zxing-core, CAMERA permission) — do it if it stays clean, otherwise leave paste+share.
- Verify end-to-end hub-side: issue a real enrollment (rig as enroller), decode bundle, connect over mTLS with the bundle cert (node), hello_ok, enrollment flips used → revoke. Plus Android JVM unit test green.

## B. PhoneBox-style "AI agent approvals" (from GUIDE.md: permission prompts on the phone)
- Hub (migration 014 `approvals`): id, source, project, tool, detail, risk ('low'|'high'), created, decision ('allow'|'deny'|'always'|NULL), decided_at.
- Token: hub reads/creates `data/approval-token` (32-byte hex, chmod 600) at boot; bearer token gate for agent-side calls.
- REST: POST /approvals {source, project, tool, detail, risk?} (bearer) → creates pending, WS `approval_req {id, source, project, tool, detail, risk, ts}` to all online devices, returns {id}; GET /approvals/:id?wait=1 (bearer, long-poll ≤90s) → {decision}; GET /approvals?pending=1 (device auth) → pending list; POST /approvals/:id/decide {decision} (device auth) alternative to WS.
- WS: `approval_resp {id, decision: allow|deny|always}` from a phone → hub resolves, broadcasts `approval_done {id, decision}`; pending approvals push on hello (after clip catch-up).
- Android: approval overlay on PANEL — project, tool, detail, risk banner + countdown (60s) for high risk; Allow requires a second tap when risk=high ("Confirm high-risk Allow with a second tap"), Deny, Always allow (allow+remember: sets decision 'always'); system notification for a new request; queue multiple.
- Hook script `scripts/claude-approval-hook.mjs`: reads Claude Code PreToolUse hook JSON from stdin, POSTs to hub with the token, long-polls, exits 0 (allow) or 2 (deny) — docs/APPROVALS.md with the Claude Code settings.json snippet + note that the hub URL/token come from ~/.config/mastermind or env.
- Widget catalog hints: WIDGET_TYPES entries gain `requires` (short text, e.g. "needs hub on the rig", "phone source must be sharing"), shown in the PanelEditor add list; add a filter field to the editor list.

## Release
- v0.21.0 (versionCode 24), Android + hub. Tests: approvals-test.mjs (create, token gate 401 without bearer, WS push, resp allow/deny/always, long-poll resolves, pending list, hello replay), widgets-test additions (requires), regressions; enrollment mTLS e2e re-run.

---

# Plan v0.22.0 — Task 3.9 Dashboards: pages, themes, per-widget colour, templates, sparklines

leo: "build dashboards like phonebox or home assistant, colors and actual good design". Builds on v0.19/3.6 widget system (widgets table, /widgets/data, PANEL).

## Hub (migration 015)
- `pages(id INTEGER PK, name TEXT, icon TEXT, position INTEGER)` — page 0 seeded 'Home'. widgets.page stays an INTEGER index (now meaningful, backed by pages rows).
- `settings(key TEXT PK, value TEXT)` — theme: `theme` = palette id ('phonebox' | 'amoled' | 'neumorphism' | 'depth').
- REST (device auth; writes can_enroll): GET /pages; POST /pages {name, icon?}; PATCH /pages/:id {name?, icon?}; DELETE /pages/:id (refuses deleting the last page; widgets on a deleted page move to page 0); GET /settings/theme → {theme}; PUT /settings/theme {theme} (validate id).
- GET /templates → [{id, name, description, pages:[names], widgets:[{type,title,page,size,config}]}] — 3 templates: 'system' (System monitor: processes wide, system/memory, pm2, docker, clock), 'media' (Media: media, clip, notifications, clock), 'control' (Fleet, actions, fleet, processes). POST /templates/:id/apply {mode:'replace'|'append'} → replace: clears pages/widgets then inserts; append: adds pages after existing. can_enroll-gated. Returns created pages/widgets.
- /widgets/data: keep a ring buffer (last 30 samples at ~5s) of {mem_used_pct, load1, total_cpu} → include `history: {mem:[..], load:[..]}` in system, `history:{cpu:[..]}` in processes. Widgets accept `config.color` (hex accent, validated ^#[0-9a-fA-F]{6}$) and `config.icon` (short glyph/emoji).

## Android (v0.22.0, versionCode 25)
- Theme system: 4 palettes applied app-wide (Pb becomes a provided ThemePalette): phonebox (current #0B100E/#161C19/#FF4D8F), amoled (#000000 bg, #0A0A0A cards, #FF4D8F accent), neumorphism (light #E6E9EF bg/cards, dark text #2A2F36, soft dual shadows, blue #3B82F6 accent), depth (deep navy gradient bg #0A1224→#0F1B33, glassy cards, cyan #22D3EE accent). Palette = {bg, card, border, text, muted, accent, cpu, ram, net, disk}. Selected via PUT /settings/theme (Settings → Appearance).
- Paged panel: HorizontalPager over pages (pages from GET /pages), page dots row above the nav (active = pill + glow, PhoneBox style), swipe + tap dots; page name as eyebrow; editor edits current page (widgets filtered by page), page add/rename/delete in editor.
- Per-widget colour: config.color tints the widget's eyebrow + bars (falls back to type metric colour); editor has a colour picker (row of preset swatches + none).
- Sparklines: Compose Canvas line chart (smooth, gradient fill, no axes) in system (mem history) and processes (total cpu history) cards.
- Templates: editor → "Templates" → list from GET /templates → Apply (replace/append confirm dialog).
- Design polish: 4pt spacing rhythm, tabular numbers for metrics, consistent 11sp eyebrows / 24-34sp values, hairline borders, card radius 20dp, press ripple, no clipped text (maxLines + ellipsis), empty states per widget.

## Tests
- test/dashboards-test.mjs (self-cleaning): pages CRUD + last-page guard + delete reassigns widgets; theme GET/PUT + validation; templates list + apply replace/append; /widgets/data history arrays present (numbers); config.color validation on PATCH; regressions (widgets, actions, notify, media-clip, input, phone-control, screen, approvals).
- Release v0.22.0 (versionCode 25), Android only.
