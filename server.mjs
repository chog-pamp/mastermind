// mastermind — control plane (Task 1.1 scaffold + Task 1.2 WS command bus)
// Fastify + better-sqlite3 + ws, pm2-managed, 127.0.0.1:7020.
// Auth model (settled): per-device mTLS client certs, CN → device mapping,
// MIND_TOKEN bearer reserved for server-to-server webhooks only.
// Protocol: see docs/PROTOCOL.md (FROZEN v1 — clients compile against it).
import Fastify from 'fastify';
import Database from 'better-sqlite3';
import { WebSocket, WebSocketServer } from 'ws';
import { randomUUID, randomBytes, scryptSync, timingSafeEqual } from 'node:crypto';
import { execFile } from 'node:child_process';
import { readFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync,
         createReadStream, createWriteStream, readdirSync, statSync,
         statfsSync, chmodSync } from 'node:fs';
import os from 'node:os';
import zlib from 'node:zlib';
import { dirname, join, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

process.loadEnvFile(); // .env — MIND_TOKEN lives here, never in code

const ROOT = dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.PORT || 7020);
// CUTOVER (v0.7.0): bind stays 0.0.0.0 (the Caddy container reaches the hub
// over the docker bridge), but every request must carry MIND_PROXY_SECRET —
// a random token only Caddy knows (header_up X-Mind-Proxy <secret>). A
// direct caller on the WG/LAN cannot guess it, so header spoofing dies.
const HOST = process.env.HOST || '0.0.0.0';

// Protocol constants — mirrored in docs/PROTOCOL.md, do not change casually.
const PROTO_VERSION = 1;
const HEARTBEAT_INTERVAL = 30;      // s, advertised in hello_ok
const HELLO_TIMEOUT = 5_000;        // ms to send hello after upgrade
const CMD_TIMEOUT = 30_000;         // ms to ack a cmd frame
const OFFLINE_AFTER = 90_000;       // ms without hb → offline (sweeper)
const SWEEPER_EVERY = 15_000;       // ms sweeper tick

// --- state ---------------------------------------------------------------
mkdirSync(join(ROOT, 'data'), { recursive: true });
const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('journal_mode = WAL');
db.exec(readFileSync(join(ROOT, 'migrations', '001-init.sql'), 'utf8'));
migrate002();

// Bootstrap import: devices.json seeds the inventory exactly once.
// JSON is retired as state after this — SQLite is the source of record.
if (!db.prepare('SELECT 1 FROM config WHERE key = ?').get('imported_from_json')) {
  const inv = JSON.parse(readFileSync(join(ROOT, 'devices.json'), 'utf8'));
  const ins = db.prepare(`INSERT INTO devices
    (id, wg_ip, role, kind, capabilities, vpn_enrolled, cert_cn)
    VALUES (?, ?, ?, ?, ?, ?, ?)`);
  const tx = db.transaction(() => {
    for (const [id, d] of Object.entries(inv)) {
      ins.run(
        id, d.wg_ip ?? null, d.role, d.role, // kind defaults to role until onboarding refines it
        d.capabilities ? JSON.stringify(d.capabilities) : null,
        d.vpn_enrolled ? 1 : 0,
        d.cert_cn ?? id, // scaffold assumption: cert CN == device id
      );
    }
    db.prepare('INSERT INTO config (key, value) VALUES (?, ?)')
      .run('imported_from_json', new Date().toISOString());
  });
  tx();
  console.log('[mastermind] imported devices.json into sqlite');
}

function migrate002() {
  const cols = new Set(db.pragma('table_info(commands)').map(c => c.name));
  const want = { cmd_id: 'TEXT', result: 'TEXT', sent_at: 'TEXT', done_at: 'TEXT' };
  for (const [name, type] of Object.entries(want)) {
    if (!cols.has(name)) db.exec(`ALTER TABLE commands ADD COLUMN ${name} ${type}`);
  }
  db.exec('CREATE UNIQUE INDEX IF NOT EXISTS idx_commands_cmd_id ON commands(cmd_id)');
}

// Task 1.3: wg_reachable/last_probe columns (see migrations/003). Same
// idempotent in-place pattern as migrate002 — the .sql file documents shape,
// the pragma check is what actually runs at every boot.
function migrate003() {
  const cols = new Set(db.pragma('table_info(devices)').map(c => c.name));
  if (!cols.has('wg_reachable')) db.exec('ALTER TABLE devices ADD COLUMN wg_reachable INTEGER');
  if (!cols.has('last_probe'))   db.exec('ALTER TABLE devices ADD COLUMN last_probe TEXT');
}
migrate003();

// Task 1.4d: bootstrap the 'rig' headless computer row (see migrations/004).
// Same document-shape/run-in-code pattern: the .sql file documents intent,
// the idempotent INSERT OR IGNORE executed here is what actually runs.
db.exec(readFileSync(join(ROOT, 'migrations', '004-add-rig.sql'), 'utf8'));

// Task 1.5: single-use enrollment records (see migrations/005).
db.exec(readFileSync(join(ROOT, 'migrations', '005-enrollments.sql'), 'utf8'));

// Task 1.8: global clipboard history (see migrations/006). Last 50 rows are
// kept — the prune runs on every insert, so the table never grows unbounded.
db.exec(readFileSync(join(ROOT, 'migrations', '006-clip.sql'), 'utf8'));

// Task 2.0a: device trust tiers + control matrix (see migrations/007-trust.sql).
// can_enroll gates enrollment authority; pin_hash carries a scrypt hash (never
// the PIN); cmd_acl is the per-device control matrix (absent row = allowed,
// allowed=0 row = denied). The .sql file documents shape; this in-code
// migration is what actually runs at every boot.
function migrate007() {
  const cols = new Set(db.pragma('table_info(devices)').map(c => c.name));
  if (!cols.has('can_enroll')) db.exec('ALTER TABLE devices ADD COLUMN can_enroll INTEGER DEFAULT 0');
  if (!cols.has('pin_hash')) db.exec('ALTER TABLE devices ADD COLUMN pin_hash TEXT');
  db.exec(`CREATE TABLE IF NOT EXISTS cmd_acl (
    source_device TEXT NOT NULL,
    target_device TEXT NOT NULL,
    allowed       INTEGER NOT NULL DEFAULT 1,
    PRIMARY KEY (source_device, target_device))`);
  // Seed ONCE (config flag guards it so later admin edits survive restarts):
  // (1) enrollment authority to rig + pixel; (2) the presets.json 'acl'
  // materialized into cmd_acl — a source whose acl list omits a target gets a
  // denial row, preserving the old default-deny posture. After this boot the
  // matrix is live data: POST /trust/acl is the only way it changes.
  if (!db.prepare('SELECT 1 FROM config WHERE key = ?').get('trust_seeded_v007')) {
    const seed = db.transaction(() => {
      db.prepare('UPDATE devices SET can_enroll = 1 WHERE id IN (?, ?)').run('rig', 'pixel');
      const { acl = {} } = loadPresets();
      const targets = db.prepare('SELECT id FROM devices').all().map(r => r.id);
      const deny = db.prepare(
        'INSERT OR IGNORE INTO cmd_acl (source_device, target_device, allowed) VALUES (?, ?, 0)');
      for (const [source, allowed] of Object.entries(acl)) {
        if (!Array.isArray(allowed)) continue;
        for (const t of targets) {
          if (t !== source && !allowed.includes(t)) deny.run(source, t);
        }
      }
      db.prepare('INSERT INTO config (key, value) VALUES (?, ?)')
        .run('trust_seeded_v007', new Date().toISOString());
    });
    seed();
    console.log('[mastermind] trust seeded: can_enroll rig+pixel, cmd_acl from presets.json');
  }
}
migrate007();

// Task 2.0b: hub-hosted folders drive (see migrations/008-shares.sql). A
// share is one folder under data/shares/<name>/; access is grant-table-only
// (NO grant row = NO access, admins included). The folder root is created at
// every boot so shares survive even if data/ was cleaned.
function migrate008() {
  db.exec(`CREATE TABLE IF NOT EXISTS shares (
    name       TEXT PRIMARY KEY,
    created_at TEXT NOT NULL)`);
  db.exec(`CREATE TABLE IF NOT EXISTS share_grants (
    share_name TEXT NOT NULL,
    device_id  TEXT NOT NULL,
    rw         TEXT NOT NULL CHECK (rw IN ('ro','rw')),
    PRIMARY KEY (share_name, device_id))`);
  mkdirSync(join(ROOT, 'data', 'shares'), { recursive: true });
}
migrate008();

// Task 2.3 (v0.12.0): protocol v1.6 `app_version` on the device row + the
// `pinned` flag on clip history (see migrations/009). Same pragma-check
// pattern — the .sql documents shape, this is what runs at every boot.
function migrate009() {
  const devCols = new Set(db.pragma('table_info(devices)').map(c => c.name));
  if (!devCols.has('app_version')) db.exec('ALTER TABLE devices ADD COLUMN app_version TEXT');
  const clipCols = new Set(db.pragma('table_info(clip_history)').map(c => c.name));
  if (!clipCols.has('pinned')) db.exec('ALTER TABLE clip_history ADD COLUMN pinned INTEGER DEFAULT 0');
}
migrate009();

// Task 3.0 (v0.13.0): user-defined ACTIONS (see migrations/010-actions.sql).
// One row per action: shell (command + run_mode) or phone (native Android
// action type + params). Seeds ONCE from presets.json (shell, target rig)
// plus two premade phone actions on pixel — a config flag guards the seed so
// later admin edits/deletes survive restarts. The presets.json fallback in
// cmd_up keeps old clients/names working regardless.
function migrate010() {
  db.exec(`CREATE TABLE IF NOT EXISTS actions (
    id          TEXT PRIMARY KEY,
    label       TEXT NOT NULL,
    kind        TEXT NOT NULL CHECK (kind IN ('shell','phone')),
    target      TEXT NOT NULL,
    spec        TEXT NOT NULL,
    destructive INTEGER NOT NULL DEFAULT 0,
    enabled     INTEGER NOT NULL DEFAULT 1,
    created_by  TEXT,
    created_at  TEXT NOT NULL)`);
  if (db.prepare('SELECT 1 FROM config WHERE key = ?').get('actions_seeded_v010')) return;
  const tx = db.transaction(() => {
    const ins = db.prepare(`INSERT OR IGNORE INTO actions
      (id, label, kind, target, spec, destructive, enabled, created_by, created_at)
      VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)`);
    const { presets = [] } = loadPresets();
    const ts = new Date().toISOString();
    for (const p of presets) {
      if (!p || typeof p.name !== 'string' || typeof p.command !== 'string') continue;
      const id = slugifyActionId(p.name) || p.name;
      ins.run(id, p.label || p.name, 'shell', 'rig',
        JSON.stringify({ command: p.command, run_mode: 'supervised' }),
        p.destructive === true ? 1 : 0, 'system', ts);
    }
    // Premade phone actions (phonebox-esque), targeting the phone.
    ins.run('flashlight', 'Flashlight', 'phone', 'pixel',
      JSON.stringify({ type: 'flashlight', params: { on: true } }), 0, 'system', ts);
    ins.run('ping', 'Ping', 'phone', 'pixel',
      JSON.stringify({ type: 'ping', params: {} }), 0, 'system', ts);
    db.prepare('INSERT INTO config (key, value) VALUES (?, ?)')
      .run('actions_seeded_v010', ts);
  });
  tx();
  console.log('[mastermind] actions seeded: shell presets (rig) + flashlight/ping (pixel)');
}
migrate010();

// Task 3.1 (v0.14.0): notification mirror — device pushes `notify_evt`, the
// hub stores it (prune keeps the 200 newest) and fans it out to the other
// online devices. `ts` is the source notification's post time (epoch ms).
function migrate011() {
  db.exec(`CREATE TABLE IF NOT EXISTS notifications (
    id          TEXT PRIMARY KEY,
    from_device TEXT NOT NULL,
    app         TEXT NOT NULL,
    title       TEXT NOT NULL DEFAULT '',
    text        TEXT NOT NULL DEFAULT '',
    ts          INTEGER NOT NULL,
    created_at  TEXT NOT NULL)`);
}
migrate011();

// Task 3.4 (v0.17.0): image clipboard. clip_history gains image_mime +
// image_b64 (the base64 PNG/JPEG as pushed; ~2 MB decoded cap enforced in the
// `clip` handler). Text clips keep image_* NULL — existing rows are untouched
// and every old query keeps working. Same pragma-check pattern as 009.
function migrate012() {
  const clipCols = new Set(db.pragma('table_info(clip_history)').map(c => c.name));
  if (!clipCols.has('image_mime')) db.exec('ALTER TABLE clip_history ADD COLUMN image_mime TEXT');
  if (!clipCols.has('image_b64')) db.exec('ALTER TABLE clip_history ADD COLUMN image_b64 TEXT');
}
migrate012();

// Task 3.6 (v0.19.0): control-panel widgets — a hub-side widget registry and
// per-device grid layout (see migrations/013-widgets.sql). The panel is
// cloud-first: the phone renders cards, the hub computes every payload in
// GET /widgets/data (5s cache). Seed page 0 with the nine built-in widgets
// ONCE (a config flag guards it so admin edits/deletes survive restarts).
const WIDGET_TYPES = [
  { type: 'connection', name: 'Connection', size: 'md',
    description: 'Hub link status, device id and app version',
    requires: 'works on this device only', default_config: {} },
  { type: 'actions', name: 'Actions', size: 'wide',
    description: 'Quick-run buttons from the actions catalog',
    requires: 'needs hub on the rig', default_config: {} },
  { type: 'fleet', name: 'Fleet', size: 'md',
    description: 'Online devices with battery and app version',
    requires: 'needs other devices online', default_config: {} },
  { type: 'system', name: 'System', size: 'md',
    description: 'Rig uptime, memory, disk and load',
    requires: 'needs hub on the rig', default_config: {} },
  { type: 'pm2', name: 'PM2', size: 'md',
    description: 'PM2 process summary (online / total)',
    requires: 'needs pm2 on the rig', default_config: {} },
  { type: 'docker', name: 'Docker', size: 'sm',
    description: 'Running vs total containers',
    requires: 'needs docker on the rig', default_config: {} },
  { type: 'media', name: 'Now playing', size: 'wide',
    description: 'Now-playing per device with transport controls',
    requires: 'phone source must be sharing', default_config: {} },
  { type: 'clip', name: 'Clipboard', size: 'wide',
    description: 'Latest clip from the shared history',
    requires: 'needs hub clipboard history', default_config: {} },
  { type: 'notifications', name: 'Notifications', size: 'wide',
    description: 'The last five mirrored notifications',
    requires: 'needs notification mirror on source', default_config: {} },
  // Task 3.7 (v0.20.0): PhoneBox-look additions.
  { type: 'processes', name: 'Processes', size: 'wide',
    description: 'Top processes by CPU with memory (ps)',
    requires: 'needs hub on the rig', default_config: {} },
  { type: 'clock', name: 'Clock', size: 'md',
    description: 'Local time and date (rendered on the device)',
    requires: 'works offline', default_config: {} },
];
const WIDGET_TYPE_MAP = new Map(WIDGET_TYPES.map(t => [t.type, t]));
const WIDGET_SIZES = new Set(['sm', 'md', 'wide']);

function migrate013() {
  db.exec(`CREATE TABLE IF NOT EXISTS widgets (
    id          TEXT PRIMARY KEY,
    type        TEXT NOT NULL,
    title       TEXT NOT NULL,
    config      TEXT NOT NULL DEFAULT '{}',
    page        INTEGER NOT NULL DEFAULT 0,
    position    INTEGER NOT NULL DEFAULT 0,
    size        TEXT NOT NULL DEFAULT 'md',
    enabled     INTEGER NOT NULL DEFAULT 1,
    created_at  TEXT NOT NULL)`);
  if (db.prepare('SELECT 1 FROM config WHERE key = ?').get('widgets_seeded_v013')) return;
  const seeds = [
    ['connection', 'Connection', 'md'],
    ['actions', 'Actions', 'wide'],
    ['fleet', 'Fleet', 'md'],
    ['system', 'System', 'md'],
    ['pm2', 'PM2', 'md'],
    ['docker', 'Docker', 'sm'],
    ['media', 'Now playing', 'wide'],
    ['clip', 'Clipboard', 'wide'],
    ['notifications', 'Notifications', 'wide'],
  ];
  const ins = db.prepare(`INSERT OR IGNORE INTO widgets
    (id, type, title, config, page, position, size, enabled, created_at)
    VALUES (?, ?, ?, ?, 0, ?, ?, 1, ?)`);
  const ts = new Date().toISOString();
  const tx = db.transaction(() => {
    seeds.forEach(([type, title, size], i) => {
      const def = WIDGET_TYPE_MAP.get(type);
      ins.run(type, type, title, JSON.stringify(def?.default_config || {}), i, size, ts);
    });
    db.prepare('INSERT INTO config (key, value) VALUES (?, ?)')
      .run('widgets_seeded_v013', ts);
  });
  tx();
  console.log('[mastermind] widgets seeded: 9 page-0 defaults');
}
migrate013();

