// Task 2.0a live test: device trust tiers — can_enroll gate, cmd_acl matrix,
// destructive PIN gate, anti-lockout, /trust state. Runs against the RUNNING
// hub via the legacy x-client-cn transition path (127.0.0.1:7020).
// Prints one JSON line per step; exits 0 only if EVERY step passed.
// Self-cleaning: revokes/cleans the throwaway enrollment, clears the rig PIN,
// deletes the test denial row, restores flags.
import WebSocket from 'ws';
import Database from 'better-sqlite3';

const HUB = process.env.HUB || 'http://127.0.0.1:7020';
const WS = process.env.WS_HUB || 'ws://127.0.0.1:7020/ws';
const DB = process.env.MM_DB || new URL('./data/mastermind.db', import.meta.url).pathname;
const WGE = process.env.WGE_API || 'http://127.0.0.1:51821';
let failures = 0;
const step = (name, pass, detail) => {
  console.log(JSON.stringify({ step: name, pass, ...detail }));
  if (!pass) failures++;
};

// Self-clean: remove device rows for throwaway ids (plus their live
// enrollment's wg peer) so re-runs never hit "device already exists".
async function cleanThrowaway(deviceId) {
  const db = new Database(DB);
  try {
    db.prepare('DELETE FROM devices WHERE id = ?').run(deviceId);
    for (const enr of db.prepare(
      'SELECT * FROM enrollments WHERE device_id = ? AND revoked = 0').all(deviceId)) {
      if (enr.wg_peer_id) {
        try {
          await fetch(`${WGE}/api/wireguard/client/${enr.wg_peer_id}`, { method: 'DELETE' });
        } catch { /* peer already gone */ }
      }
      db.prepare('UPDATE enrollments SET revoked = 1 WHERE id = ?').run(enr.id);
    }
  } finally {
    db.close();
  }
}

const devs0 = await (await fetch(`${HUB}/devices`,
  { headers: { 'x-client-cn': 'pixel' } })).json();
for (const d of devs0.filter(d => d.id.startsWith('throwaway-'))) {
  await cleanThrowaway(d.id);
}

async function rest(method, as, path, body) {
  const res = await fetch(HUB + path, {
    method,
    headers: {
      'x-client-cn': as,
      ...(body !== undefined ? { 'content-type': 'application/json' } : {}),
    },
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
  });
  let json = null;
  try { json = await res.json(); } catch { /* non-json */ }
  return { status: res.status, json };
}

// Connect as `as`, run cmd_up {target, preset, pin}, resolve the ack_up frame.
function wsCmdUp(as, target, preset, pin) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WS, { headers: { 'x-client-cn': as } });
    const done = (frame) => { try { ws.close(); } catch {} resolve(frame); };
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device: as, caps: ['ping'] })));
    ws.on('message', (raw) => {
      const msg = JSON.parse(raw.toString());
      if (msg.type === 'presets') {
        const p = msg.presets.find(x => x.name === preset);
        if (!p) return done({ error: `preset ${preset} not in catalog` });
        ws.send(JSON.stringify({ type: 'cmd_up', target, preset, ...(pin ? { pin } : {}) }));
      }
      if (msg.type === 'ack_up') done(msg);
      if (msg.type === 'error') done({ error: msg.code + ': ' + msg.message });
    });
    ws.on('error', e => reject(e));
    setTimeout(() => reject(new Error('timeout')), 20000).unref();
  });
}

// --- (pre) baseline ---------------------------------------------------------
const baseline = await rest('GET', 'pixel', '/trust');
step('trust-read', baseline.status === 200 &&
  baseline.json.devices.find(d => d.id === 'rig')?.can_enroll === true &&
  baseline.json.devices.find(d => d.id === 'pixel')?.can_enroll === true &&
  baseline.json.devices.find(d => d.id === 'huawei')?.can_enroll === false,
  { status: baseline.status });

const trustAsHuawei = await rest('GET', 'huawei', '/trust');
step('trust-gate-non-enroller', trustAsHuawei.status === 403,
  { status: trustAsHuawei.status, error: trustAsHuawei.json?.error });

// --- (a) enroll from a NON-can_enroll device → 403 --------------------------
const a = await rest('POST', 'huawei', '/enroll', { deviceId: 'throwaway-ta' });
step('enroll-gate-denied', a.status === 403 &&
  a.json?.error === 'enrollment requires can_enroll device',
  { status: a.status, error: a.json?.error });

