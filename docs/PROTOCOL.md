# Mastermind WS Protocol v1 (FROZEN for client implementations)

Transport: WebSocket at ws://<hub>/ws — auth via same hook as REST (x-client-cn until Caddy mTLS; MIND_TOKEN bearer webhook fallback).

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