// Task 3.7 (v0.20.0): seed the two new widget types if absent. Guarded by its
// own config flag and by type — existing rows keep their ids/order untouched.
function seedWidgets020() {
  if (db.prepare('SELECT 1 FROM config WHERE key = ?').get('widgets_seeded_v020')) return;
  const ins = db.prepare(`INSERT OR IGNORE INTO widgets
    (id, type, title, config, page, position, size, enabled, created_at)
    VALUES (?, ?, ?, ?, 0, ?, ?, 1, ?)`);
  const extra = [['processes', 'Processes', 'wide'], ['clock', 'Clock', 'md']];
  const ts = new Date().toISOString();
  const tx = db.transaction(() => {
    for (const [type, title, size] of extra) {
      if (db.prepare('SELECT 1 FROM widgets WHERE type = ?').get(type)) continue;
      const pos = db.prepare('SELECT COALESCE(MAX(position), -1) + 1 AS p FROM widgets WHERE page = 0').get().p;
      const def = WIDGET_TYPE_MAP.get(type);
      ins.run(type, type, title, JSON.stringify(def?.default_config || {}), pos, size, ts);
    }
    db.prepare('INSERT OR IGNORE INTO config (key, value) VALUES (?, ?)')
      .run('widgets_seeded_v020', ts);
  });
  tx();
  console.log('[mastermind] widgets seeded: processes + clock (if absent)');
}
seedWidgets020();

// Task 3.8 (v0.21.0): AI-agent approval requests (PhoneBox "smart stuff").
// One row per permission prompt; decision stays NULL while pending. The
// bearer token for agent-side calls lives in data/approval-token (32-byte
// hex, chmod 600, created at boot if absent).
function migrate014() {
  db.exec(`CREATE TABLE IF NOT EXISTS approvals (
    id         TEXT PRIMARY KEY,
    source     TEXT NOT NULL,
    project    TEXT NOT NULL,
    tool       TEXT NOT NULL,
    detail     TEXT NOT NULL DEFAULT '',
    risk       TEXT NOT NULL DEFAULT 'low' CHECK (risk IN ('low','high')),
    created    TEXT NOT NULL,
    decision   TEXT CHECK (decision IN ('allow','deny','always')),
    decided_at TEXT)`);
}
migrate014();

// Folder root for every share (created at boot above; gitignored).
const SHARES_ROOT = join(ROOT, 'data', 'shares');

// --- trust helpers (Task 2.0a) ---------------------------------------------
const scryptN = 16384, scryptR = 8, scryptP = 1, scryptKeyLen = 32;

// Hash a 4-8 digit PIN with scrypt (random salt). Stored format:
// "scrypt$<saltHex>$<hashHex>" — the PIN itself is NEVER stored or logged.
function hashPin(pin) {
  const salt = randomBytes(16);
  const key = scryptSync(pin, salt, scryptKeyLen, { N: scryptN, r: scryptR, p: scryptP });
  return `scrypt$${salt.toString('hex')}$${key.toString('hex')}`;
}

function verifyPin(pin, stored) {
  if (typeof stored !== 'string') return false;
  const [scheme, saltHex, hashHex] = stored.split('$');
  if (scheme !== 'scrypt' || !saltHex || !hashHex) return false;
  const expected = Buffer.from(hashHex, 'hex');
  const actual = scryptSync(pin, Buffer.from(saltHex, 'hex'), expected.length,
    { N: scryptN, r: scryptR, p: scryptP });
  return expected.length === actual.length && timingSafeEqual(expected, actual);
}

const getDeviceTrust = db.prepare('SELECT id, can_enroll, pin_hash FROM devices WHERE id = ?');
const canEnroll = device => getDeviceTrust.get(device)?.can_enroll === 1;
const hasPin = device => !!getDeviceTrust.get(device)?.pin_hash;

// Anti-lockout: at least one device must always hold enrollment authority,
// otherwise a compromised/rerolled fleet could never enroll anything again.
function wouldRemoveLastEnroller(device) {
  if (canEnroll(device) !== true) return false;
  const others = db.prepare('SELECT COUNT(*) c FROM devices WHERE can_enroll = 1 AND id != ?')
    .get(device).c;
  return others === 0;
}

// Crash recovery: in-memory liveness is lost on restart — nothing is online.
db.prepare('UPDATE devices SET online = 0').run();

// --- auth hook (pluggable) ------------------------------------------------
// Task 1.7 — per-device mTLS client certs. Trust order:
//   (a) PROXY CERT PATH: header x-mind-proxy == '1' → the request came through
//       Caddy, which verified the mTLS client cert against the Mastermind CA
//       and set x-client-cn to the peer subject (FULL DN, e.g. "CN=pixel").
//       We parse the CN component out of the DN server-side. Client-supplied
//       copies of either header are stripped first — Caddy deletes + re-sets
//       them too; this is defense in depth against direct-to-hub spoofing.
//   (b) LEGACY PATH (TRANSITION MODE until leo confirms the phone runs
//       v0.4.0): a bare x-client-cn header on a direct connection. SPOOFABLE.
//       Every use is logged so the cutover audit can enumerate who still
//       depends on it. Removal = the one follow-up task in CHANGELOG.
//   (c) else error.
// Caddy placeholder gives the full subject DN; extract the first CN component.
function parseCnFromDn(dn) {
  const m = /(?:^|,)\s*CN=("?)([^",]+)\1/i.exec(String(dn));
  return m ? m[2] : null;
}

export function verifyCert(request) {
  // CUTOVER (v0.7.0): the legacy x-client-cn header path is GONE. Only
  // requests carrying MIND_PROXY_SECRET (Caddy injects it after verifying
  // the client cert) authenticate; the hub parses CN= from the forwarded
  // subject DN. A direct caller on the WG/LAN cannot forge the secret.
  const proxyOk = (request.headers['x-mind-proxy'] || '') === (process.env.MIND_PROXY_SECRET || '');
  const rawCn = request.headers['x-client-cn'] || '';
  delete request.headers['x-client-cn'];
  delete request.headers['x-mind-proxy'];
  if (!proxyOk || !process.env.MIND_PROXY_SECRET) {
    return { error: 'no verified client certificate' };
  }
  const cn = parseCnFromDn(rawCn);
  if (!cn) return { error: 'proxy request without a client-cert subject' };
  const device = db.prepare('SELECT id FROM devices WHERE cert_cn = ?').get(cn);
  if (!device) return { error: `unknown certificate CN: ${cn}` };
  // Task 1.5: the FIRST cert-authenticated contact from an enrolled device
  // marks its pending enrollment used.
  markEnrollmentUsed(device.id);
  return { device: device.id, authPath: 'proxy_cert', cn };
}

// Bearer fallback — ONLY for server-to-server webhooks (PhoneBox etc.),
// never for device requests. Devices authenticate with mTLS, no tokens.
function verifyBearer(request) {
  const auth = request.headers.authorization || '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : '';
  return token.length > 0 && token === process.env.MIND_TOKEN;
}

const deviceAuth = async (request, reply) => {
  const cert = verifyCert(request);
  if (!cert.error) {
    request.device = cert.device;
    request.authPath = cert.authPath;
    request.authCn = cert.cn ?? null;
    return;
  }
  if (verifyBearer(request)) { request.device = '_webhook'; request.authPath = 'bearer'; return; }
  return reply.code(403).send({ error: cert.error });
};

// POST /cmd/* accepts webhook bearer ONLY (Task 1.2 spec): devices talk to
// the hub over the WS protocol, they do not fire commands at each other via REST.
const webhookOnly = async (request, reply) => {
  if (verifyBearer(request)) { request.device = '_webhook'; return; }
  return reply.code(403).send({ error: 'webhook bearer required' });
};

// --- command bus state ----------------------------------------------------
const sockets  = new Map(); // deviceId -> ws (live socket, newest wins)
const devState = new Map(); // deviceId -> { lastSeen, battery, charging, screen }
const pending  = new Map(); // cmdId -> { device, timer, settle(ok, result) }
// v1.9 (Task 3.2): input relays awaiting an input_ack from the TARGET socket.
// id -> { from, target, timer } — the ack is routed back to `from`.
const pendingInput = new Map();

// v1.10 (Task 3.3): screen streaming relay. targetDeviceId -> Map<subscriberId,
// { ws, latest, sending }>. Frames are NOT queued: each subscriber holds at
// most ONE pending frame (drop-oldest) and at most one send in flight, so a
// slow phone can never build a backlog — it just skips intermediate frames.
const SCREEN_MAX_B64 = 300 * 1024; // ~300 KB base64 JPEG per screen_frame
const screenSubs = new Map();

// v0.17.0 (Task 3.4): media state + transport relay.
// mediaState: deviceId -> { app, title, artist, playing, ts } (latest only,
// in memory — a now-playing snapshot is worthless after a restart). Fanned
// out to every OTHER online device on each media_state frame and served by
// GET /media. pendingMedia: media_cmd relays awaiting media_ack from the
// TARGET socket; id -> { from, target, timer }.
const mediaState = new Map();
const pendingMedia = new Map();
const MEDIA_ACTIONS = new Set(['play', 'pause', 'next', 'prev']);

// v0.17.0: image clipboard validation. 2 MB decoded cap; the mime is derived
// from the magic bytes (never trusted from the client). Returns { mime } or
// { error }.
const CLIP_IMAGE_MAX_BYTES = 2 * 1024 * 1024;
const CLIP_IMAGE_MAX_B64 = Math.ceil(CLIP_IMAGE_MAX_BYTES * 4 / 3) + 16;
function clipImageInfo(b64) {
  if (typeof b64 !== 'string' || b64.length === 0) return { error: 'empty image' };
  if (b64.length > CLIP_IMAGE_MAX_B64) {
    return { error: `image too large (${b64.length} b64 chars > ${CLIP_IMAGE_MAX_B64})` };
  }
  let buf;
  try { buf = Buffer.from(b64, 'base64'); } catch { return { error: 'invalid base64' }; }
  if (buf.length === 0) return { error: 'invalid base64' };
  if (buf.length > CLIP_IMAGE_MAX_BYTES) {
    return { error: `image too large (${buf.length} bytes > ${CLIP_IMAGE_MAX_BYTES})` };
  }
  if (buf.length >= 8 && buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47) {
    return { mime: 'image/png' };
  }
  if (buf.length >= 3 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) {
    return { mime: 'image/jpeg' };
  }
  return { error: 'unsupported image format (PNG or JPEG only)' };
}

function failPendingMediaFor(device) {
  for (const [id, p] of pendingMedia) {
    if (p.from === device || p.target === device) {
      clearTimeout(p.timer);
      pendingMedia.delete(id);
    }
  }
}

// Hand one frame to a subscriber. Drop-oldest: while a send is in flight the
// newest frame replaces whatever was pending (the pending slot is only ever
// one frame deep).
function screenPush(sub, frameStr) {
  sub.latest = frameStr;
  if (sub.sending) return;
  sub.sending = true;
  (async () => {
    while (sub.latest !== null && sub.ws.readyState === WebSocket.OPEN) {
      const s = sub.latest;
      sub.latest = null;
      // The ws callback fires once the frame has been handed to the socket —
      // a paused/slow reader keeps it pending, which is exactly the backpressure
      // signal we want (newer frames then overwrite sub.latest).
      await new Promise(res => { try { sub.ws.send(s, () => res()); } catch { res(); } });
    }
    sub.sending = false;
  })();
}

// Drop one subscriber from `target`. Returns true when it was the LAST
// subscriber (the target's screen_watch is turned off).
function screenUnsub(target, deviceId) {
  const m = screenSubs.get(target);
  if (!m) return false;
  if (!m.delete(deviceId)) return false;
  if (m.size > 0) return false;
  screenSubs.delete(target);
  const tws = sockets.get(target);
  if (tws) sendFrame(tws, { type: 'screen_watch', on: false });
  return true;
}

// Forget a subscriber record everywhere (socket closed / superseded).
function screenForgetSocket(deviceId, ws) {
  for (const target of [...screenSubs.keys()]) {
    const m = screenSubs.get(target);
    const sub = m?.get(deviceId);
    if (sub && sub.ws === ws) screenUnsub(target, deviceId);
  }
}

// v1.9 input kinds: validate the per-kind payload, return error string or null.
function inputPayloadError(msg) {
  const kind = msg.kind;
  const isInt = n => Number.isInteger(n);
  switch (kind) {
    case 'move':
      if (!isInt(msg.dx) || !isInt(msg.dy) || Math.abs(msg.dx) > 1000 || Math.abs(msg.dy) > 1000)
        return 'move requires dx:int, dy:int (|n| <= 1000)';
      return null;
    case 'click':
      if (![1, 2, 3].includes(msg.button)) return 'click requires button: 1|2|3';
      return null;
    case 'scroll':
      if (!isInt(msg.dy) || Math.abs(msg.dy) > 500) return 'scroll requires dy:int (|n| <= 500)';
      return null;
    case 'key':
      if (typeof msg.key !== 'string' || msg.key.length < 1 || msg.key.length > 32)
        return 'key requires key:string 1..32';
      if (msg.mods !== undefined && (!Array.isArray(msg.mods) ||
          msg.mods.length > 6 || !msg.mods.every(m => typeof m === 'string' && m.length <= 16)))
        return 'key mods must be an array of <= 6 strings';
      return null;
    case 'text':
      if (typeof msg.text !== 'string' || msg.text.length < 1 || msg.text.length > 1024)
        return 'text requires text:string 1..1024';
      return null;
    // v1.12 (Task 3.5, additive): ABSOLUTE phone-screen input kinds. Coordinates
    // are in the TARGET's captured frame space (pixels); the phone sink clamps
    // them to its real display. Bounds are generous but finite so garbage is
    // still rejected — the same "unknown/invalid kind → error" rule holds.
    case 'tap':
    case 'longpress': {
      const ok = n => isInt(n) && n >= 0 && n <= 100000;
      if (!ok(msg.x) || !ok(msg.y))
        return `${kind} requires x:int, y:int (0..100000)`;
      return null;
    }
    case 'swipe': {
      const ok = n => isInt(n) && n >= 0 && n <= 100000;
      if (!ok(msg.x1) || !ok(msg.y1) || !ok(msg.x2) || !ok(msg.y2))
        return 'swipe requires x1,y1,x2,y2:int (0..100000)';
      if (!isInt(msg.ms) || msg.ms < 1 || msg.ms > 10000)
        return 'swipe requires ms:int 1..10000';
      return null;
    }
    case 'global':
      if (!['back', 'home', 'recents'].includes(msg.action))
        return 'global requires action: back|home|recents';
      return null;
    default:
      return `unknown input kind: ${String(kind).slice(0, 32)}`;
  }
}

// v1.12 (Task 3.5): capability lookup on the persisted hello.caps. A target
// that has not (re)connected since caps were introduced has capabilities NULL
// → treated as "no caps" (the hub never guesses a backend on the device's
// behalf).
function deviceCaps(deviceId) {
  const row = db.prepare('SELECT capabilities FROM devices WHERE id = ?').get(deviceId);
  if (!row || !row.capabilities) return [];
  try {
    const caps = JSON.parse(row.capabilities);
    return Array.isArray(caps) ? caps : [];
  } catch { return []; }
}
function deviceHasCap(deviceId, caps) {
  const have = deviceCaps(deviceId);
  return caps.some(c => have.includes(c));
}

function failPendingInputFor(device) {
  for (const [id, p] of pendingInput) {
    if (p.from === device || p.target === device) {
      clearTimeout(p.timer);
      pendingInput.delete(id);
    }
  }
}

const nowIso = () => new Date().toISOString();

