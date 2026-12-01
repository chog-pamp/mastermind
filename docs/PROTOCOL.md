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
