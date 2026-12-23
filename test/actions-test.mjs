#!/usr/bin/env node
// Task 3.0 (v0.13.0) — live test for user-defined ACTIONS.
// Covers: catalog GET; POST/PATCH/DELETE as can_enroll (rig) vs 403 as a
// non-enroller (huawei); legacy cmd_up {preset} still runs; cmd_up {action}
// on a seeded shell action runs on the REAL rig daemon; a phone action runs
// against a simulated ws client (accepts cmd + acks); ACL denial
// (pixel→huawei); destructive PIN gate (set pin → wrong pin fails → right pin
// runs → clear pin); frame order hello_ok → presets → actions (→ clip).
//
// Self-cleaning: deletes its own actions, clears the test PIN on huawei and
// restores the original has_pin state; seeds are never touched.
//
// Local direct WS auth: x-mind-proxy (the Caddy-only secret) + x-client-cn —
// the same identity the hub accepts from Caddy. Secret is read from .env and
// never printed.
import WebSocket from 'ws';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const BASE = process.env.HUB_HTTP || 'http://127.0.0.1:7020';
const WSURL = process.env.HUB_WS || 'ws://127.0.0.1:7020/ws';
const env = readFileSync(join(ROOT, '.env'), 'utf8');
const SECRET = (/^MIND_PROXY_SECRET=(.*)$/m.exec(env) || [])[1]?.trim();
if (!SECRET) { console.log(JSON.stringify({ ok: false, error: 'MIND_PROXY_SECRET missing from .env' })); process.exit(1); }

const results = [];
let failed = 0;
function check(name, cond, detail) {
  results.push({ name, ok: !!cond, ...(detail ? { detail } : {}) });
  if (!cond) failed++;
  console.log(JSON.stringify({ check: name, ok: !!cond, ...(detail ? { detail } : {}) }));
}

async function rest(device, method, path, body) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      'x-mind-proxy': SECRET,
      'x-client-cn': `CN=${device}`,
      ...(body !== undefined ? { 'content-type': 'application/json' } : {}),
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  let json = null;
  try { json = await res.json(); } catch { /* empty */ }
  return { status: res.status, json };
}

// --- simulated device socket: collects handshake frames, acks every cmd ---
function connectSim(device, { autoAck = true } = {}) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WSURL, {
      headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
    });
    const frames = [];
    const cmds = [];
    const ackWaiters = new Map();
    const timer = setTimeout(() => reject(new Error(`hello timeout for ${device}`)), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps: ['ping'] })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      frames.push(f);
      if (f.type === 'hello_ok') {
        clearTimeout(timer);
        ws.send(JSON.stringify({ type: 'hb', battery: 80, charging: false, screen: true }));
        resolve({
          device, ws, frames, cmds,
          send: o => ws.send(JSON.stringify(o)),
          sendCmdUp: (payload) => new Promise((res, rej) => {
            const id = `t-${Math.random().toString(36).slice(2)}-${Date.now()}`;
            const to = setTimeout(() => { ackWaiters.delete(id); rej(new Error('ack_up timeout')); }, 15000);
            ackWaiters.set(id, msg => { clearTimeout(to); res(msg); });
            ws.send(JSON.stringify({ type: 'cmd_up', id, ...payload }));
          }),
          close: () => { try { ws.close(1000, 'test done'); } catch { /* */ } },
        });
      }
      if (f.type === 'ack_up') {
        const w = ackWaiters.get(f.id);
        if (w) { ackWaiters.delete(f.id); w(f); }
      }
      if (f.type === 'cmd') {
        cmds.push(f);
        if (!autoAck) return;
        let ok = true, result;
        if (f.action === 'shell') {
          const c = f.payload?.command || '';
          result = { stdout: `sim:${c}`, stderr: '', exit: 0 };
        } else if (f.action === 'ping') {
          result = { pong: Date.now() };
        } else if (f.action === 'flashlight') {
          result = { torch: f.payload?.on === true };
        } else {
          ok = false; result = { error: `sim unsupported: ${f.action}` };
        }
        ws.send(JSON.stringify({ type: 'ack', id: f.id, ok, result }));
      }
    });
    ws.on('error', e => { clearTimeout(timer); reject(e); });
  });
}

const sleep = ms => new Promise(r => setTimeout(r, ms));
const TEST_LABEL = `mm test ${Date.now().toString(36)}`;