function closeWith(ws, code, reason) {
  try { ws.close(code, reason); } catch { try { ws.terminate(); } catch {} }
}
function sendFrame(ws, frame) {
  if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(frame));
}
function sendError(ws, code, message) {
  sendFrame(ws, { type: 'error', code, message });
}

// --- Task 3.8 (v0.21.0): AI-agent approval requests --------------------------
// Agents (Claude Code hooks etc.) POST /approvals with a bearer token read
// from data/approval-token; the phone sees the request over WS and answers
// with approval_resp. The agent long-polls GET /approvals/:id?wait=1.
const APPROVAL_TOKEN_PATH = join(ROOT, 'data', 'approval-token');
function loadApprovalToken() {
  try {
    const existing = readFileSync(APPROVAL_TOKEN_PATH, 'utf8').trim();
    if (/^[0-9a-f]{64}$/.test(existing)) {
      chmodSync(APPROVAL_TOKEN_PATH, 0o600);
      return existing;
    }
  } catch { /* missing → create below */ }
  const token = randomBytes(32).toString('hex'); // 32 bytes = 64 hex chars
  writeFileSync(APPROVAL_TOKEN_PATH, token + '\n', { mode: 0o600 });
  chmodSync(APPROVAL_TOKEN_PATH, 0o600);
  console.log('[mastermind] approval token created (data/approval-token)');
  return token;
}
const APPROVAL_TOKEN = loadApprovalToken();

// Constant-time comparison; the agent bearer is SEPARATE from MIND_TOKEN.
function verifyApprovalBearer(request) {
  const auth = request.headers.authorization || '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : '';
  if (token.length !== APPROVAL_TOKEN.length) return false;
  return timingSafeEqual(Buffer.from(token), Buffer.from(APPROVAL_TOKEN));
}
const approvalAgentAuth = async (request, reply) => {
  if (!verifyApprovalBearer(request)) {
    return reply.code(401).send({ error: 'approval bearer token required' });
  }
};

const APPROVAL_DECISIONS = new Set(['allow', 'deny', 'always']);
const APPROVAL_RISKS = new Set(['low', 'high']);
const APPROVAL_WAIT_MS = 90_000;
const approvalWaiters = new Map(); // approval id -> Set<settle(decision)>

function approvalRow(r) {
  return {
    id: r.id, source: r.source, project: r.project, tool: r.tool, detail: r.detail,
    risk: r.risk, created: r.created, decision: r.decision ?? null,
    decided_at: r.decided_at ?? null,
  };
}

function broadcastFrame(frame) {
  const raw = JSON.stringify(frame);
  for (const ws of sockets.values()) {
    if (ws.readyState === WebSocket.OPEN) ws.send(raw);
  }
}

// Record a decision exactly once; resolve long-poll waiters and broadcast
// approval_done to every online device (the decider included — its overlay
// closes from the same frame).
function resolveApproval(id, decision) {
  const row = db.prepare('SELECT * FROM approvals WHERE id = ?').get(id);
  if (!row) return { error: 'unknown_approval' };
  if (row.decision) return { error: 'already_decided', row };
  db.prepare('UPDATE approvals SET decision = ?, decided_at = ? WHERE id = ?')
    .run(decision, nowIso(), id);
  const updated = db.prepare('SELECT * FROM approvals WHERE id = ?').get(id);
  const waiters = approvalWaiters.get(id);
  if (waiters) {
    approvalWaiters.delete(id);
    for (const settle of waiters) settle(updated.decision);
  }
  broadcastFrame({ type: 'approval_done', id, decision });
  app.log.info({ approval: id, decision, source: row.source, project: row.project,
    tool: row.tool }, 'approval decided');
  return { row: updated };
}

// Pending requests older than 15 min are auto-denied so a dead agent never
// leaves an overlay queued forever. The hook's own long-poll times out at 90s.
setInterval(() => {
  const cutoff = new Date(Date.now() - 15 * 60 * 1000).toISOString();
  for (const r of db.prepare(
    'SELECT id FROM approvals WHERE decision IS NULL AND created < ?').all(cutoff)) {
    resolveApproval(r.id, 'deny');
  }
}, 60_000).unref();

// Task 2.1 — phone→computer preset commands. The phone NEVER sends shell:
// it names a preset from presets.json (committed allowlist) and the hub
// resolves name → command and dispatches to the target device as a normal
// shell cmd. acl in presets.json says which source device may target which
// device; default-deny for anything not listed. Re-read on every cmd_up so
// edits to presets.json apply without a hub restart.
function loadPresets() {
  try { return JSON.parse(readFileSync(join(ROOT, 'presets.json'), 'utf8')); }
  catch { return { acl: {}, presets: [] }; }
}

// --- Task 3.0: actions (user-defined shell + phone commands) -----------------
// A slug from a human label: lowercase, non-alnum → '-', max 32 chars. The
// unique suffix (action-2, action-3…) is added by the caller at INSERT time.
function slugifyActionId(label) {
  const s = String(label || '').toLowerCase()
    .normalize('NFKD').replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '').slice(0, 32).replace(/-+$/g, '');
  return s;
}

const PHONE_ACTION_TYPES = new Set([
  'ping', 'notify', 'open_url', 'flashlight', 'volume', 'dnd',
  'clipboard_write', 'shizuku',
]);

// Returns null when the spec is valid, else an error string. Kind is assumed
// already validated. Shell: {command, run_mode?}; phone: {type, params?}.
function validateActionSpec(kind, spec) {
  if (typeof spec !== 'object' || spec === null || Array.isArray(spec)) {
    return 'spec must be a JSON object';
  }
  if (kind === 'shell') {
    if (typeof spec.command !== 'string' || spec.command.trim().length === 0 ||
        spec.command.length > 4096) {
      return 'shell spec requires command:string (1..4096 chars)';
    }
    if (spec.run_mode !== undefined && spec.run_mode !== 'supervised' && spec.run_mode !== 'detached') {
      return "shell spec run_mode must be 'supervised' or 'detached'";
    }
    return null;
  }
  if (typeof spec.type !== 'string' || spec.type.length === 0 || spec.type.length > 64) {
    return 'phone spec requires type:string';
  }
  if (!PHONE_ACTION_TYPES.has(spec.type) && !spec.type.startsWith('tasker.')) {
    return `unsupported phone type: ${spec.type}`;
  }
  if (spec.params !== undefined &&
      (typeof spec.params !== 'object' || spec.params === null || Array.isArray(spec.params))) {
    return 'phone spec params must be a JSON object';
  }
  return null;
}

// Normalize a validated spec to its stored shape (defaults applied).
function normalizeActionSpec(kind, spec) {
  if (kind === 'shell') {
    return { command: spec.command, run_mode: spec.run_mode || 'supervised' };
  }
  return { type: spec.type, params: spec.params || {} };
}

function actionRow(r) {
  let spec = {};
  try { spec = JSON.parse(r.spec || '{}'); } catch { spec = {}; }
  return {
    id: r.id, label: r.label, kind: r.kind, target: r.target, spec,
    destructive: r.destructive === 1, enabled: r.enabled === 1,
    created_by: r.created_by ?? null, created_at: r.created_at,
  };
}

const listActions = db.prepare('SELECT * FROM actions ORDER BY target, kind, label, id');
const getActionStmt = db.prepare('SELECT * FROM actions WHERE id = ?');

