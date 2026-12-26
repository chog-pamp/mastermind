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

## v1.3 (additive — device trust tiers, Task 2.0a)

REST surface (device-auth; all /trust *write* endpoints AND GET /trust require
the CALLER to hold `can_enroll=1`):

- `GET /trust` → `{ devices: [{ id, can_enroll, has_pin }],
  cmd_acl: [{ source, target, allowed }] }` — only DENIAL rows (allowed=false)
  are meaningful; an absent row means ALLOWED (open default, personal fleet).
- `POST /trust/enroll-flag { device, can_enroll: bool }` — flip a device's
  enrollment authority. REFUSES (403) the change that would leave NO device
  with can_enroll=1 (anti-lockout).
- `POST /trust/acl { source, target, allowed: bool }` — false inserts the
  explicit denial row; true deletes it.
- `POST /trust/pin { device, pin }` — PIN is 4-8 digits, hashed (scrypt)
  server-side, NEVER stored/returned in the clear.
- `DELETE /trust/pin { device }` — clear it.
- `POST /enroll` and `POST /enroll/:id/revoke` now 403 for devices without
  `can_enroll=1` ("enrollment requires can_enroll device").

WS changes (both additive, old clients unaffected):

- `presets` catalog entries now also carry `destructive: bool`.
- `cmd_up` accepts an optional `pin` field: when the named preset is flagged
  `destructive` AND the TARGET device has a pin_hash stored, the hub verifies
  msg.pin (scrypt) BEFORE dispatch; without a pin → `ack_up ok:false
  'pin required for destructive preset'`, wrong pin → `'pin invalid'`.
  Verification is hub-side only — the target device never sees the PIN and
  the Rust client needs no changes.
- Source→target authorization moved from the presets.json `acl` map to the
  `cmd_acl` table (materialized once from presets.json at migration; edited
  via POST /trust/acl afterwards). Denial is logged {from, to, preset}.

## v1.4 — Task 2.0b: hub-hosted folders drive (additive)

REST surface (device-auth via cert; share ACCESS always requires a grant row
for the requesting device — no grant = 403, even for can_enroll admins):

- `GET /shares` → `{ shares: [{ name, rw, created_at [, grants] }] }` — the
  requester's grants; `can_enroll=1` devices see ALL shares plus the per-share
  `grants` map. `rw` is 'ro' | 'rw' | null.
- `POST /shares { name }` (can_enroll=1) — name must match
  `[a-z0-9_-]{2,32}`; creates `data/shares/<name>/`.
- `DELETE /shares/:name` (can_enroll=1) — removes the folder + grants.
- `POST /shares/:name/grant { device, rw }` (can_enroll=1) — device must be
  in the inventory. `DELETE /shares/:name/grant/:device` revokes.
- `GET /shares/:name/list?path=` (ro|rw) → `{ entries: [{ name, size, mtime,
  isDir }] }`. Empty path = the share root.
- `GET /shares/:name/file?path=` (ro|rw) — streamed download.
- `PUT /shares/:name/file?path=` (rw) — raw `application/octet-stream` upload,
  piped to disk (never buffered), 512 MB per-file cap; overrun aborts the
  socket, partial file is deleted.
- `DELETE /shares/:name/file?path=` (rw).
- PATH SAFETY: any path with a `..` segment, a NUL, an absolute form, or one
  whose resolution escapes the share root → 400. Parents are created on
  upload; '' as a file path is refused.

WS changes (additive, old clients unaffected):

- `share_evt { share, from, path, op }` — hub fan-out to every OTHER online
  device after a share file put/delete. Informational; clients that don't
  know the frame just log/ignore it.

## v1.5 — Task 2.2: automatic bidirectional clipboard sync (client-side only)

NO protocol frames change and the hub needs NO changes. This version defines
the CLIENT-side echo-loop guard that makes automatic clipboard push safe on
every device (Android ClipboardMonitor accessibility service, Rust rig poll
job):

- Every device keeps two sha-256 values (hex, 16-char prefix — MUST be
  computed identically everywhere: sha-256 over the UTF-8 bytes of the text):
  - `lastClipHash`: hash of the last clip RECEIVED/APPLIED from the fleet.
    Updated in the inbound `clip` handler — fan-out AND reconnect catch-up
    alike, so a reconnecting device never re-pushes what it just caught up.
  - `lastSentHash`: hash of the last clip PUSHED by this device. Updated on
    every outgoing `clip` (auto AND manual).
- Rule: a device auto-pushes its local clipboard ONLY when
  `hash(local clipboard) != lastClipHash AND != lastSentHash`.
  This kills both echo directions:
  - phone-push → rig-apply → rig reads back its own clipboard == the content
    it just applied → `== lastClipHash` → rig stays silent;
  - desktop-copy → phone-apply → phone monitor reads back what it just
    applied → silent. No ping-pong.
