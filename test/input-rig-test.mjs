#!/usr/bin/env node
// Task 3.2 (v0.15.0) — rig-side INPUT INJECTION check (XTEST path).
// Prerequisite: an X server (Xvfb :60) with a window (xterm) AND a client
// instance running as the target device with MIND_INPUT_BACKEND=xtest.
// This script acts as a simulated PHONE: it sends input frames through the
// hub to `rig`, waits for input_ack, and verifies the injection with xdotool
// (pointer location) and by reading typed text out of the xterm window.
//
// Usage: DISPLAY=:60 node test/input-rig-test.mjs   (TARGET=rig, XTERM_TITLE)
import WebSocket from 'ws';
import { readFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const BASE = process.env.HUB_HTTP || 'http://127.0.0.1:7020';
const WSURL = process.env.HUB_WS || 'ws://127.0.0.1:7020/ws';
const TARGET = process.env.TARGET || 'rig';
const SENDER = process.env.SENDER || 'samsung';
const DISPLAY = process.env.DISPLAY || ':60';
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
const xdo = (...args) =>
  execFileSync('xdotool', args, { env: { ...process.env, DISPLAY }, encoding: 'utf8' }).trim();

function connect(device) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WSURL, {
      headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
    });
    const frames = [];
    const acks = new Map();
    const waiters = [];
    const timer = setTimeout(() => reject(new Error('hello timeout')), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps: ['ping', 'input'] })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      frames.push(f);
      if (f.type === 'hello_ok') {
        clearTimeout(timer);
        ws.send(JSON.stringify({ type: 'hb', battery: 80, charging: false, screen: true }));
        resolve({
          ws, frames,
          send: o => ws.send(JSON.stringify(o)),
          waitAck: id => new Promise((res, rej) => {
            const hit = frames.find(f => f.type === 'input_ack' && f.id === id);
            if (hit) return res(hit);
            const to = setTimeout(() => rej(new Error(`ack timeout ${id}`)), 8000);
            waiters.push({ id, res, to });
          }),
        });
      }
      if (f.type === 'input_ack') {
        for (let i = waiters.length - 1; i >= 0; i--) {
          if (waiters[i].id !== f.id) continue;
          const w = waiters.splice(i, 1)[0];
          clearTimeout(w.to); w.res(f);
        }
      }
    });
    ws.on('error', e => { clearTimeout(timer); reject(e); });
  });
}

const sleep = ms => new Promise(r => setTimeout(r, ms));
let seq = 0;
const phone = await connect(SENDER);

async function send(fields) {
  const id = `rigtest-${Date.now().toString(36)}-${seq++}`;
  phone.send({ type: 'input', id, target: TARGET, ...fields });
  return phone.waitAck(id);
}

try {
  // 1) pointer move: relative deltas land in getmouselocation.
  const before = xdo('getmouselocation');
  const bx = Number(/x:(\d+)/.exec(before)[1]);
  const by = Number(/y:(\d+)/.exec(before)[1]);
  const a1 = await send({ kind: 'move', dx: 60, dy: 25 });
  await sleep(150);
  const after = xdo('getmouselocation');
  const ax = Number(/x:(\d+)/.exec(after)[1]);
  const ay = Number(/y:(\d+)/.exec(after)[1]);
  check('move injected (xdotool location moved by delta)', a1.ok === true &&
    ax - bx === 60 && ay - by === 25, { before: { bx, by }, after: { ax, ay }, ack: a1 });

  // 2) click + scroll + key accepted (ack ok) — XTEST injection.
  const a2 = await send({ kind: 'click', button: 1 });
  check('click injected (ack ok)', a2.ok === true, a2);
  const a3 = await send({ kind: 'scroll', dy: -2 });
  check('scroll injected (ack ok)', a3.ok === true, a3);

  // 3) text + Return: focus the xterm window, type an echo command, and
  //    verify the shell executed it (proves text + Return key injection).
  const outFile = '/tmp/mm-input-echo';
  try { execFileSync('rm', ['-f', outFile]); } catch { /* */ }
  let win = '';
  try { win = xdo('search', '--class', 'xterm'); } catch { /* none */ }
  if (win) {
    const wid = win.split('\n')[0];
    xdo('windowfocus', '--sync', wid);
    await sleep(300);
    const marker = 'mm-injected-' + Date.now().toString(36);
    const a4 = await send({ kind: 'text', text: `echo ${marker} > ${outFile}` });
    await sleep(200);
    const a5 = await send({ kind: 'key', key: 'Return' });
    let got = '';
    for (let i = 0; i < 20 && !got.includes(marker); i++) {
      await sleep(150);
      try { got = readFileSync(outFile, 'utf8'); } catch { /* not yet */ }
    }
    check('text+key injected into focused xterm', a4.ok === true && a5.ok === true &&
      got.trim() === marker, { a4, a5, got: got.trim(), marker });
  } else {
    check('xterm window found for text verification', false);
  }

  // 4) unknown key name → ack ok:false with error (injection refused).
  const a6 = await send({ kind: 'key', key: 'NotARealKey' });
  check('unknown key → ack ok:false with error', a6.ok === false && !!a6.error, a6);
} catch (e) {
  check('rig injection harness completed', false, { error: String(e?.message || e) });
} finally {
  try { phone.ws.close(1000, 'done'); } catch { /* */ }
}
console.log(JSON.stringify({ ok: failed === 0, passed: results.filter(r => r.ok).length, failed }));
process.exit(failed === 0 ? 0 : 1);