// Single-quote a string for /bin/sh (detached wrapping only — the command
// itself is the admin's, this just prevents quote breakage of the nohup wrapper).
function shellQuote(s) {
  return `'${String(s).replace(/'/g, `'\\''`)}'`;
}

// Mark a command terminal in the commands table.
const setCmd = db.prepare('UPDATE commands SET status = ?, result = ?, done_at = ? WHERE cmd_id = ?');
function finalizeCmd(id, status, result) {
  setCmd.run(status, result === null ? null : JSON.stringify(result), nowIso(), id);
}

// Dispatch one command to a live device socket. Resolves with terminal status.
// Caller has already checked the device exists and has a live socket.
function dispatch(device, action, payload) {
  const id = randomUUID();
  const ws = sockets.get(device);
  db.prepare(`INSERT INTO commands (device, action, payload, status, cmd_id, sent_at)
              VALUES (?, ?, ?, 'sent', ?, ?)`)
    .run(device, action, JSON.stringify(payload), id, nowIso());
  return new Promise(resolve => {
    const settle = (ok, result) => {
      clearTimeout(timer);
      pending.delete(id);
      const status = ok ? 'acked' : 'failed';
      finalizeCmd(id, status, result);
      resolve({ id, status, result });
    };
    const timer = setTimeout(() => {
      if (!pending.has(id)) return;
      pending.delete(id);
      finalizeCmd(id, 'timeout', null);
      resolve({ id, status: 'timeout', result: null });
    }, CMD_TIMEOUT);
    pending.set(id, { device, timer, settle });
    app.log.info({ cmd: id, device, action }, 'dispatching command');
    sendFrame(ws, { type: 'cmd', id, action, payload });
  });
}

// Fail every pending command of a device (socket died / superseded / offline sweep).
function failPendingFor(device) {
  for (const [id, p] of pending) {
    if (p.device !== device) continue;
    clearTimeout(p.timer);
    pending.delete(id);
    finalizeCmd(id, 'failed', { error: 'device socket closed' });
  }
}

// --- app ------------------------------------------------------------------
const app = Fastify({ logger: true });

// --- WS endpoint ----------------------------------------------------------
const wss = new WebSocketServer({ noServer: true });

function onConnection(ws, cnDevice) {
  let deviceId = null;
  const helloTimer = setTimeout(() => closeWith(ws, 4401, 'hello timeout'), HELLO_TIMEOUT);

  ws.on('message', raw => {
    let msg;
    try { msg = JSON.parse(raw.toString()); }
    catch { return sendError(ws, 'bad_json', 'frame is not valid JSON'); }
    if (typeof msg !== 'object' || msg === null || typeof msg.type !== 'string') {
      return sendError(ws, 'bad_frame', 'frame must be an object with a "type" field');
    }

    // Handshake gate: exactly one hello, nothing else before it.
    if (deviceId === null) {
      if (msg.type !== 'hello') return closeWith(ws, 4401, 'hello required before other frames');
      if (typeof msg.v !== 'number') return closeWith(ws, 4400, 'missing protocol version');
      if (msg.v > PROTO_VERSION) return closeWith(ws, 4402, 'unsupported protocol version');
      if (!Number.isInteger(msg.v) || msg.v < 1) return closeWith(ws, 4400, 'invalid protocol version');
      if (typeof msg.device !== 'string' || msg.device.length === 0)
        return closeWith(ws, 4400, 'missing device id');
      if (msg.device !== cnDevice) return closeWith(ws, 4401, 'device identity mismatch');
      const row = db.prepare('SELECT id FROM devices WHERE id = ?').get(msg.device);
      if (!row) return closeWith(ws, 4401, 'unknown device');

      clearTimeout(helloTimer);
      deviceId = msg.device;
      // v1.6 (Task 2.3, additive): hello MAY carry `app_version` — stored on
      // the device row so /devices shows who runs what (old clients that omit
      // it keep the previous value / NULL; fine by design).
      if (typeof msg.app_version === 'string' &&
          msg.app_version.length > 0 && msg.app_version.length <= 32) {
        db.prepare('UPDATE devices SET app_version = ? WHERE id = ?')
          .run(msg.app_version, deviceId);
      }
      // v1.9 (Task 3.2): hello `caps` is persisted so the fleet UI can decide
      // who offers remote input (capability `input`) — devices.capabilities.
      if (Array.isArray(msg.caps) && msg.caps.length <= 64 &&
          msg.caps.every(c => typeof c === 'string' && c.length <= 32)) {
        db.prepare('UPDATE devices SET capabilities = ? WHERE id = ?')
          .run(JSON.stringify(msg.caps), deviceId);
      }
      const old = sockets.get(deviceId);
      if (old && old !== ws) {
        app.log.warn({ device: deviceId }, 'duplicate device connection — newest wins, closing oldest');
        failPendingFor(deviceId); // pending cmds of the old socket fail; re-dispatch if needed
        closeWith(old, 4409, 'superseded by newer connection');
      }
      sockets.set(deviceId, ws);
      // v1.10: a (re)connecting device keeps any screen subscriptions it had
      // as a SUBSCRIBER (the record now points at the fresh socket), and if
      // somebody is already watching IT as a TARGET the watch is re-armed
      // below (after the handshake frames).
      for (const m of screenSubs.values()) {
        const sub = m.get(deviceId);
        if (sub && sub.ws !== ws) { sub.ws = ws; sub.latest = null; }
      }
      devState.set(deviceId, { lastSeen: Date.now(), battery: null, charging: null, screen: null });
      db.prepare('UPDATE devices SET online = 1, last_seen = ? WHERE id = ?').run(nowIso(), deviceId);
      app.log.info({ device: deviceId }, 'device registered');
      // ORDER MATTERS: hello_ok MUST be the first frame (both clients gate on
      // it). v1.1's preset catalog (names + labels only) goes second — old
      // clients that read strictly one frame are unaffected by later frames.
      sendFrame(ws, { type: 'hello_ok', heartbeat_interval: HEARTBEAT_INTERVAL });
      // v1.7 (Task 3.0): the legacy `presets` frame is DERIVED from the enabled
      // shell actions (old shape: name + label + destructive) so pre-0.13
      // clients keep rendering the rig commands unchanged. Then the new
      // `actions` frame carries the full catalog (shell + phone).
      const shellActions = listActions.all().map(actionRow)
        .filter(a => a.enabled && a.kind === 'shell');
      const legacyPresets = shellActions.length > 0
        ? shellActions.map(a => ({
            name: a.id, label: a.label, destructive: a.destructive === true,
          }))
        : (loadPresets().presets || []).map(p => ({
            name: p.name, label: p.label, destructive: p.destructive === true,
          }));
      sendFrame(ws, { type: 'presets', presets: legacyPresets });
      // v1.7: full action catalog (shell + phone), AFTER presets. Old clients
      // ignore the unknown frame type (verified: Android `when` has no else,
      // the Rust client logs and continues).
      sendFrame(ws, {
        type: 'actions',
        actions: listActions.all().map(actionRow).filter(a => a.enabled),
      });
      // v1.2 catch-up: after hello_ok + presets (+ actions) — frame-order HARD
      // RULE — the newest known clip follows so a reconnecting device is
      // current at once. Old clients ignore unknown frame types.
      const latestClip = db.prepare(
        `SELECT id, from_device, text, image_mime, image_b64 FROM clip_history
         ORDER BY created_at DESC, rowid DESC LIMIT 1`
      ).get();
      if (latestClip) {
        const clipFrame = {
          type: 'clip', id: latestClip.id, from: latestClip.from_device, text: latestClip.text,
        };
        if (latestClip.image_mime && latestClip.image_b64) {
          clipFrame.image_mime = latestClip.image_mime;
          clipFrame.image_b64 = latestClip.image_b64;
        }
        sendFrame(ws, clipFrame);
      }
      // v0.17.0 (Task 3.4): after the clip catch-up (frame order HARD RULE
      // hello_ok → presets → actions → clip untouched) replay the latest
      // now-playing state of every OTHER device so a reconnecting/desktop
      // client shows the current track without a REST round-trip.
      for (const [mdev, m] of mediaState) {
        if (mdev === deviceId) continue;
        sendFrame(ws, { type: 'media_state', from: mdev, ...m });
      }
      // v1.14 (Task 3.8): replay pending AI-agent approval requests AFTER the
      // clip catch-up — the hello_ok → presets → actions → clip order is
      // untouched. A reconnecting phone rebuilds its approval queue.
      for (const a of db.prepare(
        'SELECT * FROM approvals WHERE decision IS NULL ORDER BY created ASC').all()) {
        sendFrame(ws, {
          type: 'approval_req', id: a.id, source: a.source, project: a.project,
          tool: a.tool, detail: a.detail, risk: a.risk,
          ts: Date.parse(a.created) || Date.now(),
        });
      }
      // v1.10 (Task 3.3): a subscriber may still be watching this device from
      // before it (re)connected — re-arm the capture. Post-handshake push, so
      // the hello_ok → presets → actions → clip order is untouched.
      if (screenSubs.has(deviceId)) sendFrame(ws, { type: 'screen_watch', on: true });
      return;
    }

    switch (msg.type) {
      case 'hb': {
        const b = msg.battery;
        if (!Number.isInteger(b) || b < 0 || b > 100 ||
            typeof msg.charging !== 'boolean' || typeof msg.screen !== 'boolean') {
          return sendError(ws, 'bad_hb', 'hb requires battery:int 0-100, charging:bool, screen:bool');
        }
        const s = devState.get(deviceId);
        s.lastSeen = Date.now();
        s.battery = b; s.charging = msg.charging; s.screen = msg.screen;
        db.prepare('UPDATE devices SET online = 1, last_seen = ? WHERE id = ?').run(nowIso(), deviceId);
        return;
      }
      case 'ack': {
        const p = pending.get(msg.id);
        if (!p || p.device !== deviceId) return sendError(ws, 'unknown_ack', 'ack does not match a pending command');
        p.settle(msg.ok === true, msg.result ?? null);
        return;
      }
      case 'cmd_up': {
        // v1.1 (additive, device → hub): run a PRESET shell command on another
        // device. { type:'cmd_up', id?, target, preset, pin? } → ack_up { id, ok, result }.
        // v1.3 (Task 2.0a): the per-device control matrix `cmd_acl` now owns
        // source→target authorization — an explicit allowed=0 row DENIES, an
        // absent row ALLOWS (open default for a personal fleet). presets.json
        // was materialized into cmd_acl at the 007 seed; /trust/acl edits it.
        // Also: a preset flagged `destructive: true` targeting a device with a
        // pin_hash set REQUIRES msg.pin (scrypt-verified here, hub-side — the
        // PIN never reaches the target device or any log).
        // v1.7 (Task 3.0): cmd_up now accepts `action:<slug>` — an actions-table
        // row (shell OR phone) resolved hub-side. `target` is optional for an
        // action (the row owns it). The legacy `preset:<name>` shape still
        // works: actions table first, then presets.json fallback (compat).
        const upId = (typeof msg.id === 'string' && msg.id.length > 0) ? msg.id : randomUUID();
        const targetReq = typeof msg.target === 'string' ? msg.target : '';
        const presetName = typeof msg.preset === 'string' ? msg.preset : '';
        const actionName = typeof msg.action === 'string' ? msg.action : '';
        const lookup = actionName || presetName;
        let action = null;
        let preset = null;
        let target = targetReq;
        if (lookup) {
          const row = getActionStmt.get(lookup);
          if (row && row.enabled === 1) {
            action = actionRow(row);
            target = action.target;
          } else {
            const { presets = [] } = loadPresets();
            preset = presets.find(p => p.name === lookup);
          }
        }
        const denied = target
          ? !!db.prepare(
              'SELECT 1 FROM cmd_acl WHERE source_device = ? AND target_device = ? AND allowed = 0'
            ).get(deviceId, target)
          : false;
        if (!target || (!action && !preset) || denied) {
          const err = !lookup
            ? 'missing action'
            : !target
              ? 'missing target'
              : (!action && !preset)
                ? (actionName ? `unknown action: ${lookup}` : `unknown preset: ${lookup}`)
                : `target ${target} denied for ${deviceId} (cmd_acl)`;
          app.log.warn({ from: deviceId, to: target, action: lookup }, `cmd_up denied: ${err}`);
          return sendFrame(ws, { type: 'ack_up', id: upId, ok: false, result: { error: err } });
        }
        const destructive = action ? action.destructive === true : preset.destructive === true;
        const upResult = { error: '' };
        if (destructive && hasPin(target)) {
          const stored = getDeviceTrust.get(target).pin_hash;
          const pin = typeof msg.pin === 'string' ? msg.pin : '';
          if (!pin) upResult.error = 'pin required for destructive action';
          else if (!verifyPin(pin, stored)) upResult.error = 'pin invalid';
          if (upResult.error) {
            app.log.warn(
              { from: deviceId, to: target, action: lookup },
              `cmd_up pin gate: ${upResult.error}`);
            return sendFrame(ws, {
              type: 'ack_up', id: upId, ok: false, result: upResult,
            });
          }
        }
        const tws = sockets.get(target);
        if (!tws || tws.readyState !== WebSocket.OPEN) {
          return sendFrame(ws, {
            type: 'ack_up', id: upId, ok: false,
            result: { error: `target ${target} offline` },
          });
        }
        app.log.info(
          { from: deviceId, to: target, action: lookup, kind: action?.kind ?? 'shell' },
          'cmd_up dispatch');
        let run;
        if (action && action.kind === 'phone') {
          // Phone action: the spec.type is the native Android action name and
          // spec.params its payload — identical to a direct cmd frame.
          run = dispatch(target, action.spec.type, action.spec.params || {});
        } else if (action) {
          const mode = action.spec.run_mode === 'detached' ? 'detached' : 'supervised';
          const command = mode === 'detached'
            ? `nohup sh -c ${shellQuote(action.spec.command)} >/dev/null 2>&1 &`
            : action.spec.command;
          run = dispatch(target, 'shell', { command });
        } else {
          run = dispatch(target, 'shell', { command: preset.command });
        }
        run.then(({ status, result }) =>
            sendFrame(ws, { type: 'ack_up', id: upId, ok: status === 'acked', result }))
          .catch(e => sendFrame(ws, {
            type: 'ack_up', id: upId, ok: false, result: { error: e.message },
          }));
        return;
      }
      case 'clip': {
        // v1.2 (additive, device → hub): THIS device pushes its clipboard to
        // the fleet. v0.17.0 (Task 3.4): a clip may carry `image_b64`
        // (PNG/JPEG, 2 MB decoded cap) INSTEAD OF or ALONGSIDE text; the mime
        // is derived from the magic bytes. Text cap stays 64 KB. Oversized /
        // malformed payloads get an error frame, no crash.
        const text = typeof msg.text === 'string' ? msg.text : '';
        const hasText = text.length > 0;
        const hasImage = typeof msg.image_b64 === 'string' && msg.image_b64.length > 0;
        if (hasText && text.length > 65536) {
          return sendError(ws, 'bad_clip', 'clip text must be 1..65536 chars');
        }
        if (!hasText && !hasImage) {
          return sendError(ws, 'bad_clip', 'clip requires text:string of 1..65536 chars or image_b64:base64 PNG/JPEG');
        }
        let imageMime = null;
        if (hasImage) {
          const info = clipImageInfo(msg.image_b64);
          if (info.error) {
            const code = /too large/.test(info.error) ? 'clip_image_too_large' : 'bad_clip_image';
            return sendError(ws, code, info.error);
          }
          imageMime = info.mime;
        }
        const clipId = (typeof msg.id === 'string' && msg.id.length > 0) ? msg.id : randomUUID();
        db.prepare(`INSERT INTO clip_history
          (id, from_device, text, image_mime, image_b64, created_at) VALUES (?, ?, ?, ?, ?, ?)`)
          .run(clipId, deviceId, text, imageMime, hasImage ? msg.image_b64 : null, nowIso());
        // Task 2.3: prune keeps the 50 newest UNPINNED rows — pinned rows are
        // immune (a pinned clip survives every insert, indefinitely).
        db.prepare(`DELETE FROM clip_history WHERE pinned = 0 AND rowid NOT IN (
          SELECT rowid FROM clip_history WHERE pinned = 0
          ORDER BY created_at DESC, rowid DESC LIMIT 50)`).run();
        app.log.info(
          { from: deviceId, len: text.length, image: imageMime || undefined },
          'clip received — fanning out');
        const clipFrame = { type: 'clip', id: clipId, from: deviceId, text };
        if (hasImage) {
          clipFrame.image_mime = imageMime;
          clipFrame.image_b64 = msg.image_b64;
        }
        for (const [dev, sws] of sockets) {
          if (dev === deviceId) continue; // sender never gets its own clip back
          sendFrame(sws, clipFrame);      // sendFrame guards readyState
        }
        return;
      }
      case 'media_state': {
        // v0.17.0 (Task 3.4, additive, device → hub): THIS device's current
        // now-playing state. { app, title, artist, playing, ts } → kept as the
        // latest per device (memory only) and fanned out to every OTHER online
        // device as media_state { from, app, title, artist, playing, ts }.
        // GET /media serves the same snapshots. Bad payloads get an error
        // frame; the socket stays up.
        const appName = typeof msg.app === 'string' ? msg.app.trim() : '';
        const title = typeof msg.title === 'string' ? msg.title : '';
        const artist = typeof msg.artist === 'string' ? msg.artist : '';
        const playing = msg.playing === true;
        const ts = Number.isInteger(msg.ts) && msg.ts > 0 ? msg.ts : Date.now();
        if (!appName || appName.length > 64 || title.length > 256 || artist.length > 256) {
          return sendError(ws, 'bad_media_state',
            'media_state requires app:string 1..64, title<=256, artist<=256, playing:bool, ts:epoch-ms');
        }
        const state = { app: appName, title, artist, playing, ts };
        mediaState.set(deviceId, state);
        const mediaFrame = { type: 'media_state', from: deviceId, ...state };
        for (const [dev, sws] of sockets) {
          if (dev === deviceId) continue; // sender never gets its own state back
          sendFrame(sws, mediaFrame);
        }
        return;
      }
      case 'media_cmd': {
        // v0.17.0 (Task 3.4, additive, device → hub): transport control for a
        // target device's now-playing notification. { id?, target, action }
        // action ∈ play|pause|next|prev. Same cmd_acl source→target denial
        // matrix as cmd_up/input. The hub forwards media_cmd_evt to the target
        // (which fires the stored notification PendingIntent) and routes the
        // target's media_ack back to the sender.
        const mediaId = (typeof msg.id === 'string' && msg.id.length > 0 && msg.id.length <= 128)
          ? msg.id : randomUUID();
        const target = typeof msg.target === 'string' ? msg.target : '';
        const action = typeof msg.action === 'string' ? msg.action : '';
        if (!target || !MEDIA_ACTIONS.has(action)) {
          return sendError(ws, 'bad_media_cmd', 'media_cmd requires target:string and action play|pause|next|prev');
        }
        if (db.prepare('SELECT 1 FROM cmd_acl WHERE source_device = ? AND target_device = ? AND allowed = 0')
              .get(deviceId, target)) {
          app.log.warn({ from: deviceId, to: target, action }, 'media_cmd denied (cmd_acl)');
          return sendError(ws, 'media_denied', `target ${target} denied for ${deviceId} (cmd_acl)`);
        }
        const tws = sockets.get(target);
        if (!tws || tws.readyState !== WebSocket.OPEN) {
          return sendFrame(ws, { type: 'media_ack', id: mediaId, ok: false,
            error: `target ${target} offline` });
        }
        const stale = pendingMedia.get(mediaId);
        if (stale) clearTimeout(stale.timer);
        const timer = setTimeout(() => pendingMedia.delete(mediaId), 10_000);
        pendingMedia.set(mediaId, { from: deviceId, target, timer });
        sendFrame(tws, { type: 'media_cmd_evt', id: mediaId, from: deviceId, action });
        return;
      }
      case 'media_ack': {
        // v0.17.0: the TARGET device reports whether it fired the transport
        // PendingIntent; route the result back to the originating sender.
        const ackId = typeof msg.id === 'string' ? msg.id : '';
        const p = pendingMedia.get(ackId);
        if (!p || p.target !== deviceId) {
          return sendError(ws, 'unknown_media_ack', 'media_ack does not match a pending media_cmd');
        }
        clearTimeout(p.timer);
        pendingMedia.delete(ackId);
        const sws = sockets.get(p.from);
        if (sws && sws.readyState === WebSocket.OPEN) {
          const ack = { type: 'media_ack', id: ackId, ok: msg.ok === true };
          if (typeof msg.error === 'string' && msg.error.length <= 200) ack.error = msg.error;
          sendFrame(sws, ack);
        }
        return;
      }
      case 'notify_evt': {
        // v1.8 (Task 3.1, additive, device → hub): THIS device mirrors one of
        // its notifications. { type, id?, app, title, text, ts } → stored
        // (200 newest kept) and fanned out to every OTHER online device as
        // notify_evt { from, app, title, text, ts }. Bad payloads get an
        // error frame; the connection stays up (same as clip).
        const appName = typeof msg.app === 'string' ? msg.app.trim() : '';
        const title = typeof msg.title === 'string' ? msg.title : '';
        const text = typeof msg.text === 'string' ? msg.text : '';
        const ts = Number.isInteger(msg.ts) && msg.ts > 0 ? msg.ts : Date.now();
        if (!appName || appName.length > 64 || title.length > 512 || text.length > 4096) {
          return sendError(ws, 'bad_notify_evt',
            'notify_evt requires app:string 1..64, title<=512, text<=4096, ts:epoch-ms');
        }
        const notifId = (typeof msg.id === 'string' && msg.id.length > 0 && msg.id.length <= 128)
          ? msg.id : randomUUID();
        db.prepare(`INSERT OR REPLACE INTO notifications
          (id, from_device, app, title, text, ts, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)`)
          .run(notifId, deviceId, appName, title, text, ts, nowIso());
        // Prune keeps the 200 newest by source ts (rowid breaks ties).
        db.prepare(`DELETE FROM notifications WHERE rowid NOT IN (
          SELECT rowid FROM notifications ORDER BY ts DESC, rowid DESC LIMIT 200)`).run();
        app.log.info({ from: deviceId, app: appName, ts }, 'notify_evt received — fanning out');
        const notifyFrame = { type: 'notify_evt', from: deviceId, app: appName, title, text, ts };
        for (const [dev, sws] of sockets) {
          if (dev === deviceId) continue; // sender never gets its own notification back
          sendFrame(sws, notifyFrame);    // sendFrame guards readyState
        }
        return;
      }
      case 'input': {
        // v1.9 (Task 3.2, additive, device → hub): relay ONE pointer/key
        // event to a target device. { type, id, target, kind, ...fields } →
        // ACL check (same cmd_acl source→target matrix) → target socket gets
        // `input_evt { id, from, kind, ... }` → target replies `input_ack
        // { id, ok }` → relayed back to THIS sender. Validation errors get an
        // error frame; the socket stays up.
        const inputId = (typeof msg.id === 'string' && msg.id.length > 0 && msg.id.length <= 128)
          ? msg.id : randomUUID();
        const target = typeof msg.target === 'string' ? msg.target : '';
        if (!target) return sendError(ws, 'bad_input', 'input requires target:string');
        const payloadErr = inputPayloadError(msg);
        if (payloadErr) return sendError(ws, 'bad_input', payloadErr);
        if (db.prepare('SELECT 1 FROM cmd_acl WHERE source_device = ? AND target_device = ? AND allowed = 0')
              .get(deviceId, target)) {
          app.log.warn({ from: deviceId, to: target, kind: msg.kind }, 'input denied (cmd_acl)');
          return sendError(ws, 'input_denied', `target ${target} denied for ${deviceId} (cmd_acl)`);
        }
        // v1.12 (Task 3.5): a target must advertise a remote-input backend —
        // desktop Rust `input` (xdotool/xtest) or Android `input_sink`
        // (accessibility gestures). No cap → refuse before touching the target.
        if (!deviceHasCap(target, ['input', 'input_sink'])) {
          app.log.warn({ from: deviceId, to: target, kind: msg.kind }, 'input refused (no input cap)');
          return sendError(ws, 'input_no_cap',
            `target ${target} does not advertise input or input_sink`);
        }
        const tws = sockets.get(target);
        if (!tws || tws.readyState !== WebSocket.OPEN) {
          return sendFrame(ws, { type: 'input_ack', id: inputId, ok: false,
            error: `target ${target} offline` });
        }
        // One pending relay per frame id; a stale entry for the same id is
        // replaced. 10 s is plenty for a local injection ack.
        const stale = pendingInput.get(inputId);
        if (stale) clearTimeout(stale.timer);
        const timer = setTimeout(() => pendingInput.delete(inputId), 10_000);
        pendingInput.set(inputId, { from: deviceId, target, timer });
        sendFrame(tws, { ...msg, type: 'input_evt', id: inputId, from: deviceId });
        return;
      }
      case 'input_ack': {
        // v1.9: the TARGET device reports the injection result for an
        // input_evt it just applied; route it back to the originating sender.
        const ackId = typeof msg.id === 'string' ? msg.id : '';
        const p = pendingInput.get(ackId);
        if (!p || p.target !== deviceId) {
          return sendError(ws, 'unknown_input_ack', 'input_ack does not match a pending input');
        }
        clearTimeout(p.timer);
        pendingInput.delete(ackId);
        const sws = sockets.get(p.from);
        if (sws && sws.readyState === WebSocket.OPEN) {
          const ack = { type: 'input_ack', id: ackId, ok: msg.ok === true };
          if (typeof msg.error === 'string' && msg.error.length <= 200) ack.error = msg.error;
          sendFrame(sws, ack);
        }
        return;
      }
      case 'screen_sub': {
        // v1.10 (Task 3.3, additive, device → hub): subscribe THIS socket to
        // the target device's screen frames. { type, target }.
        // Same cmd_acl source→target denial matrix as cmd_up/input. The target
        // gets `screen_watch {on:true}` when the FIRST subscriber arrives.
        const target = typeof msg.target === 'string' ? msg.target : '';
        if (!target) return sendError(ws, 'bad_screen', 'screen_sub requires target:string');
        if (db.prepare('SELECT 1 FROM cmd_acl WHERE source_device = ? AND target_device = ? AND allowed = 0')
              .get(deviceId, target)) {
          app.log.warn({ from: deviceId, to: target }, 'screen_sub denied (cmd_acl)');
          return sendError(ws, 'screen_denied', `target ${target} denied for ${deviceId} (cmd_acl)`);
        }
        // v1.12 (Task 3.5): screen sources are desktop Rust `screen` OR
        // Android MediaProjection `screen_src`. No cap → refuse (a target
        // that cannot capture must never be asked to start a watch).
        if (!deviceHasCap(target, ['screen', 'screen_src'])) {
          app.log.warn({ from: deviceId, to: target }, 'screen_sub refused (no screen cap)');
          return sendError(ws, 'screen_no_cap',
            `target ${target} does not advertise screen or screen_src`);
        }
        const tws = sockets.get(target);
        if (!tws || tws.readyState !== WebSocket.OPEN) {
          return sendError(ws, 'screen_target_offline', `target ${target} offline`);
        }
        let subs = screenSubs.get(target);
        if (!subs) { subs = new Map(); screenSubs.set(target, subs); }
        if (!subs.has(deviceId)) {
          subs.set(deviceId, { ws, latest: null, sending: false });
          if (subs.size === 1) sendFrame(tws, { type: 'screen_watch', on: true });
          app.log.info({ from: deviceId, to: target, subscribers: subs.size }, 'screen_sub');
        }
        return;
      }
      case 'screen_unsub': {
        // v1.10: stop receiving the target's frames. The LAST subscriber
        // leaving sends `screen_watch {on:false}` to the target (idle: no
        // capture at all).
        const target = typeof msg.target === 'string' ? msg.target : '';
        if (!target) return sendError(ws, 'bad_screen', 'screen_unsub requires target:string');
        if (screenUnsub(target, deviceId)) {
          app.log.info({ from: deviceId, to: target }, 'screen_unsub — last subscriber left, watch off');
        }
        return;
      }
      case 'screen_frame': {
        // v1.10 (Task 3.3, additive, target → hub → subscribers): ONE captured
        // JPEG frame. { jpeg: base64, w, h, ts }. Never stored — relayed to the
        // current subscribers with drop-oldest (newest frame only). Validation
        // failures get an error frame and the socket stays up.
        const jpeg = msg.jpeg;
        if (typeof jpeg !== 'string' || jpeg.length === 0) {
          return sendError(ws, 'bad_screen_frame', 'screen_frame requires jpeg:base64 string');
        }
        if (jpeg.length > SCREEN_MAX_B64) {
          return sendError(ws, 'screen_frame_too_large',
            `screen_frame jpeg ${jpeg.length} chars > cap ${SCREEN_MAX_B64}`);
        }
        const w = msg.w, h = msg.h;
        if (!Number.isInteger(w) || !Number.isInteger(h) || w < 1 || h < 1 || w > 16384 || h > 16384) {
          return sendError(ws, 'bad_screen_frame', 'screen_frame requires w:int, h:int (1..16384)');
        }
        const subs = screenSubs.get(deviceId);
        if (!subs || subs.size === 0) return; // nobody watching — drop silently
        const ts = Number.isInteger(msg.ts) && msg.ts > 0 ? msg.ts : Date.now();
        const frame = JSON.stringify({ type: 'screen_frame', from: deviceId, jpeg, w, h, ts });
        for (const sub of subs.values()) screenPush(sub, frame);
        return;
      }
      case 'approval_resp': {
        // v1.14 (Task 3.8): a phone answered an approval request.
        const id = typeof msg.id === 'string' ? msg.id : '';
        if (!id) return sendError(ws, 'bad_approval', 'approval_resp requires id:string');
        if (!APPROVAL_DECISIONS.has(msg.decision)) {
          return sendError(ws, 'bad_approval',
            "decision must be 'allow', 'deny' or 'always'");
        }
        const r = resolveApproval(id, msg.decision);
        if (r.error === 'unknown_approval') {
          return sendError(ws, 'unknown_approval', `unknown approval: ${id}`);
        }
        if (r.error === 'already_decided') {
          return sendError(ws, 'already_decided', `approval ${id} was already decided`);
        }
        return;
      }
      case 'hb_ok': // reserved: server → client heartbeat ack, ignore from clients
        return;
      default:
        return sendError(ws, 'bad_type', `unknown frame type: ${msg.type}`);
    }
  });

  ws.on('close', () => {
    clearTimeout(helloTimer);
    // v1.10: a closed socket is dropped as a screen SUBSCRIBER everywhere
    // (even when it was superseded — the new socket already took over its
    // record, so screenForgetSocket leaves it alone in that case).
    if (deviceId !== null) screenForgetSocket(deviceId, ws);
    if (deviceId !== null && sockets.get(deviceId) === ws) {
      sockets.delete(deviceId);
      failPendingFor(deviceId);
      failPendingInputFor(deviceId);
      failPendingMediaFor(deviceId);
      // v0.17.0: now-playing is ephemeral — a device that is gone is not
      // playing anything. Drop its snapshot so GET /media stays truthful.
      mediaState.delete(deviceId);
      // v1.10: as a TARGET, this socket can no longer stream. Subscribers are
      // told (error frame) but KEPT: if the device reconnects, the hello path
      // re-arms `screen_watch {on:true}` for them. A subscriber that leaves
      // explicitly (screen_unsub / socket close) is removed as usual.
      const screenSubsForDevice = screenSubs.get(deviceId);
      if (screenSubsForDevice) {
        for (const sub of screenSubsForDevice.values()) {
          sub.latest = null;
          if (sub.ws.readyState === WebSocket.OPEN) {
            sendFrame(sub.ws, { type: 'error', code: 'screen_target_offline',
              message: `target ${deviceId} offline` });
          }
        }
      }
      app.log.info({ device: deviceId }, 'device socket closed');
      // NOTE: `online` flag is intentionally NOT cleared here — liveness is
      // hb-based (docs/PROTOCOL.md). The 90 s sweeper owns the offline transition.
    }
  });
  ws.on('error', err => app.log.warn({ err: err.message }, 'ws error'));
}