- Baseline rule (restart safety): the FIRST clipboard read of a fresh poll
  loop (Rust session start, Android service connect) only sets
  `lastSentHash = hash(current clipboard)` and never pushes — a daemon/app
  restart must not re-push whatever was already on the clipboard.
- Poll cadence: 2 s on both clients; the Rust job skips silently when no
  clipboard backend/display exists; the Android monitor polls only while the
  WS session is online (`status` starts with "online") and the user's
  auto-sync toggle is on (the manual Push button stays unconditional).
- Inbound apply: a device receiving a clip writes it to its system clipboard
  (Android `setPrimaryClip` — note Android 10+ may drop background writes
  without input focus; the rig's `wl-copy`/`xclip` path is unconditioned)
  BEFORE the poll reads it back, and the hash is recorded first, so the
  applied content and its hash are consistent.

Setup note (Android): the ClipboardMonitor needs the one-time manual grant
Settings → Accessibility → Mastermind → On ("Mastermind clipboard sync");
the Clipboard card shows the live enable state and a deep-link button.

## v1.6 (additive — Task 2.3: app_version in hello, clip history + WG peer REST)

Fully backward compatible:

- `hello` MAY carry `app_version` (string, ≤ 32 chars) — stored on the device
  row and exposed by GET /devices. Old clients that omit it keep the previous
  value / NULL; no behavioral change.
- No new WS frames. New DEVICE-AUTH REST surfaces (cert identity, same as
  /trust and /shares):
  - GET /clips → `{clips:[{id, from_device, text, pinned, created_at}]}` — the
    50 newest rows, pinned first, then created_at DESC. Pinned rows are immune
    to the 50-unpinned prune (the v1.2 clip prune now keeps the 50 newest
    UNPINNED rows; pinned rows survive indefinitely).
  - POST /clips/:id/pin | /unpin, DELETE /clips/:id (any device-auth caller;
    clip history is fleet data, not trust data).
  - GET /wg/peers, DELETE /wg/peers/:id, POST /wg/peers {name, address?} —
    can_enroll=1 gated (same requireEnroller pattern). GET never returns key
    material (publicKey only); POST returns the NEW peer's config (private key
    + PSK included) for the caller to relay. DELETE refuses peers whose address
    belongs to an inventory device (devices.wg_ip) or the reserved 10.8.0.1.

## v1.7 (additive — Task 3.0: user-defined ACTIONS, shell + phone)

Fully backward compatible; the legacy `presets` frame and `cmd_up {preset}`
keep working unchanged.

- hub → device, pushed right after `hello_ok`:
  1. `presets { type, presets: [{ name, label, destructive }] }` — LEGACY
     shape, now DERIVED from the enabled shell actions (name = action id).
     Pre-0.13 clients keep rendering the same rig commands.
  2. `actions { type, actions: [{ id, label, kind, target, spec, destructive,
     enabled, created_by, created_at }] }` — the full catalog (shell + phone).
     `kind` is 'shell' | 'phone'. `spec` is an object: shell `{command,
     run_mode: 'supervised'|'detached'}`; phone `{type, params}` where `type`
     is one of the native Android actions (ping, notify, open_url, flashlight,
     volume, dnd, clipboard_write, shizuku, tasker.*) and `params` is its
     payload.
  Frame order stays the HARD RULE: hello_ok → presets → actions → clip
  catch-up. Old clients ignore the unknown `actions` frame type.
- device → hub: `cmd_up { type, id?, action: '<slug>', pin? }` — run an action
  from the catalog on the action's own target (no `target` field needed; the
  hub resolves it). Resolution order: `actions` table first (enabled rows),
  then the legacy `presets.json` fallback by the same name. ACL is the same
  `cmd_acl` source→target denial matrix; destructive actions use the same
  hub-side scrypt PIN gate against the TARGET's pin_hash.
  - shell supervised: `cmd { type:'shell', payload:{ command } }` to the
    target, synchronous, 4 KB output cap, 30 s ack SLA (unchanged rig path).
  - shell detached: the hub wraps the command as
    `nohup sh -c '<command>' >/dev/null 2>&1 &`; the ack returns immediately.
  - phone: `cmd { type: <spec.type>, payload: <spec.params> }` to the target.
  - result: `ack_up { type, id, ok, result }` back to the requester, exactly
    as v1.1.
- REST (device-auth; writes require can_enroll=1):
  - `GET /actions` → `{ actions: [...] }` (full catalog, any device).
  - `POST /actions { label, kind, target, spec, destructive?, enabled? }` —
    slug id auto-derived from the label (unique `-2` suffix on collision);
    validates kind, spec shape and that the target device exists.
  - `PATCH /actions/:id` — partial update (same validation).
  - `DELETE /actions/:id`.

## v1.8 (additive — Task 3.1: notification mirror, phone → other devices)

