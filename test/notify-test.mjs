#!/usr/bin/env node
// Task 3.1 (v0.14.0) — live test for the NOTIFICATION MIRROR.
// Covers: simulated device WS sends notify_evt → stored in DB → GET
// /notifications returns it (any device auth) → a second simulated socket
// receives the fan-out frame { from, app, title, text, ts } → prune keeps the
// 200 newest → unknown-frame tolerance (hub answers error, socket stays up).
//
// Self-cleaning: deletes every row it inserted and restores the simulated
// devices' online flags. Uses huawei (sender) + samsung (receiver) — both
// offline inventory devices, so no live client is disturbed.
//
// Local direct WS auth: x-mind-proxy (the Caddy-only secret) + x-client-cn —
// the same identity the hub accepts from Caddy. Secret is read from .env and
// never printed.
import WebSocket from 'ws';
import Database from 'better-sqlite3';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';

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

// --- simulated device socket: collects handshake frames, tracks notify_evt -
function connectSim(device) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WSURL, {
      headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
    });
    const frames = [];
    const notifies = [];
    const notifWaiters = [];
    const errorWaiters = [];
    const timer = setTimeout(() => reject(new Error(`hello timeout for ${device}`)), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps: ['ping'] })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      frames.push(f);
      if (f.type === 'hello_ok') {
        clearTimeout(timer);
        ws.send(JSON.stringify({ type: 'hb', battery: 80, charging: false, screen: true }));
        resolve({
          device, ws, frames, notifies,
          send: o => ws.send(JSON.stringify(o)),
          waitNotify: (pred, ms = 5000) => new Promise((res, rej) => {
            const hit = notifies.find(pred);
            if (hit) return res(hit);
            const to = setTimeout(() => { rej(new Error('notify_evt timeout')); }, ms);
            notifWaiters.push({ pred, res, to });
          }),
          waitError: (pred = () => true, ms = 5000) => new Promise((res, rej) => {
            const hit = frames.find(f => f.type === 'error' && pred(f));
            if (hit) return res(hit);
            const to = setTimeout(() => { rej(new Error('error frame timeout')); }, ms);
            errorWaiters.push({ pred, res, to });
          }),
          close: () => { try { ws.close(1000, 'test done'); } catch { /* */ } },
        });
      }
      if (f.type === 'notify_evt') {
        notifies.push(f);
        for (let i = notifWaiters.length - 1; i >= 0; i--) {
          if (notifWaiters[i].pred(f)) {
            const w = notifWaiters.splice(i, 1)[0];
            clearTimeout(w.to); w.res(f);
          }
        }
      }
      if (f.type === 'error') {
        for (let i = errorWaiters.length - 1; i >= 0; i--) {
          if (!errorWaiters[i].pred(f)) continue;
          const w = errorWaiters.splice(i, 1)[0];
          clearTimeout(w.to); w.res(f);
        }
      }
    });
    ws.on('error', e => { clearTimeout(timer); reject(e); });
  });
}

const sleep = ms => new Promise(r => setTimeout(r, ms));
const PREFIX = `notify-test-${Date.now().toString(36)}-`;
const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('busy_timeout = 5000');
const sims = [];
let origOnline = {};