app.server.on('upgrade', (req, socket, head) => {
  const fail = (code, text) => {
    socket.write(`HTTP/1.1 ${code} ${text}\r\nConnection: close\r\n\r\n`);
    socket.destroy();
  };
  if (req.url !== '/ws') return fail(404, 'Not Found');
  const cert = verifyCert(req); // same hook as REST — device identity via CN
  if (cert.error) {
    app.log.warn({ url: req.url, error: cert.error }, 'ws upgrade rejected');
    return fail(401, 'Unauthorized');
  }
  // Path visibility for the cutover audit (proxy_cert vs legacy_header).
  app.log.info({ device: cert.device, auth: cert.authPath }, 'ws upgrade auth');
  wss.handleUpgrade(req, socket, head, ws => onConnection(ws, cert.device));
});

// Offline sweeper: no hb for OFFLINE_AFTER → offline. 15 s tick.
setInterval(() => {
  const now = Date.now();
  for (const [id, s] of devState) {
    if (now - s.lastSeen <= OFFLINE_AFTER) continue;
    const ws = sockets.get(id);
    if (ws) closeWith(ws, 1000, 'heartbeat timeout'); // close handler cleans the map
    else devState.delete(id);
    failPendingFor(id);
    db.prepare('UPDATE devices SET online = 0 WHERE id = ?').run(id);
    app.log.info({ device: id }, 'device marked offline (no heartbeat)');
  }
}, SWEEPER_EVERY).unref();

// --- WireGuard reachability prober (Task 1.3) ------------------------------
// Separate TRANSPORT check: ICMP one ping per wg_ip every PROBE_EVERY.
// Never touches `online` — that stays the WS-heartbeat liveness signal.
// Devices with wg_ip = NULL (huawei/samsung today) are skipped entirely and
// keep wg_reachable = NULL (meaning "not probeable", distinct from 0 = dead).
const PROBE_EVERY      = 30_000; // ms
const PROBE_CONCURRENCY = 3;      // max simultaneous ping processes

function pingOnce(ip) {
  return new Promise(resolve => {
    // -c1 one packet, -W2 2 s reply timeout; exit 0 = reachable
    execFile('ping', ['-c1', '-W2', ip], { timeout: 5_000 }, (err) =>
      resolve(!err || err.code === 0));
  });
}

async function probeTick() {
  const targets = db.prepare(
    "SELECT id, wg_ip FROM devices WHERE wg_ip IS NOT NULL AND wg_ip != ''").all();
  const results = new Map();
  let cursor = 0;
  async function worker() {
    while (cursor < targets.length) {
      const t = targets[cursor++];
      results.set(t.id, (await pingOnce(t.wg_ip)) ? 1 : 0);
    }
  }
  await Promise.all(
    Array.from({ length: Math.min(PROBE_CONCURRENCY, targets.length) }, worker));
  const ts = nowIso();
  const upd = db.prepare('UPDATE devices SET wg_reachable = ?, last_probe = ? WHERE id = ?');
  const tx = db.transaction(() => {
    for (const [id, ok] of results) upd.run(ok, ts, id);
  });
  tx();
  app.log.info({ probes: [...results] }, 'wg probe tick');
}

setInterval(() => probeTick().catch(e => app.log.warn({ err: e.message }, 'probe tick failed')),
  PROBE_EVERY).unref();
// First tick shortly after boot so /health/net has real data almost immediately.
setTimeout(() => probeTick().catch(e => app.log.warn({ err: e.message }, 'probe tick failed')),
  2_000).unref();

app.get('/health', async () => ({ ok: true }));

// Task 1.7 diagnostic: which auth path served THIS request — proxy_cert
// (Caddy-verified mTLS), legacy_header (transition mode, spoofable) or bearer.
app.get('/health/auth', { preHandler: deviceAuth }, async (req) => ({
  ok: true,
  device: req.device,
  auth_path: req.authPath,
  cn: req.authCn ?? null,
}));

// Network health summary (Task 1.3): online = WS heartbeat liveness,
// reachable = ICMP probe of wg_ip. `probeable` = devices that carry a wg_ip
// (huawei/samsung sit at NULL and are excluded from probing by design).
app.get('/health/net', async () => {
  const rows = db.prepare('SELECT online, wg_reachable, wg_ip FROM devices').all();
  return {
    total: rows.length,
    online: rows.filter(r => r.online === 1).length,
    reachable: rows.filter(r => r.wg_reachable === 1).length,
    probeable: rows.filter(r => r.wg_ip).length,
  };
});

// --- Task 1.5: QR device onboarding ----------------------------------------
// WireGuard-style: the hub generates ALL material (client cert signed by the
// Mastermind CA + WG peer created in wg-easy) and encodes one bundle for the
// QR. The bundle NEVER flows through an HTTP endpoint — it is returned IN the
// POST /enroll response to the authorizing device and displayed as a QR
// locally. Single-use (first cert auth flips used_at), 15-minute window,
// revocable. Unused enrollments (expired or revoked) get their wg peer and
// device row removed so the never-claimed cert stops authenticating.
const ENROLL_TTL_MS = 15 * 60 * 1000;
const WGE_API = process.env.WGE_API || 'http://127.0.0.1:51821';
const QR_PREFIX = 'MM1.';   // bundle detection for the paste fallback
const HUB_WS_URL = 'wss://mind.kranium.me/ws';

function execFileP(cmd, args) {
  return new Promise((resolve, reject) => {
    execFile(cmd, args, (err, stdout, stderr) =>
      err ? reject(Object.assign(err, { stderr })) : resolve(stdout));
  });
}

// wg-easy v14 runs with NO password env here — its REST API is iptables-locked
// to loopback + docker bridges (WG_POST_UP in ~/homelab/wg-easy/compose.yaml),
// which is exactly the hub's vantage point. This IS the credential decision
// recorded in the changelog: auto-create via the open loopback API, no manual
// peer step for leo.
// Task 2.3: `address` is optional — carried in the create body so a caller can
// request a specific tunnel IP (wg-easy ignores it if unsupported) and the
// ACTUAL assigned address is what the response reports.
async function wgCreatePeer(name, address) {
  const createBody = address ? { name, address } : { name };
  const post = await fetch(`${WGE_API}/api/wireguard/client`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(createBody),
  });
  if (!post.ok) throw new Error(`wg-easy create failed: HTTP ${post.status}`);
  const list = await (await fetch(`${WGE_API}/api/wireguard/client`)).json();
  const client = list
    .filter(c => c.name === name)
    .sort((a, b) => String(b.createdAt).localeCompare(String(a.createdAt)))[0];
  if (!client) throw new Error('wg-easy client not found after create');
  const conf = await (await fetch(
    `${WGE_API}/api/wireguard/client/${client.id}/configuration`)).text();
  const field = k => {
    const m = new RegExp(`^${k}\\s*=\\s*(.+)$`, 'm').exec(conf);
    return m ? m[1].trim() : null;
  };
  return {
    id: client.id,
    pubkey: client.publicKey,
    address: field('Address'),
    priv: field('PrivateKey'),
    psk: field('PresharedKey'),
    dns: field('DNS'),
    endpoint: field('Endpoint'),
    allowed: field('AllowedIPs'),
  };
}

async function wgDeletePeer(peerId) {
  if (!peerId) return;
  try {
    const res = await fetch(`${WGE_API}/api/wireguard/client/${peerId}`, { method: 'DELETE' });
    if (!res.ok) app.log.warn({ peerId, status: res.status }, 'wg-easy peer delete failed');
  } catch (e) {
    app.log.warn({ err: e.message, peerId }, 'wg-easy peer delete failed');
  }
}

// ECDSA P-256 leaf, CN = device id, signed by the Mastermind CA (5y,
// clientAuth EKU) — same shape as the pre-provisioned pki/*.crt leaves.
async function issueDeviceCert(deviceId, tmpDir) {
  const ext = join(tmpDir, 'ext.cnf');
  writeFileSync(ext,
    'basicConstraints=CA:FALSE\nkeyUsage=digitalSignature\nextendedKeyUsage=clientAuth\n');
  const keyP = join(tmpDir, 'key.pem');
  const csrP = join(tmpDir, 'csr.pem');
  const crtP = join(tmpDir, 'crt.pem');
  await execFileP('openssl', ['genpkey', '-algorithm', 'EC',
    '-pkeyopt', 'ec_paramgen_curve:P-256', '-out', keyP]);
  await execFileP('openssl', ['req', '-new', '-key', keyP,
    '-subj', `/CN=${deviceId}`, '-out', csrP]);
  await execFileP('openssl', ['x509', '-req', '-in', csrP,
    '-CA', join(ROOT, 'pki', 'ca.crt'), '-CAkey', join(ROOT, 'pki', 'ca.key'),
    '-days', '1825', '-set_serial', '0x' + randomBytes(16).toString('hex'),
    '-extfile', ext, '-out', crtP]);
  return { cert: readFileSync(crtP, 'utf8'), key: readFileSync(keyP, 'utf8') };
}

// QR payload: prefix + base64url(deflate-raw(compact JSON)).
function encodeBundle(bundle) {
  return QR_PREFIX + zlib.deflateRawSync(Buffer.from(JSON.stringify(bundle))).toString('base64url');
}

// Teardown for an enrollment that was never claimed: kill the wg peer and the
// device row (the never-claimed cert must stop authenticating), keep the
// enrollment row as audit.
function killEnrollment(row, reason) {
  if (!row.used_at) {
    wgDeletePeer(row.wg_peer_id);
    db.prepare('DELETE FROM devices WHERE id = ?').run(row.device_id);
  }
  db.prepare('UPDATE enrollments SET revoked = 1 WHERE id = ?').run(row.id);
  app.log.info({ enrollment: row.id, device: row.device_id, reason }, 'enrollment killed');
}

