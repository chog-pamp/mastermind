#!/usr/bin/env node
// Task 3.3 (v0.16.0) — rig-side SCREEN CAPTURE check (X11 path).
// Starts (or reuses) Xvfb :60 at 1600x900 with an xterm, runs a real client
// instance as device `huawei` with MIND_SCREEN_BACKEND=x11 + DISPLAY=:60, then
// acts as a simulated PHONE: screen_sub → waits for screen_frame → validates
// the JPEG (magic ff d8 … ff d9, non-trivial size, SOF dimensions, width
// downscaled to 1280, aspect kept), the frame rate (≤5 fps), and that
// screen_unsub stops the capture (screen_watch {on:false} in the client log).
//
// Usage: node test/screen-rig-test.mjs
import WebSocket from 'ws';
import Database from 'better-sqlite3';
import { readFileSync, writeFileSync, mkdtempSync } from 'node:fs';
import { spawn, execFileSync } from 'node:child_process';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { tmpdir } from 'node:os';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const BASE = process.env.HUB_HTTP || 'http://127.0.0.1:7020';
const WSURL = process.env.HUB_WS || 'ws://127.0.0.1:7020/ws';
const TARGET = process.env.TARGET || 'huawei';       // simulated desktop (offline in inventory)
const SENDER = process.env.SENDER || 'samsung';
const DISPLAY = process.env.SCREEN_DISPLAY || ':60';
const CLIENT_BIN = join(ROOT, 'client', 'target', 'release', 'mastermind-client');
const env = readFileSync(join(ROOT, '.env'), 'utf8');
const SECRET = (/^MIND_PROXY_SECRET=(.*)$/m.exec(env) || [])[1]?.trim();
if (!SECRET) { console.log(JSON.stringify({ ok: false, error: 'MIND_PROXY_SECRET missing' })); process.exit(1); }

const results = [];
let failed = 0;
function check(name, cond, detail) {
  results.push({ name, ok: !!cond });
  if (!cond) failed++;
  console.log(JSON.stringify({ check: name, ok: !!cond, ...(detail ? { detail } : {}) }));
}
const sleep = ms => new Promise(r => setTimeout(r, ms));

function displayUp() {
  try {
    execFileSync('xdpyinfo', ['-display', DISPLAY], { stdio: 'ignore' });
    return true;
  } catch { return false; }
}

// --- JPEG validation (SOF0/SOF1/SOF2 marker) ---
function jpegInfo(buf) {
  if (buf.length < 4 || buf[0] !== 0xff || buf[1] !== 0xd8) return null;
  if (!(buf[buf.length - 2] === 0xff && buf[buf.length - 1] === 0xd9)) return null;
  let i = 2;
  while (i + 3 < buf.length) {
    if (buf[i] !== 0xff) { i++; continue; }
    const m = buf[i + 1];
    if (m === 0xd8 || m === 0x01 || (m >= 0xd0 && m <= 0xd7) || m === 0xff) { i += m === 0xff ? 1 : 2; continue; }
    if (m === 0xd9 || m === 0xda) break;
    const len = (buf[i + 2] << 8) | buf[i + 3];
    if (len < 2) return null;
    if ((m === 0xc0 || m === 0xc1 || m === 0xc2 || m === 0xc3) && i + 9 <= buf.length) {
      const h = (buf[i + 5] << 8) | buf[i + 6];
      const w = (buf[i + 7] << 8) | buf[i + 8];
      return { w, h };
    }
    i += 2 + len;
  }
  return null;
}

