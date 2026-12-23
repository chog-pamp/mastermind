#!/usr/bin/env node
// Task 3.3 (v0.16.0) — live test for SCREEN STREAMING (protocol v1.10).
// Covers: screen_sub ACL deny pixel→huawei (no watch, no frames); subscribe →
// target gets screen_watch {on:true}; target screen_frame → subscriber receives
// it (jpeg/w/h/ts + from), target gets no echo, non-subscribers get nothing;
// drop-oldest under a paused (slow) subscriber — fewer frames arrive and the
// newest one wins; screen_unsub → screen_watch {on:false} + no more frames;
// subscriber socket close cleans up (last subscriber → watch off); oversized
// frame rejected (error frame, socket survives); bad payload rejected; target
// socket close notifies subscribers + screen_sub to an offline target errors.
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
    const frames = [];       // screen_frame entries are stored WITHOUT the jpeg body
    const screenSeqs = [];   // parsed seq markers of received screen frames
    const waiters = { screen_watch: [], error: [], screen_frame: [] };
    const timer = setTimeout(() => reject(new Error(`hello timeout for ${device}`)), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      if (f.type === 'screen_frame') {
        // Test frames carry a 4-char seq marker at the start of the jpeg field.
        const seq = Number(String(f.jpeg || '').slice(1, 4)) || 0;
        screenSeqs.push(seq);
        f = { type: 'screen_frame', from: f.from, w: f.w, h: f.h, ts: f.ts, jpegLen: f.jpeg.length, seq };
      }
      frames.push(f);
      if (f.type === 'hello_ok') {
        clearTimeout(timer);
        ws.send(JSON.stringify({ type: 'hb', battery: 80, charging: false, screen: true }));
        resolve({
          device, ws, frames, screenSeqs,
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
      for (const t of ['screen_watch', 'error', 'screen_frame']) {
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
const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('busy_timeout = 5000');
const sims = [];
let origDevices = [];

// A tiny but structurally valid JPEG (magic + SOF0) is not required by the hub
// — it only checks the base64 string, the size cap and w/h. Use a marker
// prefix + filler so the drop-oldest test can tell frames apart.
const jpegBody = (seq, size = 64) => `F${String(seq).padStart(3, '0')}` + 'A'.repeat(size);
const seqOf = f => Number(String(f.jpeg || '').slice(1, 4)) || 0;

async function main() {
  // 0) snapshot the simulated devices' online + capabilities for restore.
  const before = await rest('huawei', 'GET', '/devices');
  origDevices = (before.json || [])
    .filter(d => ['pixel', 'huawei', 'samsung'].includes(d.id))
    .map(d => ({ id: d.id, online: d.online, capabilities: d.capabilities }));

  const phone = await connectSim('samsung', ['ping', 'input']);
  const desktop = await connectSim('huawei', ['ping', 'screen']);
  const denied = await connectSim('pixel', ['ping', 'input']);
  sims.push(phone, desktop, denied);
  await sleep(200);

  // 1) ACL deny pixel→huawei: error frame, no watch sent to the target.
  denied.send({ type: 'screen_sub', target: 'huawei' });
  let derr; try { derr = await denied.wait('error', f => f.code === 'screen_denied'); } catch { derr = null; }
  check('ACL deny pixel→huawei rejected with error frame', !!derr && derr.code === 'screen_denied', derr);
  await sleep(200);
  check('denied subscriber sends no screen_watch to target',
    !desktop.frames.some(f => f.type === 'screen_watch'));

  // 2) subscribe → the target is told to start capturing.
  phone.send({ type: 'screen_sub', target: 'huawei' });
  let watchOn; try { watchOn = await desktop.wait('screen_watch', f => f.on === true); } catch { watchOn = null; }
  check('screen_sub → target receives screen_watch {on:true}', !!watchOn && watchOn.on === true, watchOn);

  // 3) target frame → subscriber receives it (jpeg/w/h/ts + from).
  const t1 = 1700000001000;
  desktop.send({ type: 'screen_frame', jpeg: jpegBody(1, 256), w: 1280, h: 800, ts: t1 });
  let fr; try { fr = await phone.wait('screen_frame', f => f.seq === 1); } catch { fr = null; }
  check('screen_frame relayed to subscriber with from/w/h/ts',
    !!fr && fr.from === 'huawei' && fr.w === 1280 && fr.h === 800 && fr.ts === t1 &&
    fr.jpegLen === jpegBody(1, 256).length, fr);
  check('target gets no echo of its own frame', !desktop.screenSeqs.includes(1));
  check('non-subscriber receives no frame', denied.screenSeqs.length === 0);

  // 4) drop-oldest: pause the subscriber's socket, blast 60 frames of ~290 KB
  //    (17 MB — far beyond the loopback socket buffers), then resume. The hub
  //    keeps only the newest pending frame per subscriber, so far fewer than
  //    60 arrive and the LAST one must be the newest (seq 60).
  phone.ws._socket.pause();
  const BIG = 'A'.repeat(290 * 1024);
  const N = 60;
  for (let i = 1; i <= N; i++) {
    desktop.send({ type: 'screen_frame', jpeg: `F${String(i).padStart(3, '0')}` + BIG,
      w: 1280, h: 800, ts: t1 + i });
  }
  await sleep(1500);
  phone.ws._socket.resume();
  await sleep(2500);
  const got = phone.screenSeqs.filter(s => s >= 1 && s <= N);
  check('slow subscriber receives fewer frames than sent (drop-oldest)',
    got.length > 0 && got.length < N, { sent: N, received: got.length });
  check('newest frame wins (last received is seq 60)', got.length > 0 && got[got.length - 1] === N,
    { last: got[got.length - 1] });
  check('hub socket survives the burst', phone.ws.readyState === WebSocket.OPEN &&
    desktop.ws.readyState === WebSocket.OPEN);

  // 5) oversized frame → error frame, nothing relayed, socket survives.
  const beforeOversize = phone.screenSeqs.length;
  desktop.send({ type: 'screen_frame', jpeg: 'A'.repeat(300 * 1024 + 1), w: 1280, h: 800 });
  let oerr; try { oerr = await desktop.wait('error', f => f.code === 'screen_frame_too_large'); } catch { oerr = null; }
  check('oversized screen_frame rejected with error frame', !!oerr && oerr.code === 'screen_frame_too_large', oerr);
  await sleep(200);
  check('oversized frame never reaches the subscriber', phone.screenSeqs.length === beforeOversize);

  // 6) bad payload (missing w/h) → error frame, socket survives.
  desktop.send({ type: 'screen_frame', jpeg: jpegBody(2, 64) });
  let berr; try { berr = await desktop.wait('error', f => f.code === 'bad_screen_frame'); } catch { berr = null; }
  check('screen_frame without w/h → bad_screen_frame', !!berr && berr.code === 'bad_screen_frame', berr);
  check('target socket survives after bad frames', desktop.ws.readyState === WebSocket.OPEN);

  // 7) unsubscribe → target gets screen_watch {on:false}; no more frames.
  phone.send({ type: 'screen_unsub', target: 'huawei' });
  let watchOff; try { watchOff = await desktop.wait('screen_watch', f => f.on === false); } catch { watchOff = null; }
  check('screen_unsub → target receives screen_watch {on:false}', !!watchOff && watchOff.on === false, watchOff);
  const beforeUnsub = phone.screenSeqs.length;
  desktop.send({ type: 'screen_frame', jpeg: jpegBody(3, 64), w: 640, h: 480, ts: t1 + 999 });
  await sleep(400);
  check('no frames relayed after unsubscribe', phone.screenSeqs.length === beforeUnsub);

  // 8) subscriber socket close cleans up: re-subscribe, then close the phone
  //    → the target gets screen_watch {on:false} (last subscriber gone).
  phone.send({ type: 'screen_sub', target: 'huawei' });
  await sleep(300);
  const watchCount = desktop.frames.filter(f => f.type === 'screen_watch' && f.on === true).length;
  phone.close();
  let closedOff; try {
    closedOff = await desktop.wait('screen_watch', f => f.on === false, 4000);
  } catch { closedOff = null; }
  check('subscriber socket close → target gets screen_watch {on:false}',
    !!closedOff && watchCount >= 2, { watchOnCount: watchCount });

  // 9) target close → remaining subscribers are told; a later screen_sub to the
  //    offline target errors.
  const phone2 = await connectSim('samsung', ['ping', 'input']);
  sims.push(phone2);
  await sleep(150);
  phone2.send({ type: 'screen_sub', target: 'huawei' });
  await sleep(300);
  desktop.close();
  let offErr; try { offErr = await phone2.wait('error', f => f.code === 'screen_target_offline'); } catch { offErr = null; }
  check('target socket close notifies subscribers (screen_target_offline)',
    !!offErr && offErr.code === 'screen_target_offline', offErr);
  await sleep(300);
  phone2.send({ type: 'screen_sub', target: 'huawei' });
  let subErr; try { subErr = await phone2.wait('error', f => f.code === 'screen_target_offline' && f !== offErr); } catch { subErr = null; }
  check('screen_sub to an offline target errors', !!subErr && subErr.code === 'screen_target_offline', subErr);

  // 10) caps persistence: hello caps → devices.capabilities carries `screen`.
  const capsRow = db.prepare('SELECT capabilities FROM devices WHERE id = ?').get('huawei');
  const caps = JSON.parse(capsRow?.capabilities || 'null');
  check('hello caps stored on devices.capabilities (screen)', Array.isArray(caps) && caps.includes('screen'), caps);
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