function markEnrollmentUsed(deviceId) {
  const row = db.prepare(
    'SELECT id FROM enrollments WHERE device_id = ? AND used_at IS NULL AND revoked = 0'
  ).get(deviceId);
  if (!row) return;
  db.prepare('UPDATE enrollments SET used_at = ? WHERE id = ?').run(nowIso(), row.id);
  app.log.info({ enrollment: row.id, device: deviceId }, 'enrollment used (first cert auth)');
}

// Expire sweep: unused + past the window → same teardown as a revoke.
setInterval(() => {
  for (const r of db.prepare(
    'SELECT * FROM enrollments WHERE revoked = 0 AND used_at IS NULL AND expires < ?'
  ).all(nowIso())) {
    killEnrollment(r, 'expired unused');
  }
}, 60_000).unref();

// Task 2.0a: enrollment authority is THE gated privilege — only can_enroll=1
// devices may mint or revoke certificates (a stolen phone without the flag
// cannot enroll itself into the fleet). Bearer/webhook callers are rejected
// here too: enrollment is a device action, never a webhook action.
const requireEnroller = async (request, reply) => {
  if (request.device === '_webhook' || !canEnroll(request.device)) {
    return reply.code(403).send({ error: 'enrollment requires can_enroll device' });
  }
};

app.post('/enroll', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { deviceId } = req.body || {};
  if (typeof deviceId !== 'string' || !/^[A-Za-z0-9_-]{2,32}$/.test(deviceId)) {
    return reply.code(400).send({ error: 'deviceId must match [A-Za-z0-9_-]{2,32}' });
  }
  if (db.prepare('SELECT id FROM devices WHERE id = ?').get(deviceId)) {
    return reply.code(409).send({ error: `device ${deviceId} already exists` });
  }
  // A fresh enroll supersedes any live enrollment for the same device id.
  for (const old of db.prepare(
    'SELECT * FROM enrollments WHERE device_id = ? AND revoked = 0 AND used_at IS NULL'
  ).all(deviceId)) {
    killEnrollment(old, 'superseded');
  }

  let wg = null;
  const tmpDir = mkdtempSync(join(ROOT, 'data', 'enroll-'));
  try {
    wg = await wgCreatePeer(`mm-${deviceId}`);
    const { cert, key } = await issueDeviceCert(deviceId, tmpDir);
    const bundle = {
      v: 1,
      hub: HUB_WS_URL,
      device: deviceId,
      cert,
      key,
      ca: readFileSync(join(ROOT, 'pki', 'ca.crt'), 'utf8'),
      wg: {
        priv: wg.priv,
        pub: wg.pubkey,
        addr: wg.address,
        dns: wg.dns,
        endpoint: wg.endpoint,
        allowed: wg.allowed,
        psk: wg.psk,
      },
    };
    const id = randomUUID();
    const created = new Date();
    const expires = new Date(created.getTime() + ENROLL_TTL_MS).toISOString();
    db.prepare(`INSERT INTO enrollments
      (id, device_id, wg_peer_id, wg_pubkey, wg_address, created, expires)
      VALUES (?, ?, ?, ?, ?, ?, ?)`)
      .run(id, deviceId, wg.id, wg.pubkey, wg.address, created.toISOString(), expires);
    db.prepare(`INSERT INTO devices
      (id, wg_ip, role, kind, vpn_enrolled, cert_cn, online)
      VALUES (?, ?, 'phone', 'phone', 1, ?, 0)`)
      .run(deviceId, (wg.address || '').split('/')[0] || null, deviceId);
    const qr = encodeBundle(bundle);
    app.log.info({ by: req.device, device: deviceId, enrollment: id, qr_chars: qr.length },
      'enrollment issued');
    return reply.code(201).send({ id, device: deviceId, expires, qr, qr_chars: qr.length });
  } catch (e) {
    if (wg) await wgDeletePeer(wg.id); // no half-issued enrollments
    app.log.error({ err: e.message, stderr: e.stderr }, 'enroll failed');
    return reply.code(502).send({ error: `enroll failed: ${e.message}` });
  } finally {
    rmSync(tmpDir, { recursive: true, force: true });
  }
});

app.get('/enroll/:id/status', { preHandler: deviceAuth }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM enrollments WHERE id = ?').get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown enrollment' });
  return {
    id: row.id,
    device: row.device_id,
    used: row.used_at != null,
    used_at: row.used_at ?? null,
    revoked: row.revoked === 1,
    expired: Date.parse(row.expires) < Date.now(),
    expires: row.expires,
  };
});

app.post('/enroll/:id/revoke', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM enrollments WHERE id = ?').get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown enrollment' });
  if (row.revoked) return { ok: true, already_revoked: true };
  killEnrollment(row, `revoked by ${req.device}`);
  return { ok: true };
});

// --- Task 2.3 (v0.12.0): WG peer management (can_enroll gated) ----------------
// A read/control surface over the SAME wg-easy loopback API enroll already
// uses. GET never returns key material (publicKey is public; the private key
// and PSK exist only in the POST response, which returns a NEW peer's config
// for the caller to relay — the same material /enroll hands to a QR bundle).
// DELETE refuses any peer whose address belongs to an INVENTORY device
// (devices.wg_ip) or the reserved hub address 10.8.0.1 — only orphan/legacy
// peers are removable.

// Inventory wg IPs + the reserved server address, as bare IPs.
function guardedWgAddrs() {
  const addrs = new Set(['10.8.0.1']);
  for (const r of db.prepare(
    "SELECT id, wg_ip FROM devices WHERE wg_ip IS NOT NULL AND wg_ip != ''").all()) {
    addrs.add(String(r.wg_ip).split('/')[0]);
  }
  return addrs;
}

app.get('/wg/peers', { preHandler: [deviceAuth, requireEnroller] }, async () => {
  const guarded = guardedWgAddrs();
  const peers = (await (await fetch(`${WGE_API}/api/wireguard/client`)).json())
    .map(c => {
      const addr = c.address ? String(c.address).split('/')[0] : null;
      return {
        id: c.id,
        name: c.name,
        address: addr,
        enabled: c.enabled === true,
        lastHandshake: c.latestHandshakeAt ?? null,
        publicKey: c.publicKey ?? null,
        // Address NOT in the inventory/reserved set → an orphan/legacy peer.
        removable: addr != null && !guarded.has(addr),
      };
    });
  return { peers };
});

app.delete('/wg/peers/:id', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const list = await (await fetch(`${WGE_API}/api/wireguard/client`)).json();
  const peer = list.find(p => String(p.id) === req.params.id);
  if (!peer) return reply.code(404).send({ error: 'unknown peer' });
  const addr = peer.address ? String(peer.address).split('/')[0] : null;
  if (addr) {
    const owner = db.prepare('SELECT id FROM devices WHERE wg_ip = ? OR wg_ip = ?')
      .get(addr, `${addr}/32`);
    if (owner) {
      return reply.code(403).send(
        { error: `peer ${addr} belongs to inventory device '${owner.id}' — not removable here` });
    }
    if (addr === '10.8.0.1') {
      return reply.code(403).send({ error: `peer ${addr} is the reserved hub address` });
    }
  }
  const res = await fetch(`${WGE_API}/api/wireguard/client/${peer.id}`, { method: 'DELETE' });
  if (!res.ok) return reply.code(502).send({ error: `wg-easy delete failed: HTTP ${res.status}` });
  app.log.info({ by: req.device, peer: peer.id, name: peer.name, address: addr }, 'wg peer deleted');
  return { ok: true, id: peer.id, name: peer.name, address: addr };
});

app.post('/wg/peers', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { name, address } = req.body || {};
  if (typeof name !== 'string' || !/^[A-Za-z0-9_-]{2,32}$/.test(name)) {
    return reply.code(400).send({ error: 'name must match [A-Za-z0-9_-]{2,32}' });
  }
  if (address !== undefined && typeof address !== 'string') {
    return reply.code(400).send({ error: 'address must be a string' });
  }
  try {
    const cfg = await wgCreatePeer(name, address);
    app.log.info({ by: req.device, name, address: cfg.address }, 'wg peer created');
    return reply.code(201).send({ ok: true, peer: cfg });
  } catch (e) {
    app.log.error({ err: e.message }, 'wg peer create failed');
    return reply.code(502).send({ error: `wg peer create failed: ${e.message}` });
  }
});

// --- Task 2.3 (v0.12.0): clip history API -------------------------------------
// The clip_history table (Task 1.8) is now user-facing: 50 newest, pinned
// first, with pin/unpin/delete. Every device sees the shared history (device
// auth only — no can_enroll gate; it is the fleet's clipboard, not trust data).

app.get('/clips', { preHandler: deviceAuth }, async () => ({
  clips: db.prepare(
    `SELECT id, from_device, text, image_mime, image_b64, pinned, created_at FROM clip_history
     ORDER BY pinned DESC, created_at DESC, rowid DESC LIMIT 50`)
    .all().map(r => ({
      ...r,
      image_mime: r.image_mime || null,
      image_b64: r.image_b64 || null,
      pinned: r.pinned === 1,
    })),
}));

// --- Task 3.4 (v0.17.0): media now-playing REST -----------------------------
// Latest media_state per device (in-memory, like the WS fan-out). Device auth
// only — fleet data, no can_enroll gate. `online` reflects the live socket.
app.get('/media', { preHandler: deviceAuth }, async () => ({
  media: [...mediaState.entries()].map(([dev, m]) => ({
    from_device: dev, ...m, online: sockets.has(dev),
  })),
}));

function setClipPinned(id, pinned) {
  const row = db.prepare('SELECT id FROM clip_history WHERE id = ?').get(id);
  if (!row) return null;
  db.prepare('UPDATE clip_history SET pinned = ? WHERE id = ?').run(pinned ? 1 : 0, id);
  return { ok: true, id, pinned };
}

app.post('/clips/:id/pin', { preHandler: deviceAuth }, async (req, reply) => {
  const res = setClipPinned(req.params.id, true);
  if (!res) return reply.code(404).send({ error: 'unknown clip' });
  app.log.info({ by: req.device, clip: req.params.id }, 'clip pinned');
  return res;
});

app.post('/clips/:id/unpin', { preHandler: deviceAuth }, async (req, reply) => {
  const res = setClipPinned(req.params.id, false);
  if (!res) return reply.code(404).send({ error: 'unknown clip' });
  app.log.info({ by: req.device, clip: req.params.id }, 'clip unpinned');
  return res;
});

app.delete('/clips/:id', { preHandler: deviceAuth }, async (req, reply) => {
  const row = db.prepare('SELECT id FROM clip_history WHERE id = ?').get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown clip' });
  db.prepare('DELETE FROM clip_history WHERE id = ?').run(req.params.id);
  app.log.info({ by: req.device, clip: req.params.id }, 'clip deleted');
  return { ok: true, id: req.params.id };
});

// --- Task 3.1 (v0.14.0): notification mirror REST ----------------------------
// The fleet's recent notifications (mirrored from phones). Device auth only —
// no can_enroll gate, it is fleet data like clip history.
app.get('/notifications', { preHandler: deviceAuth }, async () => ({
  notifications: db.prepare(
    `SELECT id, from_device, app, title, text, ts FROM notifications
     ORDER BY ts DESC, rowid DESC LIMIT 100`).all(),
}));

// --- Task 3.0 (v0.13.0): actions catalog REST --------------------------------
// GET is any-device (every client renders the catalog); ALL writes require
// can_enroll (the same enroller gate as /trust and /shares). Validation is
// strict: kind ∈ shell|phone, target must exist, shell needs a command +
// run_mode, phone needs a supported native type + object params. The id is a
// slug derived from the label (unique suffix on collision).

app.get('/actions', { preHandler: deviceAuth }, async () => ({
  actions: listActions.all().map(actionRow),
}));

app.post('/actions', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const b = req.body || {};
  const label = typeof b.label === 'string' ? b.label.trim() : '';
  if (!label || label.length > 80) {
    return reply.code(400).send({ error: 'label must be a string (1..80 chars)' });
  }
  if (b.kind !== 'shell' && b.kind !== 'phone') {
    return reply.code(400).send({ error: "kind must be 'shell' or 'phone'" });
  }
  if (typeof b.target !== 'string' || !db.prepare('SELECT 1 FROM devices WHERE id = ?').get(b.target)) {
    return reply.code(400).send({ error: `unknown target: ${String(b.target)}` });
  }
  const specErr = validateActionSpec(b.kind, b.spec);
  if (specErr) return reply.code(400).send({ error: specErr });
  const spec = normalizeActionSpec(b.kind, b.spec);
  const destructive = b.destructive === true ? 1 : 0;
  const enabled = b.enabled === false ? 0 : 1;
  // Unique slug: base, then base-2 … base-99.
  const base = slugifyActionId(label) || 'action';
  let id = base;
  for (let n = 2; getActionStmt.get(id) && n < 100; n++) id = `${base}-${n}`;
  if (getActionStmt.get(id)) {
    return reply.code(409).send({ error: `could not allocate a unique id for '${label}'` });
  }
  db.prepare(`INSERT INTO actions
    (id, label, kind, target, spec, destructive, enabled, created_by, created_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`)
    .run(id, label, b.kind, b.target, JSON.stringify(spec), destructive, enabled,
      req.device, nowIso());
  app.log.info({ by: req.device, action: id, kind: b.kind, target: b.target }, 'action created');
  return reply.code(201).send({ ok: true, action: actionRow(getActionStmt.get(id)) });
});

app.patch('/actions/:id', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const row = getActionStmt.get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown action' });
  const b = req.body || {};
  const label = b.label !== undefined
    ? (typeof b.label === 'string' ? b.label.trim() : '')
    : row.label;
  if (!label || label.length > 80) {
    return reply.code(400).send({ error: 'label must be a string (1..80 chars)' });
  }
  const kind = b.kind !== undefined ? b.kind : row.kind;
  if (kind !== 'shell' && kind !== 'phone') {
    return reply.code(400).send({ error: "kind must be 'shell' or 'phone'" });
  }
  const target = b.target !== undefined ? b.target : row.target;
  if (typeof target !== 'string' || !db.prepare('SELECT 1 FROM devices WHERE id = ?').get(target)) {
    return reply.code(400).send({ error: `unknown target: ${String(target)}` });
  }
  let specIn;
  if (b.spec !== undefined) specIn = b.spec;
  else { try { specIn = JSON.parse(row.spec || '{}'); } catch { specIn = {}; } }
  const specErr = validateActionSpec(kind, specIn);
  if (specErr) return reply.code(400).send({ error: specErr });
  const spec = normalizeActionSpec(kind, specIn);
  const destructive = b.destructive !== undefined
    ? (b.destructive === true ? 1 : 0) : row.destructive;
  const enabled = b.enabled !== undefined
    ? (b.enabled === false ? 0 : 1) : row.enabled;
  db.prepare(`UPDATE actions SET label = ?, kind = ?, target = ?, spec = ?,
              destructive = ?, enabled = ? WHERE id = ?`)
    .run(label, kind, target, JSON.stringify(spec), destructive, enabled, req.params.id);
  app.log.info({ by: req.device, action: req.params.id }, 'action updated');
  return { ok: true, action: actionRow(getActionStmt.get(req.params.id)) };
});

app.delete('/actions/:id', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const row = getActionStmt.get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown action' });
  db.prepare('DELETE FROM actions WHERE id = ?').run(req.params.id);
  app.log.info({ by: req.device, action: req.params.id }, 'action deleted');
  return { ok: true, id: req.params.id };
});

// --- Task 3.6 (v0.19.0): control-panel widgets -------------------------------
// Layout rows live in the `widgets` table (migration 013); the payloads are
// computed here, hub-side, on demand and cached ~5s. GET is any-device; ALL
// writes require can_enroll (same gate as /actions and /trust). The type must
// be in the registry, size ∈ sm|md|wide, config must be a JSON object.
function widgetRow(r) {
  let config = {};
  try { config = JSON.parse(r.config || '{}'); } catch { config = {}; }
  return {
    id: r.id, type: r.type, title: r.title, config,
    page: r.page, position: r.position, size: r.size,
    enabled: r.enabled === 1, created_at: r.created_at,
  };
}
const listWidgets = db.prepare('SELECT * FROM widgets ORDER BY page, position, id');
const getWidgetStmt = db.prepare('SELECT * FROM widgets WHERE id = ?');
const isPlainObject = v => typeof v === 'object' && v !== null && !Array.isArray(v);

