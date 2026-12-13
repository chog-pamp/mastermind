# Mastermind WS Protocol v1 (FROZEN for client implementations)

Transport: WebSocket at ws(s)://<hub>/ws — device identity is the mTLS client
cert CN (Task 1.7): Caddy verifies the cert against the Mastermind CA and
forwards the peer subject as X-Client-CN; the hub maps CN → device row.
TRANSITION: direct plain-WS connections may still use the legacy x-client-cn
header until the hub cutover (logged as spoofable). MIND_TOKEN bearer remains
webhook-only.

## Handshake (client → server, within 5s of connect)
{"type":"hello","v":1,"device":"<id>","caps":["ping", ...]}
→ server: {"type":"hello_ok","heartbeat_interval":30}
→ errors: unknown device / version > 1 → close 4401. Duplicate device → oldest socket closed (newest wins), logged.
Server registers socket in Map<deviceId,socket>.

## Heartbeat (client → server, every 30s)
{"type":"hb","battery":0-100,"charging":bool,"screen":bool}
Server: devices.online=1, last_seen=now. Offline sweeper (15s interval): no hb for 90s → online=0.

## Command (server → client)
{"type":"cmd","id":"<uuid>","action":"<name>","payload":{...}}
Client MUST reply within 30s:
{"type":"ack","id":"<uuid>","ok":true|false,"result":{...}}
No ack → command marked timeout. Dispatch via POST /cmd/:device/:action (bearer auth = webhook-only for now) → 409 if device offline.

## Test action (v1)
"ping" → ack {"pong": <epoch-ms>}

## Versioning
hello.v must be <= 1 (current). New frame types in future versions bump v; server rejects unknown/unsupported v.

## v1.1 (additive — phone → computer preset commands, Task 2.1)

New frames, fully backward compatible (old clients ignore them):

- hub → device, pushed right after `hello_ok`:
  `presets { type, presets: [{ name, label }] }` — the preset catalog, NAMES
  AND LABELS ONLY (raw shell lives on the hub in `presets.json`, never sent).
- device → hub:
  `cmd_up { type, id, target, preset }` — request to run preset `preset` on
  device `target`. The hub validates the preset against `presets.json` and
  the source→target ACL (default-deny), then dispatches a normal `cmd`
  (action `shell`) to the target.
- hub → device (the requester):
  `ack_up { type, id, ok, result }` — terminal result of the cmd_up.
  `ok=false` covers unknown preset / ACL denial / target offline / cmd failure.

Still frozen for v1 clients: hello/hb/ack/cmd semantics unchanged. The Rust
client needs no changes (it only receives `cmd` and sends `ack`).

## v1.2 (additive — global clipboard sync, Task 1.8)

New frame type, fully backward compatible (unknown types are ignored by old
clients — verified on both):

- device → hub:
  `clip { type, id, text }` — THIS device pushes its clipboard to the fleet.
  `text` is a string of 1..65536 chars; anything else (missing, non-string,
  empty, or over the 64 KB cap) gets `error { code: 'bad_clip' }` — the
  connection stays up. `id` is optional (hub generates a UUID if absent).
  The hub stores the clip in `clip_history` (last 50 kept) and fans the frame
  out to every OTHER connected device right away — the sender never receives
  its own clip back.
- hub → device (fan-out AND reconnect catch-up):
  `clip { type, id, from, text }` — `from` is the pushing device's id.
  Sent immediately to all other online devices on push, and ONCE after
  `hello_ok` + `presets` on every (re)connect with the LATEST known clip
  (if any), so a reconnecting device catches up instantly. Frame order stays
  the hard rule: hello_ok first, presets second, clip third.

Desktop clipboard write on the rig is via `wl-copy` (Wayland) with `xclip`
(X11) fallback, discovered at daemon startup; with no desktop session the
daemon logs a warning and drops inbound clips. The rig's clipboard can be
PULLED from the phone via the `clip-read` preset (existing cmd_up path).
