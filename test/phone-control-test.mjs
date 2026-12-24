#!/usr/bin/env node
// Task 3.5 (v0.18.0) — live test for PHONE→PHONE CONTROL (protocol v1.12).
// Hub-side with simulated phone source + phone sink sockets (no Android
// device needed): a controller (huawei) subscribes to / drives a target phone
// (samsung) that advertises `screen_src` + `input_sink`.
// Covers: caps gating — screen_sub/input to a target WITHOUT the cap refused
// (screen_no_cap / input_no_cap), cmd_acl deny still wins (pixel→samsung);
// screen_sub to a screen_src target → screen_watch {on:true}, frames relayed
// with from/w/h/ts, unsub → screen_watch {on:false}; absolute input kinds
// tap/longpress/swipe/global/text relayed verbatim as input_evt and their
// input_ack routed back; bad payloads (missing coords, bad action, bad ms,
// unknown kind) rejected with bad_input and the socket survives.
//
// Self-cleaning: restores online flags + capabilities of the simulated
// devices (pixel, huawei, samsung, workstation) and closes every socket.
// Local direct WS auth: x-mind-proxy + x-client-cn.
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
    const waiters = { screen_watch: [], screen_frame: [], input_evt: [], input_ack: [], error: [] };
    const timer = setTimeout(() => reject(new Error(`hello timeout for ${device}`)), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      if (f.type === 'screen_frame') {
        f = { type: 'screen_frame', from: f.from, w: f.w, h: f.h, ts: f.ts, jpegLen: f.jpeg.length };
      }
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
      for (const t of ['screen_watch', 'screen_frame', 'input_evt', 'input_ack', 'error']) {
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
const PREFIX = `phone-test-${Date.now().toString(36)}-`;
const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('busy_timeout = 5000');
const sims = [];
let origDevices = [];

// Hub only validates the base64 string, the size cap and w/h — a marker prefix
// plus filler is enough for a relay test.
const jpegBody = (seq, size = 128) => `F${String(seq).padStart(3, '0')}` + 'A'.repeat(size);

async function main() {
  // 0) snapshot online + capabilities for restore.
  const before = await rest('huawei', 'GET', '/devices');
  origDevices = (before.json || [])
    .filter(d => ['pixel', 'huawei', 'samsung', 'workstation'].includes(d.id))
    .map(d => ({ id: d.id, online: d.online, capabilities: d.capabilities }));

  const controller = await connectSim('huawei', ['ping']);
  const phone = await connectSim('samsung', ['ping', 'screen_src', 'input_sink']);
  const denied = await connectSim('pixel', ['ping']);
  const nocap = await connectSim('workstation', ['ping']);
  sims.push(controller, phone, denied, nocap);
  await sleep(250);

  // 1) caps persistence: the Android-style caps land on devices.capabilities.
  const capsRow = db.prepare('SELECT capabilities FROM devices WHERE id = ?').get('samsung');
  const caps = JSON.parse(capsRow?.capabilities || 'null');
  check('hello caps stored (screen_src + input_sink)',
    Array.isArray(caps) && caps.includes('screen_src') && caps.includes('input_sink'), caps);

  // 2) caps gating: a target WITHOUT screen_src/screen or input_sink/input is
  //    refused and never asked to capture / never receives an input_evt.
  controller.send({ type: 'screen_sub', target: 'workstation' });
  let noCapScreen; try { noCapScreen = await controller.wait('error', f => f.code === 'screen_no_cap'); } catch { noCapScreen = null; }
  check('screen_sub to a target without screen cap → screen_no_cap',
    !!noCapScreen && noCapScreen.code === 'screen_no_cap', noCapScreen);
  await sleep(200);
  check('no-cap target never receives screen_watch', !nocap.frames.some(f => f.type === 'screen_watch'));

  const idNoCap = `${PREFIX}nocap`;
  controller.send({ type: 'input', id: idNoCap, target: 'workstation', kind: 'tap', x: 10, y: 20 });
  let noCapInput; try { noCapInput = await controller.wait('error', f => f.code === 'input_no_cap'); } catch { noCapInput = null; }
  check('input to a target without input cap → input_no_cap',
    !!noCapInput && noCapInput.code === 'input_no_cap', noCapInput);
  await sleep(200);
  check('no-cap target never receives input_evt', !nocap.frames.some(f => f.id === idNoCap));

  // 3) ACL deny still wins over a valid cap (pixel→samsung is allowed=0).
  denied.send({ type: 'screen_sub', target: 'samsung' });
  let denyScreen; try { denyScreen = await denied.wait('error', f => f.code === 'screen_denied'); } catch { denyScreen = null; }
  check('ACL deny pixel→samsung (screen_sub) → screen_denied',
    !!denyScreen && denyScreen.code === 'screen_denied', denyScreen);
  const idDeny = `${PREFIX}deny`;
  denied.send({ type: 'input', id: idDeny, target: 'samsung', kind: 'tap', x: 1, y: 2 });
  let denyInput; try { denyInput = await denied.wait('error', f => f.code === 'input_denied'); } catch { denyInput = null; }
  check('ACL deny pixel→samsung (input) → input_denied',
    !!denyInput && denyInput.code === 'input_denied', denyInput);
  await sleep(200);
  check('denied screen_sub/input never reach the target',
    !phone.frames.some(f => f.type === 'screen_watch' || f.id === idDeny));

  // 4) screen_sub to a screen_src target → watch on, frames relayed.
  controller.send({ type: 'screen_sub', target: 'samsung' });
  let watchOn; try { watchOn = await phone.wait('screen_watch', f => f.on === true); } catch { watchOn = null; }
  check('screen_sub to screen_src target → screen_watch {on:true}',
    !!watchOn && watchOn.on === true, watchOn);

  const t1 = 1700000005000;
  phone.send({ type: 'screen_frame', jpeg: jpegBody(1, 512), w: 576, h: 1280, ts: t1 });
  let fr; try { fr = await controller.wait('screen_frame', f => f.ts === t1); } catch { fr = null; }
  check('phone screen_frame relayed to controller (from/w/h/ts)',
    !!fr && fr.from === 'samsung' && fr.w === 576 && fr.h === 1280 && fr.ts === t1 &&
    fr.jpegLen === jpegBody(1, 512).length, fr);
  check('source phone gets no echo of its own frame',
    !phone.frames.some(f => f.type === 'screen_frame'));

  // 5) absolute input kinds: relayed verbatim as input_evt + acked back.
  const kinds = [
    { kind: 'tap', x: 100, y: 200 },
    { kind: 'longpress', x: 120, y: 220 },
    { kind: 'swipe', x1: 10, y1: 20, x2: 30, y2: 40, ms: 250 },
    { kind: 'global', action: 'back' },
    { kind: 'text', text: 'hello phone' },
  ];
  let kindsOk = true;
  let acksOk = true;
  for (let i = 0; i < kinds.length; i++) {
    const id = `${PREFIX}k${i}`;
    controller.send({ type: 'input', id, target: 'samsung', ...kinds[i] });
    let e; try { e = await phone.wait('input_evt', f => f.id === id); } catch { e = null; }
    const ok = !!e && e.from === 'huawei' &&
      Object.entries(kinds[i]).every(([k, v]) => JSON.stringify(e[k]) === JSON.stringify(v));
    if (!ok) { kindsOk = false; console.log(JSON.stringify({ mismatch: kinds[i], evt: e })); }
    phone.send({ type: 'input_ack', id, ok: true });
    let a; try { a = await controller.wait('input_ack', f => f.id === id); } catch { a = null; }
    if (!a || a.ok !== true) acksOk = false;
  }
  check('tap/longpress/swipe/global/text relayed verbatim', kindsOk);
  check('input_ack routed back to the controller for every kind', acksOk);

  // 6) the sink can reject with ok:false + error (e.g. no focused field).
  const idFail = `${PREFIX}fail`;
  controller.send({ type: 'input', id: idFail, target: 'samsung', kind: 'text', text: 'x' });
  let fe; try { fe = await phone.wait('input_evt', f => f.id === idFail); } catch { fe = null; }
  check('text input_evt reaches the sink', !!fe && fe.kind === 'text');
  phone.send({ type: 'input_ack', id: idFail, ok: false, error: 'no focused input field' });
  let fa; try { fa = await controller.wait('input_ack', f => f.id === idFail); } catch { fa = null; }
  check('ok:false ack + error routed back', !!fa && fa.ok === false && /no focused/.test(fa.error || ''), fa);

  // 7) bad payloads → bad_input, socket survives, no relay.
  const bads = [
    { kind: 'tap', x: 10 },
    { kind: 'longpress', x: -1, y: 5 },
    { kind: 'swipe', x1: 1, y1: 2, x2: 3, y2: 4, ms: 0 },
    { kind: 'global', action: 'menu' },
    { kind: 'teleport', x: 1, y: 2 },
  ];
  let badOk = true;
  for (let i = 0; i < bads.length; i++) {
    const id = `${PREFIX}bad${i}`;
    controller.send({ type: 'input', id, target: 'samsung', ...bads[i] });
    let err; try { err = await controller.wait('error', f => f.code === 'bad_input'); } catch { err = null; }
    if (!err || phone.frames.some(f => f.id === id)) badOk = false;
  }
  check('invalid absolute payloads rejected (bad_input, never relayed)', badOk);
  check('controller socket survives bad inputs', controller.ws.readyState === WebSocket.OPEN);

  // 8) unsubscribe → watch off, no more frames.
  controller.send({ type: 'screen_unsub', target: 'samsung' });
  let watchOff; try { watchOff = await phone.wait('screen_watch', f => f.on === false); } catch { watchOff = null; }
  check('screen_unsub → target gets screen_watch {on:false}', !!watchOff && watchOff.on === false, watchOff);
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