Fully backward compatible; old clients ignore the unknown frame type (the
Android `when` has no else branch, the Rust daemon logs and continues).

- device → hub: `notify_evt { type, id?, app, title, text, ts }` — THIS device
  mirrors one of its system notifications. `app` is a non-empty string
  (≤ 64 chars, the app label or package), `title` ≤ 512, `text` ≤ 4096, `ts`
  is the notification's post time (epoch ms). Missing `id` → hub UUID.
  Bad payloads get `error { code: 'bad_notify_evt' }`; the connection stays
  up. The hub stores the row in `notifications` (the 200 newest kept) and
  fans the frame out to every OTHER connected device right away — the sender
  never receives its own notification back.
- hub → device (fan-out): `notify_evt { type, from, app, title, text, ts }` —
  `from` is the mirroring device's id. Receivers show it as a system
  notification (Android `notify` channel; desktop in-app feed + log).
- REST (device-auth, any device — fleet data, no can_enroll gate):
  - `GET /notifications` → `{ notifications: [{ id, from_device, app, title,
    text, ts }] }` — the 100 newest rows, newest first.
- Android source filters (client-side): own package, ongoing /
  foreground-service notifications, channels below IMPORTANCE_DEFAULT, dedupe
  on package+title+text+postTime, and a 10/minute rate limit. The SETTINGS
  "Mirror notifications" toggle (default OFF) gates pushing entirely; the
  listener needs the one-time Notification-access grant (Settings →
  Notifications → Device & app notifications on GOS).

## v1.9 (additive — Task 3.2: remote input relay)

Fully backward compatible: old clients ignore the unknown `input` /
`input_evt` / `input_ack` frame types (Android `when` has no else, the Rust
daemon logs and continues).

- device → hub: `input { type, id?, target, kind, ...fields }` — the sender
  (typically the phone) asks the hub to inject ONE pointer/key event on
  `target`. `kind` is one of:
  - `move { dx, dy }` — relative pointer deltas, ints, |n| ≤ 1000
  - `click { button }` — 1 = left, 2 = right, 3 = middle
  - `scroll { dy }` — int, |n| ≤ 500 (positive = scroll down)
  - `key { key, mods[] }` — xkb-style key name (`Return`, `BackSpace`, `Tab`,
    `Escape`, `Up`/`Down`/`Left`/`Right`, letters, digits …); optional `mods`
    array of up to 6 names (`ctrl`, `shift`, `alt`, `super`/`meta`)
  - `text { text }` — type a string (1..1024 chars)
  Bad payloads / unknown kinds → `error { code: 'bad_input' }`; the socket
  stays up.
- Authorization: the same per-device `cmd_acl` source→target matrix as
  `cmd_up`. An explicit `allowed=0` row → `error { code: 'input_denied' }`
  and nothing is relayed.
- hub → target: `input_evt { type, id, from, kind, ... }` — the original
  frame verbatim plus `from` (sender device id). If the target has no live
  socket the hub answers the SENDER directly with
  `input_ack { id, ok: false, error: 'target <id> offline' }`.
- target → hub: `input_ack { type, id, ok, error? }` — the target reports
  whether the injection succeeded. The hub routes it to the ORIGINATING
  sender as `input_ack { id, ok, error? }` (pending relays expire after 10 s
  and are dropped when either socket closes). An `input_ack` that matches no
  pending relay → `error { code: 'unknown_input_ack' }`.
- Capability: a client advertises `"input"` in its `hello.caps` ONLY when an
  injection backend is available (Rust: `/dev/uinput` writable → evdev
  virtual mouse+keyboard, else `DISPLAY` + `xdotool` → XTEST, else no cap).
  The hub persists `hello.caps` into `devices.capabilities` on every hello;
  `GET /devices` exposes it so the phone's PEERS page shows **Control** only
  for online devices advertising `input`.
- No REST endpoint — the relay is WS-only and stateless apart from the
  short-lived pending-ack map.

## v1.10 (additive — Task 3.3: screen streaming)

Fully backward compatible: old clients ignore the unknown `screen_sub` /
`screen_unsub` / `screen_watch` / `screen_frame` frame types (Android `when`
has no else, the Rust daemon logs and continues). Nothing is persisted — a
screen frame lives in memory for the length of one relay.

- device → hub: `screen_sub { type, target }` — THIS device (the phone) asks to
  receive `target`'s screen frames. The hub checks the same `cmd_acl`
  source→target denial matrix as `cmd_up`/`input`; an explicit `allowed=0` row
  → `error { code: 'screen_denied' }` and nothing is relayed. An offline target
  → `error { code: 'screen_target_offline' }`. A missing `target` →
  `error { code: 'bad_screen' }`. Otherwise the socket is added as a
  subscriber of `target`; when it is the FIRST subscriber the hub sends the
  target `screen_watch { on: true }`.