async function main() {
  // 1) catalog GET (any device auth)
  const cat = await rest('huawei', 'GET', '/actions');
  check('GET /actions any-device', cat.status === 200 && Array.isArray(cat.json?.actions), { status: cat.status });
  const ids = (cat.json?.actions || []).map(a => a.id);
  check('catalog seeds: status + flashlight + ping',
    ['status', 'flashlight', 'ping'].every(x => ids.includes(x)), { ids });

  // 2) REST write gating: non-enroller (huawei) 403, enroller (rig) works
  const forbidden = await rest('huawei', 'POST', '/actions', {
    label: 'nope', kind: 'shell', target: 'rig', spec: { command: 'id' },
  });
  check('POST /actions non-enroller 403', forbidden.status === 403, { status: forbidden.status });

  const badKind = await rest('rig', 'POST', '/actions', {
    label: 'bad', kind: 'wat', target: 'rig', spec: { command: 'id' },
  });
  check('POST /actions invalid kind 400', badKind.status === 400, { status: badKind.status });
  const badTarget = await rest('rig', 'POST', '/actions', {
    label: 'bad', kind: 'shell', target: 'no-such-device', spec: { command: 'id' },
  });
  check('POST /actions unknown target 400', badTarget.status === 400, { status: badTarget.status });
  const badSpec = await rest('rig', 'POST', '/actions', {
    label: 'bad', kind: 'phone', target: 'pixel', spec: { type: 'format_disk' },
  });
  check('POST /actions bad phone type 400', badSpec.status === 400, { status: badSpec.status });

  const created = await rest('rig', 'POST', '/actions', {
    label: TEST_LABEL, kind: 'shell', target: 'huawei',
    spec: { command: 'echo mm-test-ok', run_mode: 'supervised' },
  });
  const testId = created.json?.action?.id;
  check('POST /actions enroller 201 + slug', created.status === 201 && typeof testId === 'string' && testId.startsWith('mm-test-'),
    { status: created.status, id: testId });

  const patchForbidden = await rest('huawei', 'PATCH', `/actions/${testId}`, { label: 'x' });
  check('PATCH non-enroller 403', patchForbidden.status === 403, { status: patchForbidden.status });
  const patched = await rest('rig', 'PATCH', `/actions/${testId}`, {
    label: TEST_LABEL + ' edited', spec: { command: 'echo mm-test-ok', run_mode: 'detached' },
  });
  check('PATCH enroller updates label+spec', patched.status === 200 &&
    patched.json?.action?.spec?.run_mode === 'detached' &&
    patched.json?.action?.label === TEST_LABEL + ' edited', { status: patched.status });

  // 3) handshake frame order (pixel sim): hello_ok → presets → actions [→ clip]
  const pixel = await connectSim('pixel');
  await sleep(400);
  const types = pixel.frames.map(f => f.type);
  const iHello = types.indexOf('hello_ok');
  const iPresets = types.indexOf('presets');
  const iActions = types.indexOf('actions');
  const iClip = types.indexOf('clip');
  check('frame order hello_ok → presets → actions',
    iHello === 0 && iPresets === 1 && iActions === 2 && (iClip === -1 || iClip === 3), { types });
  const presetsFrame = pixel.frames.find(f => f.type === 'presets');
  const actionsFrame = pixel.frames.find(f => f.type === 'actions');
  check('presets frame legacy shape (name/label/destructive)',
    Array.isArray(presetsFrame?.presets) &&
    presetsFrame.presets.some(p => p.name === 'status' && typeof p.label === 'string') &&
    presetsFrame.presets.every(p => !('spec' in p) && !('command' in p)),
    { names: (presetsFrame?.presets || []).map(p => p.name) });
  check('actions frame full catalog includes test action',
    Array.isArray(actionsFrame?.actions) && actionsFrame.actions.some(a => a.id === testId) &&
    actionsFrame.actions.some(a => a.id === 'flashlight' && a.kind === 'phone'));

  // 4) legacy cmd_up {preset} still runs on the real rig daemon
  const legacy = await pixel.sendCmdUp({ target: 'rig', preset: 'status' });
  check('legacy cmd_up {preset:status} on rig',
    legacy.ok === true && typeof legacy.result?.stdout === 'string' && legacy.result.stdout.length > 0,
    { ok: legacy.ok, preview: String(legacy.result?.stdout || '').slice(0, 60) });

  // 5) new cmd_up {action} — seeded shell action resolved from the actions
  // table, executed by the real rig daemon
  const viaAction = await pixel.sendCmdUp({ action: 'status' });
  check('cmd_up {action:status} on rig (real output)',
    viaAction.ok === true && typeof viaAction.result?.stdout === 'string' &&
    viaAction.result.stdout.length > 0,
    { ok: viaAction.ok, preview: String(viaAction.result?.stdout || '').slice(0, 60) });

  // 6) phone action against the simulated pixel client
  const phone = await pixel.sendCmdUp({ action: 'ping' });
  check('phone action ping → cmd/ack on simulated pixel',
    phone.ok === true && typeof phone.result?.pong === 'number' &&
    pixel.cmds.some(c => c.action === 'ping'),
    { ok: phone.ok, pong: phone.result?.pong, cmds: pixel.cmds.map(c => c.action) });

  // 7) ACL deny: pixel → huawei is an explicit denial row
  const denied = await pixel.sendCmdUp({ action: testId });
  check('ACL deny pixel→huawei', denied.ok === false &&
    /denied/.test(String(denied.result?.error || '')), { error: denied.result?.error });

  // 8) destructive PIN gate. Target huawei (has_pin was false), set a test
  // PIN, run as samsung (no ACL denial), then restore.
  const huawei = await connectSim('huawei');
  const samsung = await connectSim('samsung');
  const trustBefore = await rest('rig', 'GET', '/trust');
  const huaweiHadPin = !!trustBefore.json?.devices?.find(d => d.id === 'huawei')?.has_pin;
  if (huaweiHadPin) throw new Error('huawei unexpectedly already has a PIN — refusing to clobber it');

  const setPin = await rest('rig', 'POST', '/trust/pin', { device: 'huawei', pin: '24681357' });
  check('set test PIN on huawei', setPin.status === 200, { status: setPin.status });
  const destructive = await rest('rig', 'PATCH', `/actions/${testId}`, {
    destructive: true,
    spec: { command: 'echo mm-destructive-ok', run_mode: 'supervised' },
  });
  check('PATCH destructive flag', destructive.status === 200 && destructive.json?.action?.destructive === true);

  const noPin = await samsung.sendCmdUp({ action: testId });
  check('destructive without PIN fails', noPin.ok === false &&
    /pin required/.test(String(noPin.result?.error || '')), { error: noPin.result?.error });
  const wrongPin = await samsung.sendCmdUp({ action: testId, pin: '00000000' });
  check('destructive wrong PIN fails', wrongPin.ok === false &&
    /pin invalid/.test(String(wrongPin.result?.error || '')), { error: wrongPin.result?.error });
  const rightPin = await samsung.sendCmdUp({ action: testId, pin: '24681357' });
  check('destructive right PIN runs (huawei sim acks shell)',
    rightPin.ok === true && /mm-destructive-ok/.test(String(rightPin.result?.stdout || '')) &&
    huawei.cmds.some(c => c.action === 'shell'),
    { ok: rightPin.ok, stdout: rightPin.result?.stdout });

  // 9) DELETE gating + cleanup
  const delForbidden = await rest('huawei', 'DELETE', `/actions/${testId}`);
  check('DELETE non-enroller 403', delForbidden.status === 403, { status: delForbidden.status });
  const deleted = await rest('rig', 'DELETE', `/actions/${testId}`);
  check('DELETE enroller 200', deleted.status === 200, { status: deleted.status });
  const catAfter = await rest('rig', 'GET', '/actions');
  check('test action gone; seeds intact', !(catAfter.json?.actions || []).some(a => a.id === testId) &&
    ['status', 'flashlight', 'ping'].every(x => (catAfter.json?.actions || []).some(a => a.id === x)));

  await rest('rig', 'DELETE', '/trust/pin', { device: 'huawei' });
  const trustAfter = await rest('rig', 'GET', '/trust');
  check('PIN state restored (huawei has_pin=false)',
    trustAfter.json?.devices?.find(d => d.id === 'huawei')?.has_pin === false);

  pixel.close(); huawei.close(); samsung.close();
  await sleep(200);
}

main().then(() => {
  console.log(JSON.stringify({ ok: failed === 0, checks: results.length, failed }));
  process.exit(failed === 0 ? 0 : 1);
}).catch(async e => {
  console.log(JSON.stringify({ ok: false, error: e.message }));
  // best-effort cleanup of the test action
  try {
    const cat = await rest('rig', 'GET', '/actions');
    for (const a of cat.json?.actions || []) {
      if (a.id?.startsWith('mm-test-')) await rest('rig', 'DELETE', `/actions/${a.id}`);
    }
    await rest('rig', 'DELETE', '/trust/pin', { device: 'huawei' });
  } catch { /* */ }
  process.exit(1);
});
