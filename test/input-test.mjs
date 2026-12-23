#!/usr/bin/env node
// Task 3.2 (v0.15.0) — live test for the INPUT RELAY (protocol v1.9).
// Covers: phone sends `input` → hub validates + forwards `input_evt { from }`
// to the target's socket verbatim → target replies `input_ack` → relayed back
// to the sender; cmd_acl deny pixel→huawei rejected (no relay, error frame);
// unknown kind → error frame and the socket survives; capability persistence
// (hello caps → devices.capabilities).
//
// Self-cleaning: restores online flags + capabilities of the simulated
// devices (pixel, huawei, samsung — all offline inventory devices) and closes
// every socket. Local direct WS auth: x-mind-proxy + x-client-cn.
import WebSocket from 'ws';
import Database from 'better-sqlite3';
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

async function rest(device, method, path) {
  const res = await fetch(BASE + path, {
    method,
    headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
  });
  let json = null;
  try { json = await res.json(); } catch { /* empty */ }
  return { status: res.status, json };
}

function connectSim(device, caps) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WSURL, {
      headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
    });
    const frames = [];
    const waiters = { input_evt: [], input_ack: [], error: [] };
    const timer = setTimeout(() => reject(new Error(`hello timeout for ${device}`)), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      frames.push(f);
      if (f.type === 'hello_ok') {
        clearTimeout(timer);
        ws.send(JSON.stringify({ type: 'hb', battery: 80, charging: false, screen: true }));
        resolve({
          device, ws, frames,
          send: o => ws.send(JSON.stringify(o)),
          wait: (type, pred = () => true, ms = 5000) => new Promise((res, rej) => {
            const hit = frames.find(f => f.type === type && pred(f));
            if (hit) return res(hit);
            const to = setTimeout(() => rej(new Error(`${type} timeout`)), ms);
            waiters[type]?.push({ pred, res, to });
          }),
          close: () => { try { ws.close(1000, 'test done'); } catch { /* */ } },
        });
      }
      for (const t of ['input_evt', 'input_ack', 'error']) {
        if (f.type !== t) continue;
        const list = waiters[t] || [];
        for (let i = list.length - 1; i >= 0; i--) {
          if (!list[i].pred(f)) continue;
          const w = list.splice(i, 1)[0];
          clearTimeout(w.to); w.res(f);
        }
      }
    });
    ws.on('error', e => { clearTimeout(timer); reject(e); });
  });
}

const sleep = ms => new Promise(r => setTimeout(r, ms));
const PREFIX = `input-test-${Date.now().toString(36)}-`;
const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('busy_timeout = 5000');
const sims = [];
let origDevices = [];