- device → hub: `screen_unsub { type, target }` — stop receiving frames. When
  the LAST subscriber of `target` leaves, the hub sends the target
  `screen_watch { on: false }`. A subscriber socket that CLOSES is dropped the
  same way (no explicit unsub needed); a device that reconnects keeps its
  subscriptions (the records move to the new socket).
- hub → target: `screen_watch { type, on: bool }` — start (`on:true`) or stop
  (`on:false`) capturing. `on:false` = IDLE: no capture runs at all. A target
  that reconnects while subscribers exist is re-armed right after the
  handshake frames (`hello_ok` → `presets` → `actions` → `clip` order is
  unchanged).
- target → hub: `screen_frame { type, jpeg, w, h, ts }` — ONE captured frame.
  `jpeg` is base64 of a JPEG, capped at **300 KB of base64** (307200 chars);
  `w`/`h` are integers 1..16384 (the JPEG's real dimensions); `ts` is epoch ms.
  An oversized frame → `error { code: 'screen_frame_too_large' }`; a malformed
  one → `error { code: 'bad_screen_frame' }`; the socket stays up. Frames sent
  while nobody is subscribed are dropped silently.
- hub → subscriber: `screen_frame { type, from, jpeg, w, h, ts }` — `from` is
  the target device id. **Drop-oldest**: the hub keeps at most ONE pending
  frame per subscriber (and at most one send in flight), so a slow phone never
  accumulates a backlog — it skips intermediate frames and always ends on the
  newest. There is no ack: frames are best-effort and never stored.
- Capability: a client advertises `"screen"` in its `hello.caps` ONLY when a
  capture backend is available (Rust: `DISPLAY` + `ffmpeg` x11grab, else
  `import -window root`, else `WAYLAND_DISPLAY` + `grim`; else no cap). The
  hub persists `hello.caps` into `devices.capabilities` as before, so the
  phone's PEERS page shows **View** only for online devices advertising
  `screen`. Viewing needs `screen`; touch control on the viewer rides the v1.9
  `input` path and therefore additionally needs the target's `input` cap.
- Capture cadence (client-side): ≤5 fps (200 ms) while watched, nothing while
  idle; JPEG ≤1280 px wide at quality ~70. `MIND_SCREEN_BACKEND=auto|x11|wayland|none`
  overrides detection for tests.
- No REST endpoint — the relay is WS-only and in-memory (subscriber map).

## v1.11 (additive — Task 3.4: image clipboard + media controls)

Fully backward compatible: old clients ignore the unknown `media_state` /
`media_cmd` / `media_cmd_evt` / `media_ack` frame types (Android `when` has
no else, the Rust daemon logs and continues). The frame order HARD RULE is
unchanged: `hello_ok` → `presets` → `actions` → `clip`.

### Image clipboard

- device → hub: `clip { type, id?, text?, image_b64?, image_mime? }` — a clip
  may carry `image_b64` (base64 PNG or JPEG) INSTEAD OF or ALONGSIDE `text`.
  - `text`: 0..65536 chars; may be absent/empty for a pure image clip.
  - `image_b64`: base64 of a PNG or JPEG; **2 MB decoded cap** (2,796,219
    base64 chars). The hub derives the mime from the MAGIC BYTES (PNG
    `89 50 4E 47`, JPEG `FF D8 FF`) — a client-supplied `image_mime` is
    ignored. Anything else → `error { code: 'bad_clip_image' }`.
  - Oversized → `error { code: 'clip_image_too_large' }`; neither text nor
    image → `error { code: 'bad_clip' }`. The socket stays up.
  - Stored in `clip_history` (`image_mime`, `image_b64`; migration 012). The
    prune/pin semantics are unchanged: pinned rows are immune, the 50 newest
    UNPINNED rows are kept (text and image clips share the same window).
- hub → device (fan-out AND reconnect catch-up): `clip { id, from, text,
  image_mime?, image_b64? }` — the image fields are present only for image
  clips. The sender never receives its own clip back. Catch-up still rides
  right after `actions`.
- REST (device-auth, any device — fleet data, no can_enroll gate):
  - `GET /clips` → `{ clips: [{ id, from_device, text, image_mime, image_b64,
    pinned, created_at }] }` — `image_mime` / `image_b64` are `null` for text
    clips. `POST /clips/:id/pin|unpin` and `DELETE /clips/:id` work on image
    clips unchanged.
- Android (v0.17.0): ClipboardMonitor detects an `image/*` primary clip,
  reads the bytes, base64s them (recompressing to JPEG ≤1600 px when over
  ~1.9 MB), and pushes `clip { image_b64 }`. Inbound image clips are written
  to the system clipboard as a FileProvider content URI. The CLIPBOARD page
  and history sheet render sampled thumbnails; **Copy image** puts the image
  on the system clipboard. The echo-loop guard hashes the base64 string for
  image clips (same `lastClipHash` / `lastSentHash` rule as text).
- Desktop (v0.2.2): inbound image clips are shown in the Clipboard panel
  (base64 decoded to an `<img>`). No desktop image push and no desktop system
  clipboard write in this version.

### Media controls

- device → hub: `media_state { type, app, title, artist, playing, ts }` —
  the device's current now-playing state. `app` 1..64 chars, `title` /
  `artist` ≤256, `playing` bool, `ts` epoch ms (missing/invalid `ts` → now).
  Bad payloads → `error { code: 'bad_media_state' }`.
- hub: keeps the LATEST state per device in memory only (a snapshot is
  worthless after a restart; a device that disconnects has its snapshot
  dropped) and fans it out to every OTHER online device:
  `media_state { from, app, title, artist, playing, ts }`. The sender never
  gets its own state back. On `hello`, after the `clip` catch-up, the latest
  states of the other connected devices are replayed (post-handshake, frame
  order untouched).
- REST (device-auth, any device): `GET /media` → `{ media: [{ from_device,
  app, title, artist, playing, ts, online }] }` — one entry per device that
  currently reports a state.
- device → hub: `media_cmd { type, id?, target, action }` — transport control
  for `target`'s media. `action` ∈ `play` | `pause` | `next` | `prev`;
  anything else → `error { code: 'bad_media_cmd' }`. The same `cmd_acl`
  source→target denial matrix as `cmd_up`/`input`: an explicit `allowed=0`
  row → `error { code: 'media_denied' }`, nothing relayed.
- hub → target: `media_cmd_evt { id, from, action }`. An offline target
  answers the SENDER directly with `media_ack { id, ok: false, error:
  'target <id> offline' }`.
- target → hub: `media_ack { id, ok, error? }` → routed to the ORIGINATING
  sender as `media_ack { id, ok, error? }` (pending relays expire after 10 s
  and are dropped when either socket closes; an ack matching no pending
  relay → `error { code: 'unknown_media_ack' }`).
- Android (v0.17.0): NotifListener parses MediaStyle / CATEGORY_TRANSPORT
  notifications (metadata + PlaybackState via the notification's
  MediaSession token, falling back to EXTRA_TITLE/EXTRA_TEXT) and keeps the
  notification's own transport action PendingIntents (Play / Pause / Next /
  Previous, matched by action title). `media_cmd_evt` fires the matching
  PendingIntent; the result goes back as `media_ack`. Media notifications are
  not mirrored as `notify_evt`. When the media notification is removed the
  phone sends `media_state { playing: false }` and drops the snapshot.