async function main() {
  // 0) original online flags for the two simulated devices (restored at end).
  const devBefore = await rest('huawei', 'GET', '/devices');
  origOnline = {};
  for (const d of devBefore.json || []) {
    if (d.id === 'huawei' || d.id === 'samsung') origOnline[d.id] = d.online;
  }

  const sender = await connectSim('huawei');
  const receiver = await connectSim('samsung');
  sims.push(sender, receiver);
  const ts = Date.now();
  const idA = `${PREFIX}A`;

  // 1) sender mirrors one notification → receiver gets the fan-out frame.
  sender.send({ type: 'notify_evt', id: idA, app: 'TestApp', title: 'Test title', text: 'hello mirror', ts });
  let fan;
  try {
    fan = await receiver.waitNotify(f => f.app === 'TestApp' && f.title === 'Test title');
  } catch (e) { fan = null; }
  check('fan-out notify_evt reaches the other device', !!fan && fan.from === 'huawei' &&
    fan.text === 'hello mirror' && fan.ts === ts, fan);
  check('sender never receives its own notify_evt', !sender.notifies.some(f => f.app === 'TestApp'));

  // 2) stored in DB + GET /notifications (any device auth).
  const row = db.prepare('SELECT * FROM notifications WHERE id = ?').get(idA);
  check('stored in notifications table', !!row && row.from_device === 'huawei' &&
    row.app === 'TestApp' && row.text === 'hello mirror' && row.ts === ts, row);
  const asReceiver = await rest('samsung', 'GET', '/notifications');
  const got = (asReceiver.json?.notifications || []).find(n => n.id === idA);
  check('GET /notifications returns it (receiver auth)', asReceiver.status === 200 &&
    !!got && got.from_device === 'huawei' && got.ts === ts, got);
  const asSender = await rest('huawei', 'GET', '/notifications');
  check('GET /notifications any device auth (sender)', asSender.status === 200 &&
    (asSender.json?.notifications || []).some(n => n.id === idA));
  const unauth = await fetch(BASE + '/notifications');
  check('GET /notifications without device auth → 401/403', [401, 403].includes(unauth.status),
    { status: unauth.status });

  // 3) unknown frame type: hub answers error, connection stays up.
  const errWait = sender.waitError(f => f.code === 'bad_type');
  sender.send({ type: 'totally_unknown_v99_probe', foo: 1 });
  let err; try { err = await errWait; } catch { err = null; }
  check('unknown frame → error frame, socket stays open', !!err &&
    err.code === 'bad_type' && sender.ws.readyState === WebSocket.OPEN, err);
  const idB = `${PREFIX}B`;
  sender.send({ type: 'notify_evt', id: idB, app: 'TestApp', title: 'After unknown', text: 'still alive', ts: ts + 1 });
  let fanB; try { fanB = await receiver.waitNotify(f => f.title === 'After unknown'); } catch { fanB = null; }
  check('session usable after unknown frame', !!fanB);

  // 4) prune: 205 more inserts → only the 200 newest survive.
  const base = ts + 10_000;
  for (let i = 0; i < 205; i++) {
    sender.send({
      type: 'notify_evt', id: `${PREFIX}P${i}`, app: 'PruneApp',
      title: `p${i}`, text: 'x', ts: base + i,
    });
  }
  // wait until the newest prune row is stored
  let pruned = false;
  for (let i = 0; i < 60 && !pruned; i++) {
    await sleep(250);
    pruned = !!db.prepare('SELECT 1 FROM notifications WHERE id = ?').get(`${PREFIX}P204`);
  }
  await sleep(400);
  const count = db.prepare('SELECT COUNT(*) AS n FROM notifications').get().n;
  check('prune keeps 200 rows', pruned && count === 200, { count });
  const oldest = db.prepare('SELECT 1 FROM notifications WHERE id = ?').get(`${PREFIX}P0`);
  const newest = db.prepare('SELECT 1 FROM notifications WHERE id = ?').get(`${PREFIX}P204`);
  check('oldest pruned, newest kept', !oldest && !!newest);
  const recent = await rest('samsung', 'GET', '/notifications');
  const list = recent.json?.notifications || [];
  check('GET /notifications caps at 100, newest first',
    list.length === 100 && list[0]?.id === `${PREFIX}P204`, { len: list.length, first: list[0]?.id });

  // 5) bad payload: empty app → error, no row.
  const badWait = sender.waitError(f => f.code === 'bad_notify_evt');
  sender.send({ type: 'notify_evt', app: '', title: 'x', text: 'y', ts: Date.now() });
  let bad; try { bad = await badWait; } catch { bad = null; }
  check('bad notify_evt (empty app) → error frame', !!bad && bad.code === 'bad_notify_evt', bad);
}

try {
  await main();
} catch (e) {
  check('test crashed', false, { error: e.message });
} finally {
  // cleanup: remove every row this test inserted, restore online flags.
  for (const s of sims) { try { s.close(); } catch { /* */ } }
  await sleep(300);
  try {
    db.prepare("DELETE FROM notifications WHERE id LIKE ?").run(PREFIX + '%');
    const upd = db.prepare('UPDATE devices SET online = ? WHERE id = ?');
    for (const [id, on] of Object.entries(origOnline)) upd.run(on, id);
  } catch (e) {
    console.log(JSON.stringify({ cleanup_error: e.message }));
  }
  db.close();
  console.log(JSON.stringify({ ok: failed === 0, checks: results.length, failed }));
  process.exit(failed === 0 ? 0 : 1);
}