// --- (b) enroll from pixel → works, then revoke + clean up ------------------
const b = await rest('POST', 'pixel', '/enroll', { deviceId: 'throwaway-tb' });
step('enroll-gate-allowed', b.status === 201 && typeof b.json?.qr === 'string',
  { status: b.status, expires: b.json?.expires, qr_chars: b.json?.qr_chars });
if (b.status === 201) {
  const rv = await rest('POST', 'pixel', `/enroll/${b.json.id}/revoke`);
  const devs = await rest('GET', 'pixel', '/devices');
  step('enroll-revoke-cleanup', rv.status === 200 &&
    !devs.json.some(d => d.id === 'throwaway-tb'),
    { revoke: rv.status, row_gone: !devs.json.some(d => d.id === 'throwaway-tb') });
}

// --- (c) cmd_acl deny row pixel→rig -----------------------------------------
const deny = await rest('POST', 'pixel', '/trust/acl',
  { source: 'pixel', target: 'rig', allowed: false });
let ack = await wsCmdUp('pixel', 'rig', 'pm2');
step('acl-deny', deny.status === 200 && ack.ok === false &&
  String(ack.result?.error || ack.error).includes('denied'),
  { status: deny.status, ack });
const undeny = await rest('POST', 'pixel', '/trust/acl',
  { source: 'pixel', target: 'rig', allowed: true });
ack = await wsCmdUp('pixel', 'rig', 'pm2');
step('acl-allow-after-delete', undeny.status === 200 && ack.ok === true &&
  typeof ack.result?.stdout === 'string',
  { status: undeny.status, preview: String(ack.result?.stdout || '').slice(0, 60) });

// --- (d) destructive PIN gate on rig ----------------------------------------
const pinSet = await rest('POST', 'pixel', '/trust/pin', { device: 'rig', pin: '4321' });
const noPin = await wsCmdUp('pixel', 'rig', 'status');
const badPin = await wsCmdUp('pixel', 'rig', 'status', '9999');
const goodPin = await wsCmdUp('pixel', 'rig', 'status', '4321');
const pinClear = await rest('DELETE', 'pixel', '/trust/pin', { device: 'rig' });
step('pin-required', pinSet.status === 200 && noPin.ok === false &&
  String(noPin.result?.error || '').includes('pin required'),
  { status: pinSet.status, error: noPin.result?.error });
step('pin-invalid', badPin.ok === false &&
  String(badPin.result?.error || '').includes('pin invalid'),
  { error: badPin.result?.error });
step('pin-correct-executes', goodPin.ok === true &&
  typeof goodPin.result?.stdout === 'string',
  { preview: String(goodPin.result?.stdout || '').slice(0, 60) });
step('pin-cleared', pinClear.status === 200 && pinClear.json?.has_pin === false,
  { status: pinClear.status });

// --- (e) anti-lockout: cannot remove the last can_enroll device -------------
const unsetRig = await rest('POST', 'pixel', '/trust/enroll-flag',
  { device: 'rig', can_enroll: false });
const unsetPixel = await rest('POST', 'pixel', '/trust/enroll-flag',
  { device: 'pixel', can_enroll: false });
const restoreRig = await rest('POST', 'pixel', '/trust/enroll-flag',
  { device: 'rig', can_enroll: true });
step('last-anchor-lockout', unsetRig.status === 200 && unsetPixel.status === 403 &&
  String(unsetPixel.json?.error || '').includes('cannot remove the last can_enroll device') &&
  restoreRig.status === 200 && restoreRig.json?.can_enroll === true,
  { unset_rig: unsetRig.status, unset_pixel: unsetPixel.status, error: unsetPixel.json?.error });

// --- (f) /trust shows the expected final state ------------------------------
const fin = await rest('GET', 'pixel', '/trust');
const fDev = Object.fromEntries(fin.json.devices.map(d => [d.id, d]));
const fDenials = fin.json.cmd_acl.filter(r => !r.allowed);
step('trust-final-state',
  fDev.rig?.can_enroll === true && fDev.pixel?.can_enroll === true &&
  fDev.huawei?.can_enroll === false && fDev.samsung?.can_enroll === false &&
  !fDev.rig?.has_pin && !fDev.pixel?.has_pin &&
  fDenials.some(r => r.source === 'pixel' && r.target === 'huawei') &&
  !fDenials.some(r => r.source === 'pixel' && r.target === 'rig'),
  { devices: fin.json.devices, denials: fDenials });

console.log(JSON.stringify({ done: true, failures }));
process.exit(failures ? 1 : 0);