- Desktop (v0.2.2): the Media card shows each device's now-playing
  (title/artist/app/playing) with ⏮ ▶/⏸ ⏭ buttons that send `media_cmd` to
  the device owning that state; the `media_ack` result is shown under the
  card.

## v1.12 (additive — Task 3.5: phone→phone control)

Fully backward compatible: NO new frame types and NO changed frame shapes.
The only wire-visible changes are (a) two new hello capability names and
(b) four new `input` kinds. Old clients ignore unknown caps and unknown
input kinds (Android `when` has no else; the Rust daemon logs and continues).
Frame order HARD RULE is unchanged: `hello_ok` → `presets` → `actions` →
`clip`.

### Capabilities

- `screen_src` — an Android target that can CAPTURE its screen
  (MediaProjection). Advertised in `hello.caps` while the capture session is
  ACTIVE (the user accepted the system "start recording" dialog and
  `ScreenSourceService` is running). When the session stops, the cap is
  dropped and the client reconnects so the next hello reflects it.
- `input_sink` — an Android target that can INJECT remote input
  (accessibility service: `dispatchGesture`, `performGlobalAction`,
  `ACTION_SET_TEXT`). Advertised while the accessibility service is enabled.
- Both are persisted into `devices.capabilities` by the existing hello rule;
  `GET /devices` exposes them. A device that has never sent caps has NULL →
  treated as "no caps".

### Gating (hub)

- `screen_sub { target }` accepts targets advertising `screen` (desktop
  Rust) OR `screen_src` (Android). A target advertising neither →
  `error { code: 'screen_no_cap' }`, no `screen_watch` is sent.
- `input { target, kind, ... }` accepts targets advertising `input`
  (desktop Rust) OR `input_sink` (Android). A target advertising neither →
  `error { code: 'input_no_cap' }`, nothing is relayed and no ack is
  produced.
- `cmd_acl` denial is checked FIRST and is unchanged (`screen_denied` /
  `input_denied` win over a missing cap). Offline target handling is
  unchanged (`screen_target_offline` / `input_ack ok:false`).
- The relay itself is untouched: `screen_watch`, `screen_frame` (drop-oldest,
  300 KB base64 cap, w/h 1..16384) and `input_evt` → `input_ack` work
  verbatim for phone sources/sinks.