function connectSim(device, caps) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WSURL, {
      headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
    });
    const frames = [];
    const waiters = { screen_frame: [], error: [] };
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
          wait: (type, pred = () => true, ms = 15000) => new Promise((res, rej) => {
            const hit = frames.find(f => f.type === type && pred(f));
            if (hit) return res(hit);
            const to = setTimeout(() => rej(new Error(`${type} timeout`)), ms);
            waiters[type]?.push({ pred, res, to });
          }),
          close: () => { try { ws.close(1000, 'test done'); } catch { /* */ } },
        });
      }
      for (const t of ['screen_frame', 'error']) {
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

async function main() {
  const db = new Database(join(ROOT, 'data', 'mastermind.db'));
  db.pragma('busy_timeout = 5000');
  const orig = db.prepare('SELECT online, capabilities FROM devices WHERE id = ?').get(TARGET);
  const cleanup = [];
  let client = null, xvfb = null, xterm = null;
  let log = '';
  const dir = mkdtempSync(join(tmpdir(), 'mm-screen-'));

  try {
    // 1) X server at 1600x900 so the ≤1280 downscale is exercised.
    if (!displayUp()) {
      xvfb = spawn('Xvfb', [DISPLAY, '-screen', '0', '1600x900x24', '-nolisten', 'tcp'],
        { stdio: 'ignore', detached: true });
      xvfb.unref();
      cleanup.push(() => { try { process.kill(xvfb.pid, 'SIGTERM'); } catch { /* */ } });
      for (let i = 0; i < 40 && !displayUp(); i++) await sleep(100);
    }
    check('Xvfb display is up', displayUp(), { display: DISPLAY });

    // A window so the screen is not empty.
    xterm = spawn('xterm', ['-display', DISPLAY, '-geometry', '80x24+20+20', '-e', 'sleep', '900'],
      { stdio: 'ignore', detached: true });
    xterm.unref();
    cleanup.push(() => { try { process.kill(xterm.pid, 'SIGTERM'); } catch { /* */ } });
    await sleep(800);

    // 2) a real client instance as TARGET with the X11 capture backend.
    const cfgPath = join(dir, 'client.toml');
    writeFileSync(cfgPath, [
      `hub_url = "${WSURL}"`,
      `device_id = "${TARGET}"`,
      'caps = ["ping", "shell", "pm2"]',
      `cache_path = "${join(dir, 'cache.db')}"`,
      'use_tls = false',
      'tls_for_rest = false',
      `proxy_secret = "${SECRET}"`,
      'shell = "/bin/sh"',
      'cmd_deadline_ms = 20000',
    ].join('\n') + '\n');
    client = spawn(CLIENT_BIN, [cfgPath], {
      env: {
        ...process.env,
        MIND_SCREEN_BACKEND: 'x11',
        DISPLAY,
        MIND_INPUT_BACKEND: 'none',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    client.stdout.on('data', d => { log += d.toString(); });
    client.stderr.on('data', d => { log += d.toString(); });
    cleanup.push(() => { try { client.kill('SIGTERM'); } catch { /* */ } });

    let registered = false;
    for (let i = 0; i < 60 && !registered; i++) {
      await sleep(200);
      registered = /registered as/.test(log);
    }
    check('client instance registered as the target', registered, {
      log: log.split('\n').filter(Boolean).slice(-3),
    });
    check('client detected the X11 capture backend', /screen backend: x11/.test(log), {
      line: (log.match(/\[client\] screen backend:.*/) || [''])[0],
    });
    const capsRow = db.prepare('SELECT capabilities FROM devices WHERE id = ?').get(TARGET);
    const caps = JSON.parse(capsRow?.capabilities || 'null');
    check('hello advertises the `screen` cap', Array.isArray(caps) && caps.includes('screen'), caps);

    // 3) phone subscribes → frames arrive.
    const phone = await connectSim(SENDER, ['ping', 'input']);
    cleanup.push(() => phone.close());
    phone.send({ type: 'screen_sub', target: TARGET });
    let first; try { first = await phone.wait('screen_frame', () => true, 20000); } catch { first = null; }
    check('screen_frame received from the real client', !!first && first.from === TARGET,
      first ? { w: first.w, h: first.h, b64: first.jpeg.length, ts: first.ts } : null);
    if (!first) throw new Error('no screen_frame arrived');

    const bytes = Buffer.from(first.jpeg, 'base64');
    const info = jpegInfo(bytes);
    check('frame is a valid JPEG (ff d8 … ff d9)', !!info, { bytes: bytes.length });
    check('JPEG dimensions match the frame w/h', !!info && info.w === first.w && info.h === first.h,
      { sof: info, frame: { w: first.w, h: first.h } });
    check('width downscaled to 1280 from the 1600x900 screen', info?.w === 1280 && info?.h === 720,
      info);
    check('frame is non-trivial (bytes + base64 cap)', bytes.length > 2000 && first.jpeg.length <= 300 * 1024,
      { bytes: bytes.length, b64: first.jpeg.length });

    // 4) rate: ≤5 fps. Count frames over a 2 s window.
    const t0 = Date.now();
    const before = phone.frames.filter(f => f.type === 'screen_frame').length;
    await sleep(2000);
    const during = phone.frames.filter(f => f.type === 'screen_frame').length - before;
    const elapsed = (Date.now() - t0) / 1000;
    const fps = during / elapsed;
    check('capture rate is ≤5 fps (and actually streaming)', during >= 2 && fps <= 5.6,
      { frames: during, seconds: elapsed, fps: Number(fps.toFixed(2)) });

    // 5) unsubscribe → watch off at the target, no more frames.
    phone.send({ type: 'screen_unsub', target: TARGET });
    await sleep(800);
    const countAtUnsub = phone.frames.filter(f => f.type === 'screen_frame').length;
    await sleep(1200);
    const afterUnsub = phone.frames.filter(f => f.type === 'screen_frame').length;
    check('screen_unsub → target logs screen_watch on=false', /screen_watch on=false/.test(log),
      { line: (log.match(/\[client\] screen_watch on=.*/) || [''])[0] });
    check('no frames after unsubscribe (idle = no capture)', afterUnsub === countAtUnsub,
      { atUnsub: countAtUnsub, after: afterUnsub });

    // 6) re-subscribe works (the client is still alive and captures again).
    phone.send({ type: 'screen_sub', target: TARGET });
    let again; try { again = await phone.wait('screen_frame', f => f.ts > first.ts, 15000); } catch { again = null; }
    check('re-subscribe resumes the stream', !!again, again ? { ts: again.ts, w: again.w } : null);
  } finally {
    for (const fn of cleanup.reverse()) { try { fn(); } catch { /* */ } }
    await sleep(300);
    db.prepare('UPDATE devices SET online = ?, capabilities = ? WHERE id = ?')
      .run(orig?.online ?? 0, orig?.capabilities ?? null, TARGET);
    db.close();
  }
}

try {
  await main();
} catch (e) {
  check('rig screen harness completed', false, { error: String(e?.message || e) });
}
console.log(JSON.stringify({ ok: failed === 0, passed: results.filter(r => r.ok).length, failed }));
process.exit(failed === 0 ? 0 : 1);