function providerActions() {
  return listActions.all().filter(a => a.enabled === 1)
    .map(a => ({ id: a.id, label: a.label, kind: a.kind, target: a.target,
      destructive: a.destructive === 1 }));
}

function providerFleet() {
  return db.prepare('SELECT id, online, capabilities, app_version FROM devices ORDER BY id').all()
    .map(d => {
      const s = devState.get(d.id);
      let caps = [];
      try { caps = d.capabilities ? JSON.parse(d.capabilities) : []; } catch { caps = []; }
      const out = { id: d.id, online: d.online === 1, app_version: d.app_version ?? null, caps };
      if (s && s.battery !== null && s.battery !== undefined) out.battery = s.battery;
      if (s && s.charging !== null && s.charging !== undefined) out.charging = s.charging;
      return out;
    });
}

function providerSystem() {
  const memTotal = os.totalmem();
  const memFree = os.freemem();
  const memUsedPct = memTotal > 0 ? Math.round((1 - memFree / memTotal) * 1000) / 10 : 0;
  let diskUsedPct = null, diskFree = null;
  try {
    const st = statfsSync(ROOT);
    const total = st.blocks * st.bsize;
    const free = st.bavail * st.bsize;
    diskFree = free;
    diskUsedPct = total > 0 ? Math.round((1 - free / total) * 1000) / 10 : null;
  } catch { /* statfs unavailable — leave nulls */ }
  return {
    uptime_s: Math.round(os.uptime()),
    mem_used_pct: memUsedPct,
    mem_total: memTotal,
    disk_used_pct: diskUsedPct,
    disk_free: diskFree,
    load1: Math.round(os.loadavg()[0] * 100) / 100,
  };
}

// execFile wrapper that resolves null on any failure (missing binary, timeout)
// — pm2/docker widgets render "unavailable" instead of failing the endpoint.
function execFileSafe(cmd, args) {
  return new Promise(res => execFile(cmd, args,
    { timeout: 4_000, maxBuffer: 4 * 1024 * 1024 },
    (err, stdout) => res(err ? null : stdout)));
}

async function providerPm2() {
  const out = await execFileSafe('pm2', ['jlist']);
  if (!out) return null;
  try {
    const arr = JSON.parse(out);
    if (!Array.isArray(arr)) return null;
    return {
      online: arr.filter(p => p?.pm2_env?.status === 'online').length,
      total: arr.length,
      names: arr.map(p => p?.name).filter(n => typeof n === 'string'),
    };
  } catch { return null; }
}

async function providerDocker() {
  const [run, all] = await Promise.all([
    execFileSafe('docker', ['ps', '-q']),
    execFileSafe('docker', ['ps', '-aq']),
  ]);
  if (run === null || all === null) return null;
  const count = s => s.split('\n').map(x => x.trim()).filter(Boolean).length;
  return { running: count(run), total: count(all) };
}

function providerMedia() {
  return [...mediaState.entries()].map(([device, m]) => ({
    device, app: m.app, title: m.title, artist: m.artist, playing: m.playing,
  }));
}

// Task 3.7 (v0.20.0): top processes for the processes widget. ps output is
// comm pcpu pmem rss; aggregate identical comm (count + summed cpu/mem) and
// return the top 16 by summed CPU. total_cpu is the summed pcpu of all rows.
async function providerProcesses() {
  const out = await execFileSafe('ps', ['-eo', 'comm,pcpu,pmem,rss', '--sort=-pcpu']);
  if (!out) return null;
  const agg = new Map();
  let totalCpu = 0;
  const lines = out.split('\n').slice(1);
  for (const line of lines) {
    const parts = line.trim().split(/\s+/);
    if (parts.length < 4) continue;
    const rss = Number(parts[parts.length - 1]);
    const cpu = Number(parts[parts.length - 3]);
    const name = parts.slice(0, parts.length - 3).join(' ').slice(0, 40);
    if (!name || !Number.isFinite(cpu)) continue;
    totalCpu += cpu;
    const a = agg.get(name) || { name, cpu: 0, mem_mb: 0, count: 0 };
    a.cpu += cpu;
    a.mem_mb += (Number.isFinite(rss) ? rss : 0) / 1024;
    a.count += 1;
    agg.set(name, a);
  }
  const items = [...agg.values()]
    .map(a => ({
      name: a.name,
      cpu: Math.round(a.cpu * 10) / 10,
      mem_mb: Math.round(a.mem_mb * 10) / 10,
      count: a.count,
    }))
    .sort((a, b) => b.cpu - a.cpu || b.mem_mb - a.mem_mb)
    .slice(0, 16);
  return { ts: Date.now(), total_cpu: Math.round(totalCpu * 10) / 10, items };
}

function providerClip() {
  const r = db.prepare(`SELECT id, from_device, text, image_mime, pinned, created_at
    FROM clip_history ORDER BY created_at DESC, rowid DESC LIMIT 1`).get();
  if (!r) return null;
  return {
    id: r.id, text: (r.text || '').slice(0, 200), from: r.from_device,
    ts: r.created_at, has_image: !!r.image_mime, pinned: r.pinned === 1,
  };
}

function providerNotifications() {
  return db.prepare(`SELECT app, title, text, ts, from_device FROM notifications
    ORDER BY ts DESC, rowid DESC LIMIT 5`).all()
    .map(n => ({ app: n.app, title: n.title, text: n.text, ts: n.ts, from: n.from_device }));
}

// ~5s cache for the non-connection providers. connection is per requesting
// device (live socket) and computed on every call — it is just a map lookup.
const widgetsDataCache = { at: 0, data: null };
function invalidateWidgetData() { widgetsDataCache.at = 0; }

async function computeWidgetData(device) {
  const now = Date.now();
  if (!widgetsDataCache.data || now - widgetsDataCache.at > 5_000) {
    const [pm2, docker, processes] = await Promise.all([
      providerPm2(), providerDocker(), providerProcesses(),
    ]);
    widgetsDataCache.data = {
      actions: providerActions(),
      fleet: providerFleet(),
      system: providerSystem(),
      pm2,
      docker,
      processes,
      media: providerMedia(),
      clip: providerClip(),
      notifications: providerNotifications(),
    };
    widgetsDataCache.at = now;
  }
  const devRow = db.prepare('SELECT app_version FROM devices WHERE id = ?').get(device);
  const connection = {
    online: sockets.has(device),
    device,
    app_version: devRow?.app_version ?? null,
    hub: 'mind.kranium.me',
  };
  const data = {};
  for (const w of db.prepare('SELECT id, type FROM widgets ORDER BY page, position, id').all()) {
    data[w.id] = w.type === 'connection' ? connection
      : w.type === 'clock' ? null
      : (Object.prototype.hasOwnProperty.call(widgetsDataCache.data, w.type)
        ? widgetsDataCache.data[w.type] : null);
  }
  return { ts: widgetsDataCache.at, data };
}

app.get('/widgets', { preHandler: deviceAuth }, async () => ({
  types: WIDGET_TYPES,
  widgets: listWidgets.all().map(widgetRow),
}));

// Static path registered before the :id routes (Fastify ranks static first
// regardless; kept adjacent for readability).
app.get('/widgets/data', { preHandler: deviceAuth }, async (req) =>
  computeWidgetData(req.device));

app.post('/widgets', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const b = req.body || {};
  const def = WIDGET_TYPE_MAP.get(b.type);
  if (!def) return reply.code(400).send({ error: `unknown widget type: ${String(b.type)}` });
  const title = b.title === undefined
    ? def.name
    : (typeof b.title === 'string' ? b.title.trim() : '');
  if (!title || title.length > 80) {
    return reply.code(400).send({ error: 'title must be a string (1..80 chars)' });
  }
  const size = b.size === undefined ? def.size : b.size;
  if (!WIDGET_SIZES.has(size)) {
    return reply.code(400).send({ error: "size must be 'sm', 'md' or 'wide'" });
  }
  const config = b.config === undefined ? def.default_config : b.config;
  if (!isPlainObject(config)) {
    return reply.code(400).send({ error: 'config must be a JSON object' });
  }
  const page = b.page === undefined ? 0 : b.page;
  if (!Number.isInteger(page) || page < 0 || page > 99) {
    return reply.code(400).send({ error: 'page must be an integer 0..99' });
  }
  const base = slugifyActionId(title) || b.type;
  let id = base;
  for (let n = 2; getWidgetStmt.get(id) && n < 100; n++) id = `${base}-${n}`;
  if (getWidgetStmt.get(id)) {
    return reply.code(409).send({ error: `could not allocate a unique id for '${title}'` });
  }
  const pos = db.prepare('SELECT COALESCE(MAX(position), -1) + 1 AS p FROM widgets WHERE page = ?')
    .get(page).p;
  db.prepare(`INSERT INTO widgets
    (id, type, title, config, page, position, size, enabled, created_at)
    VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?)`)
    .run(id, b.type, title, JSON.stringify(config), page, pos, size, nowIso());
  invalidateWidgetData();
  app.log.info({ by: req.device, widget: id, type: b.type }, 'widget created');
  return reply.code(201).send({ ok: true, widget: widgetRow(getWidgetStmt.get(id)) });
});

app.patch('/widgets/:id', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const row = getWidgetStmt.get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown widget' });
  const b = req.body || {};
  const title = b.title !== undefined
    ? (typeof b.title === 'string' ? b.title.trim() : '')
    : row.title;
  if (!title || title.length > 80) {
    return reply.code(400).send({ error: 'title must be a string (1..80 chars)' });
  }
  const size = b.size !== undefined ? b.size : row.size;
  if (!WIDGET_SIZES.has(size)) {
    return reply.code(400).send({ error: "size must be 'sm', 'md' or 'wide'" });
  }
  let configStr = row.config;
  if (b.config !== undefined) {
    if (!isPlainObject(b.config)) {
      return reply.code(400).send({ error: 'config must be a JSON object' });
    }
    configStr = JSON.stringify(b.config);
  }
  const enabled = b.enabled !== undefined
    ? (b.enabled === true ? 1 : 0) : row.enabled;
  db.prepare('UPDATE widgets SET title = ?, config = ?, size = ?, enabled = ? WHERE id = ?')
    .run(title, configStr, size, enabled, req.params.id);
  invalidateWidgetData();
  app.log.info({ by: req.device, widget: req.params.id }, 'widget updated');
  return { ok: true, widget: widgetRow(getWidgetStmt.get(req.params.id)) };
});

app.delete('/widgets/:id', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const row = getWidgetStmt.get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown widget' });
  db.prepare('DELETE FROM widgets WHERE id = ?').run(req.params.id);
  invalidateWidgetData();
  app.log.info({ by: req.device, widget: req.params.id }, 'widget deleted');
  return { ok: true, id: req.params.id };
});

app.post('/widgets/reorder', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const b = req.body || {};
  if (!Array.isArray(b.order) || b.order.some(x => typeof x !== 'string')) {
    return reply.code(400).send({ error: 'order must be an array of widget ids' });
  }
  if (new Set(b.order).size !== b.order.length) {
    return reply.code(400).send({ error: 'order contains duplicate widget ids' });
  }
  const known = listWidgets.all().map(w => w.id);
  const knownSet = new Set(known);
  const unknown = b.order.filter(id => !knownSet.has(id));
  if (unknown.length) {
    return reply.code(400).send({ error: `unknown widget id: ${unknown[0]}` });
  }
  // Listed ids take the front in the given order; any omitted ids follow in
  // their current order so a partial reorder never drops a widget's slot.
  const full = [...b.order, ...known.filter(id => !b.order.includes(id))];
  const upd = db.prepare('UPDATE widgets SET position = ? WHERE id = ?');
  const tx = db.transaction(() => { full.forEach((id, i) => upd.run(i, id)); });
  tx();
  invalidateWidgetData();
  app.log.info({ by: req.device, count: full.length }, 'widgets reordered');
  return { ok: true, widgets: listWidgets.all().map(widgetRow) };
});

// --- Task 3.8 (v0.21.0): AI-agent approval REST ------------------------------
// Agent side: POST /approvals + GET /approvals/:id?wait=1, gated by the
// data/approval-token bearer (SEPARATE from MIND_TOKEN and from device mTLS).
// Device side: GET /approvals?pending=1 + POST /approvals/:id/decide, gated by
// deviceAuth (cert CN) — the same identity that answers over WS.
app.post('/approvals', { preHandler: approvalAgentAuth }, async (req, reply) => {
  const b = req.body || {};
  const limits = { source: 64, project: 128, tool: 128, detail: 4000 };
  const vals = {};
  for (const [k, max] of Object.entries(limits)) {
    const v = b[k];
    if (typeof v !== 'string' || v.length > max) {
      return reply.code(400).send({ error: `${k} must be a string (0..${max} chars)` });
    }
    if (k !== 'detail' && v.trim().length === 0) {
      return reply.code(400).send({ error: `${k} must not be empty` });
    }
    vals[k] = v;
  }
  const risk = b.risk === undefined ? 'low' : b.risk;
  if (!APPROVAL_RISKS.has(risk)) {
    return reply.code(400).send({ error: "risk must be 'low' or 'high'" });
  }
  const id = randomUUID();
  const created = nowIso();
  db.prepare(`INSERT INTO approvals (id, source, project, tool, detail, risk, created)
              VALUES (?, ?, ?, ?, ?, ?, ?)`)
    .run(id, vals.source, vals.project, vals.tool, vals.detail, risk, created);
  broadcastFrame({
    type: 'approval_req', id, source: vals.source, project: vals.project,
    tool: vals.tool, detail: vals.detail, risk, ts: Date.now(),
  });
  app.log.info({ approval: id, source: vals.source, project: vals.project,
    tool: vals.tool, risk }, 'approval requested');
  return reply.code(201).send({ id });
});

app.get('/approvals', { preHandler: deviceAuth }, async (req) => {
  const rows = req.query.pending === '1'
    ? db.prepare('SELECT * FROM approvals WHERE decision IS NULL ORDER BY created ASC').all()
    : db.prepare('SELECT * FROM approvals ORDER BY created DESC LIMIT 50').all();
  return { approvals: rows.map(approvalRow) };
});

app.get('/approvals/:id', { preHandler: approvalAgentAuth }, async (req, reply) => {
  const row = db.prepare('SELECT * FROM approvals WHERE id = ?').get(req.params.id);
  if (!row) return reply.code(404).send({ error: 'unknown approval' });
  if (row.decision) return { decision: row.decision };
  if (req.query.wait !== '1') return { decision: null };
  // Long-poll: resolve the moment the phone decides, or after 90 s.
  const decision = await new Promise(resolve => {
    let set = approvalWaiters.get(row.id);
    if (!set) { set = new Set(); approvalWaiters.set(row.id, set); }
    const settle = d => { clearTimeout(timer); resolve(d); };
    const timer = setTimeout(() => {
      set.delete(settle);
      if (set.size === 0) approvalWaiters.delete(row.id);
      resolve(null);
    }, APPROVAL_WAIT_MS);
    set.add(settle);
    const cur = db.prepare('SELECT decision FROM approvals WHERE id = ?').get(row.id);
    if (cur?.decision) { set.delete(settle); clearTimeout(timer); resolve(cur.decision); }
  });
  return decision ? { decision } : { decision: null, timeout: true };
});

app.post('/approvals/:id/decide', { preHandler: deviceAuth }, async (req, reply) => {
  const { decision } = req.body || {};
  if (!APPROVAL_DECISIONS.has(decision)) {
    return reply.code(400).send({ error: "decision must be 'allow', 'deny' or 'always'" });
  }
  const r = resolveApproval(req.params.id, decision);
  if (r.error === 'unknown_approval') {
    return reply.code(404).send({ error: 'unknown approval' });
  }
  if (r.error === 'already_decided') {
    return reply.code(409).send({ error: 'approval already decided' });
  }
  return { ok: true, id: req.params.id, decision };
});

// --- Task 2.0a: trust admin endpoints ---------------------------------------
// All device-auth, and the CALLER must hold enrollment authority (can_enroll=1)
// — the same devices that may mint certs may edit the trust config. The PIN is
// accepted in a request body and immediately hashed; it is NEVER stored,
// logged, or returned.