### New absolute input kinds (v1.12)

Coordinates are in the TARGET's captured frame pixel space (the viewer maps
its fitted image box → frame w/h; the phone clamps to its real display).

- `tap { x, y }` — x,y integers 0..100000.
- `longpress { x, y }` — x,y integers 0..100000.
- `swipe { x1, y1, x2, y2, ms }` — coordinates 0..100000, `ms` integer
  1..10000.
- `global { action }` — `action` ∈ `back` | `home` | `recents`.
- `text { text }` already exists in v1.9 (1..1024 chars) and is now also
  applied by the Android sink (ACTION_SET_TEXT on the focused node, clipboard
  paste fallback).
- Malformed payloads / unknown kinds → `error { code: 'bad_input' }` (socket
  stays up), exactly like v1.9. The existing relative kinds (`move`,
  `click`, `scroll`, `key`) still validate and relay unchanged; a phone sink
  answers them `input_ack ok:false` ("unsupported kind on phone").

### Android (v0.18.0)

- Target: `ScreenSourceService` (foreground service, type `mediaProjection`,
  persistent notification) captures ImageReader → Bitmap → JPEG, 2.5 fps
  (400 ms), quality ~60, longest side ≤1280 px / shortest ≤720 px, and sends
  `screen_frame` only while `screen_watch {on:true}`. `on:false` stops the
  capture loop (projection stays alive, idle). `ClipboardMonitor`
  (accessibility service) is the input sink: `dispatchGesture` for
  tap/longpress/swipe, `performGlobalAction` for global, `ACTION_SET_TEXT`
  for text.
- Controller: the fullscreen viewer maps touch ABSOLUTELY when the target
  advertises `screen_src` (tap / longpress / swipe) and shows a Back/Home/
  Recents nav row sending `global`; desktop `screen` targets keep the
  relative move/click/scroll mapping. PEERS shows View for `screen` OR
  `screen_src`; the relative Control touchpad stays `input`-only.

## v1.13 (additive — Task 3.6: control-panel widgets)

Fully backward compatible: NO new WS frame types and NO changed frame shapes.
The frame order HARD RULE is unchanged (`hello_ok` → `presets` → `actions` →
`clip`). Widgets are a pure REST surface: the hub stores the layout and
computes every card payload; clients only GET the two read endpoints and
(when `can_enroll`) write the layout.

### Table (migration 013)

`widgets(id TEXT PK, type TEXT, title TEXT, config TEXT JSON, page INTEGER
DEFAULT 0, position INTEGER DEFAULT 0, size TEXT DEFAULT 'md', enabled INTEGER
DEFAULT 1, created_at TEXT)`. Seed page 0 with the nine built-in types once
(a `config` flag guards it so admin edits/deletes survive restarts):
`connection, actions, fleet, system, pm2, docker, media, clip, notifications`
(ids = type names).

v0.20.0: `processes` and `clock` are seeded **if absent by type** on boot
(own `config` flag `widgets_seeded_v020`, appended at the end of page 0 —
existing rows keep their ids and order).

### Type registry (`GET /widgets` → `types`)

Each entry: `{type, name, description, size, default_config}`. Built-in types
and default sizes: `connection` md, `actions` wide, `fleet` md, `system` md,
`pm2` md, `docker` sm, `media` wide, `clip` wide, `notifications` wide,
`processes` wide, `clock` md.
`size` is the client's column span hint: `sm`/`md` = half width, `wide` =
both columns.

### REST (device auth; writes require `can_enroll`)

- `GET /widgets` → `{types:[...], widgets:[{id,type,title,config,page,position,size,enabled,created_at}]}`
  — any device. `config` is parsed JSON (object). Ordered by page, position, id.
- `POST /widgets` `{type, title?, config?, size?, page?}` → `201 {ok, widget}`.
  `type` must be in the registry; `title` defaults to the type name (1..80
  chars); `size` defaults to the registry size (`sm|md|wide`); `config`
  defaults to the type's `default_config` (must be a JSON object); `page`
  defaults to 0. The id is a slug of the title (`title`, `title-2`, …).
  New rows are appended to the end of their page.
- `PATCH /widgets/:id` `{title?, config?, size?, enabled?}` → `{ok, widget}`.
  Only the listed fields change; same validation as POST. `enabled` is a
  boolean. Type is immutable. Unknown id → 404.
- `DELETE /widgets/:id` → `{ok, id}`. Unknown id → 404.
- `POST /widgets/reorder` `{order:[ids]}` → `{ok, widgets}`. `order` is an
  array of existing widget ids (no duplicates). Listed ids take positions
  0..N-1 in the given order; any omitted widgets follow in their current
  order, so a partial reorder never drops a slot. Unknown id → 400.