async function main() {
  // 0) snapshot the simulated devices' online + capabilities for restore.
  const before = await rest('huawei', 'GET', '/devices');
  origDevices = (before.json || [])
    .filter(d => ['pixel', 'huawei', 'samsung'].includes(d.id))
    .map(d => ({ id: d.id, online: d.online, capabilities: d.capabilities }));

  const phone = await connectSim('samsung', ['ping', 'input']);
  const desktop = await connectSim('huawei', ['ping', 'input']);
  const denied = await connectSim('pixel', ['ping', 'input']);
  sims.push(phone, desktop, denied);
  await sleep(200);

  // 1) capability persistence: hello caps → devices.capabilities.
  const capsRow = db.prepare('SELECT capabilities FROM devices WHERE id = ?').get('huawei');
  const caps = JSON.parse(capsRow?.capabilities || 'null');
  check('hello caps stored on devices.capabilities', Array.isArray(caps) && caps.includes('input'), caps);

  // 2) relay: input → input_evt at the target, verbatim + from.
  const id1 = `${PREFIX}m1`;
  phone.send({ type: 'input', id: id1, target: 'huawei', kind: 'move', dx: 7, dy: -3 });
  let evt; try { evt = await desktop.wait('input_evt', f => f.id === id1); } catch { evt = null; }
  check('input relayed as input_evt to target', !!evt && evt.from === 'samsung' &&
    evt.kind === 'move' && evt.dx === 7 && evt.dy === -3, evt);
  check('sender gets no echo of its own input', !phone.frames.some(f => f.type === 'input_evt'));

  // 3) input_ack returns to the sender.
  desktop.send({ type: 'input_ack', id: id1, ok: true });
  let ack; try { ack = await phone.wait('input_ack', f => f.id === id1); } catch { ack = null; }
  check('input_ack relayed back to sender', !!ack && ack.ok === true, ack);

  // 4) every kind round-trips with its payload intact.
  const kinds = [
    { kind: 'click', button: 2 },
    { kind: 'scroll', dy: -4 },
    { kind: 'key', key: 'Return', mods: ['ctrl'] },
    { kind: 'text', text: 'hello world' },
  ];
  let kindsOk = true;
  for (let i = 0; i < kinds.length; i++) {
    const id = `${PREFIX}k${i}`;
    phone.send({ type: 'input', id, target: 'huawei', ...kinds[i] });
    let e; try { e = await desktop.wait('input_evt', f => f.id === id); } catch { e = null; }
    const ok = !!e && Object.entries(kinds[i]).every(([k, v]) =>
      JSON.stringify(e[k]) === JSON.stringify(v));
    if (!ok) kindsOk = false;
    desktop.send({ type: 'input_ack', id, ok: true });
  }
  check('all kinds (click/scroll/key/text) relay verbatim', kindsOk);

  // 5) ACL deny pixel→huawei: error frame, no relay, no ack.
  const id5 = `${PREFIX}deny`;
  denied.send({ type: 'input', id: id5, target: 'huawei', kind: 'click', button: 1 });
  let derr; try { derr = await denied.wait('error', f => f.code === 'input_denied'); } catch { derr = null; }
  check('ACL deny pixel→huawei rejected with error frame', !!derr && derr.code === 'input_denied', derr);
  await sleep(300);
  check('denied input never reaches target', !desktop.frames.some(f => f.id === id5));
  check('denied input produces no ack', !denied.frames.some(f => f.type === 'input_ack' && f.id === id5));

  // 6) unknown kind → error frame, socket survives.
  const id6 = `${PREFIX}bad`;
  phone.send({ type: 'input', id: id6, target: 'huawei', kind: 'teleport', dx: 1, dy: 1 });
  let berr; try { berr = await phone.wait('error', f => f.code === 'bad_input'); } catch { berr = null; }
  check('unknown kind → error frame', !!berr && berr.code === 'bad_input', berr);
  check('socket survives after bad input', phone.ws.readyState === WebSocket.OPEN);
  const id7 = `${PREFIX}after`;
  phone.send({ type: 'input', id: id7, target: 'huawei', kind: 'click', button: 1 });
  let after; try { after = await desktop.wait('input_evt', f => f.id === id7); } catch { after = null; }
  check('session usable after bad input', !!after && after.kind === 'click');

  // 7) target offline → ack ok:false with error.
  const id8 = `${PREFIX}off`;
  denied.close();
  await sleep(300);
  phone.send({ type: 'input', id: id8, target: 'pixel', kind: 'move', dx: 1, dy: 1 });
  let off; try { off = await phone.wait('input_ack', f => f.id === id8); } catch { off = null; }
  check('target offline → input_ack ok:false', !!off && off.ok === false &&
    /offline/.test(off.error || ''), off);
}

async function cleanup() {
  for (const s of sims) s.close();
  await sleep(300);
  for (const d of origDevices) {
    db.prepare('UPDATE devices SET online = ?, capabilities = ? WHERE id = ?')
      .run(d.online, d.capabilities == null ? null : JSON.stringify(d.capabilities), d.id);
  }
  db.close();
}

try {
  await main();
} catch (e) {
  check('test harness completed', false, { error: String(e?.message || e) });
} finally {
  await cleanup();
}
console.log(JSON.stringify({ ok: failed === 0, passed: results.filter(r => r.ok).length, failed }));
process.exit(failed === 0 ? 0 : 1);