app.get('/trust', { preHandler: [deviceAuth, requireEnroller] }, async () => ({
  devices: db.prepare('SELECT id, can_enroll, pin_hash FROM devices ORDER BY id').all()
    .map(d => ({ id: d.id, can_enroll: d.can_enroll === 1, has_pin: !!d.pin_hash })),
  cmd_acl: db.prepare('SELECT source_device, target_device, allowed FROM cmd_acl ORDER BY source_device, target_device').all()
    .map(r => ({ source: r.source_device, target: r.target_device, allowed: r.allowed === 1 })),
}));

app.post('/trust/enroll-flag', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { device, can_enroll } = req.body || {};
  if (typeof device !== 'string' || !db.prepare('SELECT 1 FROM devices WHERE id = ?').get(device)) {
    return reply.code(404).send({ error: 'unknown device' });
  }
  if (typeof can_enroll !== 'boolean') {
    return reply.code(400).send({ error: 'can_enroll must be true|false' });
  }
  if (!can_enroll && wouldRemoveLastEnroller(device)) {
    return reply.code(403).send({ error: 'cannot remove the last can_enroll device' });
  }
  db.prepare('UPDATE devices SET can_enroll = ? WHERE id = ?').run(can_enroll ? 1 : 0, device);
  app.log.info({ by: req.device, device, can_enroll }, 'can_enroll flag changed');
  return { ok: true, device, can_enroll };
});

app.post('/trust/acl', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { source, target, allowed } = req.body || {};
  for (const d of [source, target]) {
    if (typeof d !== 'string' || !db.prepare('SELECT 1 FROM devices WHERE id = ?').get(d)) {
      return reply.code(404).send({ error: `unknown device: ${String(d)}` });
    }
  }
  if (typeof allowed !== 'boolean') {
    return reply.code(400).send({ error: 'allowed must be true|false' });
  }
  // Matrix semantics: allowed=false inserts the explicit DENIAL row; allowed=
  // true deletes it (absent row = allowed). No allow rows are stored — the
  // open default for a personal fleet needs no row.
  if (allowed) {
    db.prepare('DELETE FROM cmd_acl WHERE source_device = ? AND target_device = ?')
      .run(source, target);
  } else {
    db.prepare(`INSERT INTO cmd_acl (source_device, target_device, allowed)
                VALUES (?, ?, 0)
                ON CONFLICT (source_device, target_device) DO UPDATE SET allowed = 0`)
      .run(source, target);
  }
  app.log.info({ by: req.device, source, target, allowed }, 'cmd_acl changed');
  return { ok: true, source, target, allowed };
});

app.post('/trust/pin', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { device, pin } = req.body || {};
  if (typeof device !== 'string' || !db.prepare('SELECT 1 FROM devices WHERE id = ?').get(device)) {
    return reply.code(404).send({ error: 'unknown device' });
  }
  if (typeof pin !== 'string' || !/^[0-9]{4,8}$/.test(pin)) {
    return reply.code(400).send({ error: 'pin must be 4-8 digits' });
  }
  db.prepare('UPDATE devices SET pin_hash = ? WHERE id = ?').run(hashPin(pin), device);
  app.log.info({ by: req.device, device }, 'destructive PIN set (hash stored)');
  return { ok: true, device, has_pin: true };
});

app.delete('/trust/pin', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { device } = req.body || {};
  if (typeof device !== 'string' || !db.prepare('SELECT 1 FROM devices WHERE id = ?').get(device)) {
    return reply.code(404).send({ error: 'unknown device' });
  }
  db.prepare('UPDATE devices SET pin_hash = NULL WHERE id = ?').run(device);
  app.log.info({ by: req.device, device }, 'destructive PIN cleared');
  return { ok: true, device, has_pin: false };
});

// --- Task 2.0b: hub-hosted folders drive -------------------------------------
// One folder per share under data/shares/<name>/, per-device ro/rw grants in
// share_grants. Identity = cert CN (deviceAuth); share access requires a
// grant row for the requesting device (admins list all shares but need a
// grant to actually touch files). No wildcard grants, no guest tiers.

const SHARE_NAME_RE = /^[a-z0-9_-]{2,32}$/;
const SHARE_CAP = 512 * 1024 * 1024; // bytes, enforced per upload

// PATH SAFETY (the #1 review point): a device-supplied path must resolve to
// a location INSIDE its share root. No NUL, not absolute, no '..' segment,
// and path.resolve against the share root must stay inside it — all four
// checks, belt and suspenders. Returns the absolute path ('' → the share
// root itself, callers that need a FILE must reject '' first) or null.
function resolveSharePath(shareName, rel) {
  if (typeof rel !== 'string' || rel.includes('\0')) return null;
  if (rel.startsWith('/') || /^[A-Za-z]:[\\/]/.test(rel)) return null;
  if (rel.split(/[/\\]/).some(p => p === '..')) return null;
  const root = resolve(join(SHARES_ROOT, shareName));
  const abs = rel === '' ? root : resolve(root, rel);
  if (abs !== root && !abs.startsWith(root + sep)) return null;
  return abs;
}

// 'ro' | 'rw' | null (no grant = no access, even for can_enroll admins).
const shareGrant = db.prepare(
  'SELECT rw FROM share_grants WHERE share_name = ? AND device_id = ?');

// Raw stream uploads: octet-stream bodies are NEVER buffered — the parser
// resolves immediately without consuming the payload and the PUT handler
// pipes request.raw straight to disk. This deliberately bypasses the JSON
// bodyLimit; the 512 MB cap is enforced by counting bytes while streaming.
app.addContentTypeParser('application/octet-stream', (_req, _payload, done) => done(null));

app.get('/shares', { preHandler: deviceAuth }, async (req) => {
  const grantRows = db.prepare(
    'SELECT share_name, device_id, rw FROM share_grants ORDER BY share_name, device_id').all();
  const grantsOf = name => grantRows.filter(g => g.share_name === name)
    .map(g => ({ device: g.device_id, rw: g.rw }));
  const admin = canEnroll(req.device);
  const mine = db.prepare(
    'SELECT name, created_at FROM shares ORDER BY name').all();
  return {
    shares: mine
      .filter(s => admin || shareGrant.get(s.name, req.device))
      .map(s => ({
        name: s.name,
        created_at: s.created_at,
        rw: shareGrant.get(s.name, req.device)?.rw ?? null,
        ...(admin ? { grants: grantsOf(s.name) } : {}),
      })),
  };
});

app.post('/shares', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { name } = req.body || {};
  if (typeof name !== 'string' || !SHARE_NAME_RE.test(name)) {
    return reply.code(400).send({ error: 'share name must match [a-z0-9_-]{2,32}' });
  }
  if (db.prepare('SELECT name FROM shares WHERE name = ?').get(name)) {
    return reply.code(409).send({ error: `share ${name} already exists` });
  }
  mkdirSync(join(SHARES_ROOT, name), { recursive: true });
  db.prepare('INSERT INTO shares (name, created_at) VALUES (?, ?)').run(name, nowIso());
  app.log.info({ by: req.device, share: name }, 'share created');
  return reply.code(201).send({ ok: true, name });
});

app.delete('/shares/:name', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { name } = req.params;
  if (!SHARE_NAME_RE.test(name)) return reply.code(400).send({ error: 'bad share name' });
  if (!db.prepare('SELECT name FROM shares WHERE name = ?').get(name)) {
    return reply.code(404).send({ error: 'unknown share' });
  }
  // name is regex-validated ([a-z0-9_-]{2,32}, no dots/slashes) so this
  // rmSync can only ever land inside data/shares/.
  rmSync(join(SHARES_ROOT, name), { recursive: true, force: true });
  db.prepare('DELETE FROM share_grants WHERE share_name = ?').run(name);
  db.prepare('DELETE FROM shares WHERE name = ?').run(name);
  app.log.info({ by: req.device, share: name }, 'share deleted');
  return { ok: true };
});

app.post('/shares/:name/grant', { preHandler: [deviceAuth, requireEnroller] }, async (req, reply) => {
  const { name } = req.params;
  const { device, rw } = req.body || {};
  if (!SHARE_NAME_RE.test(name) || !db.prepare('SELECT name FROM shares WHERE name = ?').get(name)) {
    return reply.code(404).send({ error: 'unknown share' });
  }
  if (typeof device !== 'string' || !db.prepare('SELECT 1 FROM devices WHERE id = ?').get(device)) {
    return reply.code(404).send({ error: `unknown device: ${String(device)}` });
  }
  if (rw !== 'ro' && rw !== 'rw') {
    return reply.code(400).send({ error: "rw must be 'ro' or 'rw'" });
  }
  db.prepare(`INSERT INTO share_grants (share_name, device_id, rw) VALUES (?, ?, ?)
              ON CONFLICT (share_name, device_id) DO UPDATE SET rw = excluded.rw`)
    .run(name, device, rw);
  app.log.info({ by: req.device, share: name, device, rw }, 'share granted');
  return { ok: true, share: name, device, rw };
});

app.delete('/shares/:name/grant/:device', { preHandler: [deviceAuth, requireEnroller] },
  async (req, reply) => {
    const { name, device } = req.params;
    if (!SHARE_NAME_RE.test(name) || !db.prepare('SELECT name FROM shares WHERE name = ?').get(name)) {
      return reply.code(404).send({ error: 'unknown share' });
    }
    if (!db.prepare('SELECT 1 FROM devices WHERE id = ?').get(device)) {
      return reply.code(404).send({ error: 'unknown device' });
    }
    db.prepare('DELETE FROM share_grants WHERE share_name = ? AND device_id = ?').run(name, device);
    app.log.info({ by: req.device, share: name, device }, 'share grant revoked');
    return { ok: true };
  });

// Fan-out a share_evt to every OTHER online device (like clip). Trivial by
// design: clients that don't know the frame just log it and move on.
function fanOutShareEvt(fromDevice, share, path, op) {
  const frame = { type: 'share_evt', share, from: fromDevice, path, op };
  for (const [dev, sws] of sockets) {
    if (dev !== fromDevice) sendFrame(sws, frame);
  }
}

const shareAccess = (req, reply, need) => {
  const { name } = req.params;
  if (!SHARE_NAME_RE.test(name)) {
    reply.code(400).send({ error: 'bad share name' });
    return null;
  }
  const rw = shareGrant.get(name, req.device)?.rw ?? null;
  if (!rw) {
    reply.code(403).send({ error: `no grant on share ${name}` });
    return null;
  }
  if (need === 'rw' && rw !== 'rw') {
    reply.code(403).send({ error: `share ${name} is read-only for ${req.device}` });
    return null;
  }
  return name;
};

app.get('/shares/:name/list', { preHandler: deviceAuth }, async (req, reply) => {
  const name = shareAccess(req, reply, 'ro');
  if (!name) return;
  const dir = resolveSharePath(name, req.query.path || '');
  if (!dir) return reply.code(400).send({ error: 'invalid path' });
  let entries;
  try {
    entries = readdirSync(dir, { withFileTypes: true });
  } catch (e) {
    return reply.code(e.code === 'ENOENT' ? 404 : 400).send({ error: e.message });
  }
  return {
    entries: entries.map(e => {
      const st = statSync(join(dir, e.name));
      return { name: e.name, size: st.size, mtime: st.mtimeMs, isDir: e.isDirectory() };
    }),
  };
});

app.get('/shares/:name/file', { preHandler: deviceAuth }, async (req, reply) => {
  const name = shareAccess(req, reply, 'ro');
  if (!name) return;
  const file = resolveSharePath(name, req.query.path || '');
  if (!file) return reply.code(400).send({ error: 'invalid path' });
  let st;
  try { st = statSync(file); } catch { return reply.code(404).send({ error: 'not found' }); }
  if (st.isDirectory()) return reply.code(400).send({ error: 'path is a directory' });
  reply.header('content-length', st.size);
  return reply.send(createReadStream(file)); // streamed, never buffered
});

app.put('/shares/:name/file', { preHandler: deviceAuth }, async (req, reply) => {
  const name = shareAccess(req, reply, 'rw');
  if (!name) return;
  const rel = req.query.path || '';
  // '' is the share root (a folder) — file PUT/DELETE need a real path.
  if (rel === '') return reply.code(400).send({ error: 'invalid path' });
  const file = resolveSharePath(name, rel);
  if (!file) return reply.code(400).send({ error: 'invalid path' });
  // Cheap pre-check: an honest Content-Length over the cap dies here without
  // reading a single body byte.
  const len = Number(req.headers['content-length'] ?? NaN);
  if (Number.isFinite(len) && len > SHARE_CAP) {
    req.raw.resume();
    return reply.code(413).send({ error: `upload exceeds the ${SHARE_CAP} byte cap` });
  }
  // mkdir parents so share/<subdir>/<file> uploads just work.
  mkdirSync(dirname(file), { recursive: true });
  let sent = 0, overrun = false;
  try {
    await new Promise((res, rej) => {
      const out = createWriteStream(file);
      req.raw.on('data', chunk => {
        sent += chunk.length;
        if (sent > SHARE_CAP) { overrun = true; rej(new Error('cap overrun')); }
      });
      req.raw.on('error', rej);
      out.on('error', rej);
      out.on('finish', res);
      req.raw.pipe(out);
    });
  } catch { /* overrun or socket death — cleanup below */ }
  if (overrun) {
    rmSync(file, { force: true });
    req.raw.destroy(); // abort the client mid-stream — it lied/overran the cap
    app.log.warn({ by: req.device, share: name, path: rel }, 'upload aborted: cap overrun');
    return reply.code(413).send({ error: `upload aborted: over the ${SHARE_CAP} byte cap` });
  }
  app.log.info({ by: req.device, share: name, path: rel, bytes: sent }, 'share upload');
  fanOutShareEvt(req.device, name, rel, 'put');
  return { ok: true, bytes: sent, path: rel };
});

app.delete('/shares/:name/file', { preHandler: deviceAuth }, async (req, reply) => {
  const name = shareAccess(req, reply, 'rw');
  if (!name) return;
  const rel = req.query.path || '';
  if (rel === '') return reply.code(400).send({ error: 'invalid path' }); // '' = the share root
  const file = resolveSharePath(name, rel);
  if (!file) return reply.code(400).send({ error: 'invalid path' });
  let st;
  try { st = statSync(file); } catch { return reply.code(404).send({ error: 'not found' }); }
  rmSync(file, { recursive: st.isDirectory(), force: true });
  app.log.info({ by: req.device, share: name, path: req.query.path }, 'share delete');
  fanOutShareEvt(req.device, name, req.query.path || '', 'delete');
  return { ok: true };
});

// Live device state rides on the REST snapshot: devState (in-memory, WS
// heartbeat-fed) holds battery/charging/screen which are NOT in the devices
// table. The Fleet card on every client UI renders this same endpoint.
const liveState = id => devState.get(id) ?? null;

app.get('/devices', { preHandler: deviceAuth }, async () =>
  db.prepare('SELECT * FROM devices').all()
    .map(d => ({ ...d, capabilities: d.capabilities ? JSON.parse(d.capabilities) : null }))
    .map(d => {
      const s = liveState(d.id);
      return {
        ...d,
        battery: s?.battery ?? null,
        charging: s?.charging ?? null,
        screen: s?.screen ?? null,
      };
    }));

app.get('/devices/:id', { preHandler: deviceAuth }, async (req, reply) => {
  const d = db.prepare('SELECT * FROM devices WHERE id = ?').get(req.params.id);
  if (!d) return reply.code(404).send({ error: 'unknown device' });
  const s = liveState(d.id);
  return {
    ...d,
    capabilities: d.capabilities ? JSON.parse(d.capabilities) : null,
    battery: s?.battery ?? null,
    charging: s?.charging ?? null,
    screen: s?.screen ?? null,
  };
});

// Command dispatch: POST /cmd/:device/:action, body = command payload (JSON object).
// 200 {id,status:'acked'|'failed',result} · 404 unknown device · 409 offline · 504 timeout.
app.post('/cmd/:device/:action', { preHandler: webhookOnly }, async (req, reply) => {
  const { device, action } = req.params;
  if (!db.prepare('SELECT id FROM devices WHERE id = ?').get(device))
    return reply.code(404).send({ error: 'unknown device' });
  const ws = sockets.get(device);
  if (!ws || ws.readyState !== WebSocket.OPEN)
    return reply.code(409).send({ error: 'device offline' });
  const payload = (req.body && typeof req.body === 'object' && !Array.isArray(req.body)) ? req.body : {};
  const { id, status, result } = await dispatch(device, action, payload);
  if (status === 'timeout') return reply.code(504).send({ id, status, result });
  return { id, status, result };
});

app.listen({ port: PORT, host: HOST });