- Validation failures (unknown type, bad size, non-object config, bad title,
  bad page, malformed order) → `400 {error}`. Non-enroller writes → 403.

### Data (`GET /widgets/data`, any device)

`{ts, data: {<widget_id>: <payload>}}` — `data` has one key per widget row
(id), computed hub-side on demand. Non-connection providers are cached ~5 s
(`ts` is the cache timestamp, so repeated calls inside the window return the
same `ts`); `connection` is per requesting device and always live. Writes
invalidate the cache. Unknown types yield `null`.

Payloads:

- `connection`: `{online, device, app_version, hub}` — `online` = the
  requesting device has a live WS socket; `device` = its id; `app_version`
  from `devices.app_version`; `hub` = `mind.kranium.me`.
- `actions`: enabled catalog rows `[{id,label,kind,target,destructive}]`.
- `fleet`: `[{id, online, battery?, charging?, app_version, caps[]}]`
  (`battery`/`charging` only when present in the live heartbeat state;
  `caps` is the parsed capabilities array).
- `system`: `{uptime_s, mem_used_pct, mem_total, disk_used_pct, disk_free, load1}`
  from the rig (os + statvfs; mem/disk percentages 0..100, `mem_total` and
  `disk_free` in bytes).
- `pm2`: `{online, total, names[]}` from `pm2 jlist`; `null` if pm2 is missing
  or unparseable.
- `docker`: `{running, total}` (`docker ps -q` / `docker ps -aq`); `null` if
  docker is missing.
- `media`: `[{device, app, title, artist, playing}]` — latest in-memory
  media_state per device.
- `clip`: `{text, from, ts, has_image, pinned}` for the newest clip_history
  row (text truncated to 200 chars); `null` when there are no clips.
- `notifications`: the 5 newest mirrored notifications as
  `[{app, title, text, ts, from}]`.
- `processes` (v0.20.0): `{ts, total_cpu, items:[{name, cpu, mem_mb, count}]}`
  — `ps -eo comm,pcpu,pmem,rss --sort=-pcpu` (execFile, 4 s timeout), rows
  aggregated by identical `comm` (count + summed cpu/mem), top 16 by summed
  CPU; `cpu` is summed %CPU (one decimal), `mem_mb` summed RSS in MB,
  `total_cpu` the summed pcpu of every parsed row; `null` if ps is missing.
- `clock` (v0.20.0): always `null` — the client renders local time/date.

### Android (v0.20.0, versionCode 23)

- PhoneBox-look restyle, app-wide: bg `#0B100E`, cards `#161C19` with a 1dp
  `#232B26` hairline and 20dp radius, muted `#8B938F`, white values, hot pink
  `#FF4D8F` for uppercase bold-italic letter-spaced eyebrow labels, progress
  bars and the active nav pill. Metric accents: teal (CPU), green, lavender
  (RAM), amber, pink (SWAP), pale blue (DISK). Theme no longer follows dynamic
  color / system light mode.
- PANEL hero: status line (status dot · device id · battery % when known) +
  giant thin clock `HH:MM` with superscript seconds + date, ticked every 30 s;
  bell and admin ⋮ stay in the status line.
- Cards: `connection` (status line), `actions` (pill buttons), `fleet` (letter
  avatars), `system` → MEMORY card (uptime centered in the header; RAM / SWAP
  if present / DISK rows with right-aligned values + thin colored bars), `pm2`,
  `docker`, `media` (rounded art placeholder, white play circle, seek track,
  transport row), `clip`, `notifications` (letter avatars), `processes`
  (2-column tiles: avatar, name + ×count, CPU% big / mem small right, pink bar
  scaled to the list max; CPU | RAM segmented toggle re-sorts client-side),
  `clock` (client-rendered local clock).
- Bottom nav: pill bar with a pink-tinted active pill and a page dot.
- Existing behaviour kept: tap navigation, editor overlay, 15 s poll,
  pull-to-refresh, destructive-action PIN dialog.

### Android (v0.19.0, versionCode 22)

- Bottom pill nav: `PANEL · PEERS · FILES · CLIPS · SETTINGS`; PANEL replaces
  HOME and is the first/default tab. Existing pages unchanged.
- PANEL: scrollable 2-column grid of rounded widget cards (uppercase title,
  big value, muted sub-line). `wide` spans both columns, `sm`/`md` half.
  Polls `GET /widgets/data` every 15 s while visible + pull-to-refresh.
  `connection` renders status chip + device id + app version; `actions` runs
  quick actions (destructive → local PIN dialog; admins also get edit/new);
  `fleet` → PEERS; `clip` → CLIPS; `notifications` → existing sheet; `media`
  renders now-playing + ⏮ ⏸ ⏭ via `media_cmd`; `system`/`pm2`/`docker` render
  the hub numbers.
- Widget manager: PANEL ⋮ → Edit panel (admin / `can_enroll` only) — list with
  up/down reorder, enable toggle, remove, and add from the type catalog;
  every change is server-persisted through the REST endpoints above.

## v1.14 (additive — Task 3.8: AI-agent approvals + widget `requires` hints)

Backward compatible. Three new WS frame types (`approval_req` hub → device,
`approval_resp` device → hub, `approval_done` hub → device) and one new REST
surface. The frame order HARD RULE is unchanged: `hello_ok` → `presets` →
`actions` → `clip`; pending approval requests are replayed AFTER the clip
catch-up (and after the media_state catch-up), so old clients that ignore
unknown frames keep working.

### Table (migration 014)

`approvals(id TEXT PK, source TEXT, project TEXT, tool TEXT, detail TEXT
DEFAULT '', risk TEXT CHECK (risk IN ('low','high')) DEFAULT 'low', created
TEXT, decision TEXT CHECK (decision IN ('allow','deny','always')) NULL,
decided_at TEXT)`. `created`/`decided_at` are ISO-8601 UTC; `decision` is
NULL while pending. Pending rows older than 15 min are auto-denied by a
60 s sweeper (the hook's own long-poll gives up at 90 s).

### Agent token

At boot the hub reads/creates `data/approval-token`: 32 random bytes as 64
hex chars, `chmod 600`. This bearer is SEPARATE from `MIND_TOKEN` and is the
only credential accepted on the agent-side routes below (device mTLS headers
are ignored there; missing/wrong bearer → `401`).

### REST

Agent side (bearer = `Authorization: Bearer <data/approval-token>`):

- `POST /approvals` `{source, project, tool, detail, risk?}` → `201 {id}`.
  `source` 1..64, `project` 1..128, `tool` 1..128, `detail` 0..4000 chars;
  `risk` defaults to `low`, must be `low` or `high`. Inserts a pending row and
  broadcasts `approval_req` to every online device. Invalid body → `400`.
- `GET /approvals/:id` (no `wait`) → `{decision}` (`null` while pending).
  Unknown id → `404`.
- `GET /approvals/:id?wait=1` → long-poll, resolves as soon as a device
  decides: `{decision: 'allow'|'deny'|'always'}`, or after ≤90 s
  `{decision: null, timeout: true}`.

Device side (`deviceAuth` — mTLS CN via Caddy, local tests use
`x-mind-proxy` + `x-client-cn`):

- `GET /approvals?pending=1` → `{approvals:[{id, source, project, tool,
  detail, risk, created, decision, decided_at}]}` — pending rows, oldest
  first. Without `pending=1` returns the 50 newest rows (any decision).
- `POST /approvals/:id/decide` `{decision: allow|deny|always}` → `{ok, id,
  decision}` — REST alternative to the WS frame. Unknown id → `404`, already
  decided → `409`, bad decision → `400`.

### WS frames

- Hub → device `approval_req`: `{type, id, source, project, tool, detail,
  risk, ts}` (`ts` = epoch ms). Sent to all online devices on creation and
  replayed (oldest first) on every hello after the clip catch-up.
- Device → hub `approval_resp`: `{type, id, decision}` with `decision` in
  `allow|deny|always`. Unknown id → `error {code:'unknown_approval'}`;
  already decided → `error {code:'already_decided'}`; bad decision →
  `error {code:'bad_approval'}`. The socket stays open.
- Hub → all devices `approval_done`: `{type, id, decision}` — broadcast on
  every decision (WS or REST). Devices drop the request from their queue.

### Widget catalog (`GET /widgets` → `types`)

Each registry entry now also carries `requires` (short text ≤80 chars, e.g.
`"needs hub on the rig"`, `"phone source must be sharing"`), shown in the
PanelEditor add-list; the editor gained a filter field matching name / type /
description / requires.

### Android (v0.21.0, versionCode 24)

- Enrolled-identity fix: `CertAuth.pkcs8EcKey` parses the RFC 5915
  ECPrivateKey SEQUENCE inside the PKCS#8 OCTET STRING (openssl `genpkey`
  output) and SEC1 `BEGIN EC PRIVATE KEY`; raw 32-byte scalars still work.
  This was the cause of every unused enrollment since 12-23.
- Enroll dialog: "Share bundle" (`ACTION_SEND`) next to "Copy bundle".
  Join dialog: "Paste from clipboard" button (camera QR scan is not in this
  release — paste + share only).
- Approvals: `MastermindService` queues `approval_req` frames, posts a
  high-importance system notification, answers with `approval_resp`, and
  drops entries on `approval_done`. PANEL overlay shows project / tool /
  detail / source: low risk → Allow, Deny, Always allow; high risk → red
  banner + 60 s countdown (auto-deny at 0) and Allow needs a second tap
  (Confirm). Multiple requests queue.
- PanelEditor add-list shows each type's `requires` hint and has a filter
  field.
