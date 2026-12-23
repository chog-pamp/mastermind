#!/usr/bin/env node
// Task 3.4 (v0.17.0) — live test for IMAGE CLIPBOARD + MEDIA CONTROLS.
//
// Covers:
//   A. image clipboard: `clip` with image_b64 (PNG/JPEG, mime from magic
//      bytes) is stored in clip_history, fanned out to the other socket,
//      returned by GET /clips, pinnable, prunable (pinned immune, 50 unpinned
//      kept), deletable; oversized / bad-magic / empty payloads get error
//      frames and the socket stays up.
//   B. media: media_state fan-out + GET /media + validation; media_cmd ACL
//      deny, relay to the target as media_cmd_evt, media_ack routed back to
//      the sender (ok + error cases), offline target, unknown action.
//
// Self-cleaning: snapshots clip_history + cmd_acl + the simulated devices'
// online/capabilities rows and restores them in finally. Uses huawei (sender)
// + samsung (receiver) — both offline inventory devices, so no live client is
// disturbed. Local direct WS auth: x-mind-proxy + x-client-cn (the same
// identity the hub accepts from Caddy). Secret is read from .env, never printed.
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

// --- simulated device socket: collects every frame, generic waiters ---------
function connectSim(device) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WSURL, {
      headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
    });
    const frames = [];
    const waiters = [];
    const timer = setTimeout(() => reject(new Error(`hello timeout for ${device}`)), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps: ['ping'] })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      frames.push(f);
      for (let i = waiters.length - 1; i >= 0; i--) {
        if (waiters[i].pred(f)) {
          const w = waiters.splice(i, 1)[0];
          clearTimeout(w.to); w.res(f);
        }
      }
      if (f.type === 'hello_ok') {
        clearTimeout(timer);
        ws.send(JSON.stringify({ type: 'hb', battery: 80, charging: false, screen: true }));
        resolve({
          device, ws, frames,
          send: o => ws.send(JSON.stringify(o)),
          waitFrame: (pred, ms = 6000) => new Promise((res, rej) => {
            const hit = frames.find(pred);
            if (hit) return res(hit);
            const to = setTimeout(() => rej(new Error('frame timeout')), ms);
            waiters.push({ pred, res, to });
          }),
          close: () => { try { ws.close(1000, 'test done'); } catch { /* */ } },
        });
      }
    });
    ws.on('error', e => { clearTimeout(timer); reject(e); });
  });
}

const sleep = ms => new Promise(r => setTimeout(r, ms));
const PREFIX = `mc-test-${Date.now().toString(36)}-`;
const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('busy_timeout = 5000');
const sims = [];

// Valid 1x1 PNG + a minimal JPEG (magic bytes ff d8 ff e0 + filler).
const PNG_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';
const JPEG_B64 = Buffer.concat([
  Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10]), Buffer.from('JFIF\0'), Buffer.alloc(64, 7),
]).toString('base64');

let clipSnap = [];
let aclSnap = [];
let devSnap = [];

async function main() {
  // 0) snapshot everything we may disturb.
  clipSnap = db.prepare('SELECT rowid AS _rowid, * FROM clip_history ORDER BY rowid').all();
  aclSnap = db.prepare('SELECT * FROM cmd_acl').all();
  devSnap = db.prepare('SELECT id, online, capabilities, app_version FROM devices').all();

  const sender = await connectSim('huawei');
  const receiver = await connectSim('samsung');
  sims.push(sender, receiver);
  await sleep(400); // let catch-up frames (clip + media) land

  // --- frame order HARD RULE ------------------------------------------------
  const types = receiver.frames.map(f => f.type);
  const iPresets = types.indexOf('presets');
  const iActions = types.indexOf('actions');
  const iClip = types.indexOf('clip');
  check('hello_ok is the FIRST frame', types[0] === 'hello_ok', { first: types[0] });
  check('frame order hello_ok → presets → actions → clip',
    iPresets > 0 && iActions > iPresets && (iClip === -1 || iClip > iActions),
    { types: types.slice(0, 6) });

  // ==========================================================================
  // A. IMAGE CLIPBOARD
  // ==========================================================================
  const imgId = `${PREFIX}img1`;
  sender.send({ type: 'clip', id: imgId, image_b64: PNG_B64 });
  let fan; try { fan = await receiver.waitFrame(f => f.type === 'clip' && f.id === imgId); } catch { fan = null; }
  check('image clip fanned out to the other socket', !!fan && fan.from === 'huawei' &&
    fan.image_mime === 'image/png' && fan.image_b64 === PNG_B64 && fan.text === '', fan && {
      from: fan.from, mime: fan.image_mime, text: fan.text, b64len: fan.image_b64?.length,
    });
  check('sender never receives its own image clip',
    !sender.frames.some(f => f.type === 'clip' && f.id === imgId));

  const row = db.prepare('SELECT * FROM clip_history WHERE id = ?').get(imgId);
  check('image clip stored in clip_history (mime from magic bytes)',
    !!row && row.from_device === 'huawei' && row.image_mime === 'image/png' &&
    row.image_b64 === PNG_B64 && row.text === '', row && {
      from: row.from_device, mime: row.image_mime, text: row.text,
    });

  const list = await rest('samsung', 'GET', '/clips');
  const got = (list.json?.clips || []).find(c => c.id === imgId);
  check('GET /clips includes the image clip (any device auth)',
    list.status === 200 && !!got && got.image_mime === 'image/png' &&
    got.image_b64 === PNG_B64 && got.pinned === false, got && {
      mime: got.image_mime, b64len: got.image_b64?.length,
    });

  // image + caption text together; JPEG mime from magic bytes
  const capId = `${PREFIX}img2`;
  sender.send({ type: 'clip', id: capId, text: 'caption', image_b64: JPEG_B64 });
  let fanCap; try { fanCap = await receiver.waitFrame(f => f.type === 'clip' && f.id === capId); } catch { fanCap = null; }
  const capRow = db.prepare('SELECT * FROM clip_history WHERE id = ?').get(capId);
  check('image+text clip: JPEG mime detected, both stored and fanned',
    !!fanCap && fanCap.image_mime === 'image/jpeg' && fanCap.text === 'caption' &&
    fanCap.image_b64 === JPEG_B64 && !!capRow && capRow.text === 'caption',
    fanCap && { mime: fanCap.image_mime, text: fanCap.text });

  // pin the PNG image clip → pinned first in GET /clips
  const pin = await rest('samsung', 'POST', `/clips/${imgId}/pin`, {});
  check('POST /clips/:id/pin pins an image clip', pin.status === 200 && pin.json?.pinned === true, pin.json);
  const afterPin = await rest('huawei', 'GET', '/clips');
  const firstPinned = (afterPin.json?.clips || []).filter(c => c.pinned);
  check('pinned image clip is returned pinned + pinned rows sort first',
    firstPinned.some(c => c.id === imgId) && afterPin.json.clips[0].pinned === true);

  // size cap: ~2.1 MB decoded PNG → clip_image_too_large
  const big = Buffer.concat([
    Buffer.from(PNG_B64, 'base64').subarray(0, 8), Buffer.alloc(2 * 1024 * 1024 + 64, 1),
  ]).toString('base64');
  sender.send({ type: 'clip', id: `${PREFIX}big`, image_b64: big });
  let bigErr; try { bigErr = await sender.waitFrame(f => f.type === 'error' && f.code === 'clip_image_too_large'); } catch { bigErr = null; }
  check('oversized image (2 MB decoded cap) → clip_image_too_large, no row',
    !!bigErr && !db.prepare('SELECT 1 FROM clip_history WHERE id = ?').get(`${PREFIX}big`), bigErr);
  check('socket stays open after oversized image', sender.ws.readyState === WebSocket.OPEN);

  // bad magic → bad_clip_image
  sender.send({ type: 'clip', id: `${PREFIX}bad`, image_b64: Buffer.from('not an image').toString('base64') });
  let badErr; try { badErr = await sender.waitFrame(f => f.type === 'error' && f.code === 'bad_clip_image'); } catch { badErr = null; }
  check('non-PNG/JPEG image → bad_clip_image', !!badErr && !db.prepare('SELECT 1 FROM clip_history WHERE id = ?').get(`${PREFIX}bad`), badErr);

  // empty clip → bad_clip
  sender.send({ type: 'clip', id: `${PREFIX}empty` });
  let emptyErr; try { emptyErr = await sender.waitFrame(f => f.type === 'error' && f.code === 'bad_clip'); } catch { emptyErr = null; }
  check('empty clip (no text, no image) → bad_clip', !!emptyErr, emptyErr);

  // prune: 55 text clips → pinned image survives, 50 unpinned kept
  for (let i = 0; i < 55; i++) {
    sender.send({ type: 'clip', id: `${PREFIX}t${i}`, text: `prune-${i}` });
  }
  let pruned = false;
  for (let i = 0; i < 80 && !pruned; i++) {
    await sleep(200);
    pruned = !!db.prepare('SELECT 1 FROM clip_history WHERE id = ?').get(`${PREFIX}t54`);
  }
  await sleep(300);
  const unpinned = db.prepare('SELECT COUNT(*) AS n FROM clip_history WHERE pinned = 0').get().n;
  const pinnedRow = db.prepare('SELECT 1 FROM clip_history WHERE id = ?').get(imgId);
  const oldText = db.prepare('SELECT 1 FROM clip_history WHERE id = ?').get(`${PREFIX}t0`);
  check('prune keeps 50 unpinned, pinned image immune',
    pruned && unpinned === 50 && !!pinnedRow && !oldText, { unpinned, pinned: !!pinnedRow, old: !!oldText });

  // delete the pinned image clip → gone
  const del = await rest('samsung', 'DELETE', `/clips/${imgId}`);
  check('DELETE /clips/:id removes an image clip',
    del.status === 200 && !db.prepare('SELECT 1 FROM clip_history WHERE id = ?').get(imgId), del.json);

  // ==========================================================================
  // B. MEDIA CONTROLS
  // ==========================================================================
  const mts = Date.now();
  sender.send({ type: 'media_state', app: 'Spotify', title: 'Song One', artist: 'Artist One', playing: true, ts: mts });
  let mfan; try { mfan = await receiver.waitFrame(f => f.type === 'media_state' && f.title === 'Song One'); } catch { mfan = null; }
  check('media_state fanned out to the other socket',
    !!mfan && mfan.from === 'huawei' && mfan.app === 'Spotify' && mfan.artist === 'Artist One' &&
    mfan.playing === true && mfan.ts === mts, mfan);
  check('sender never receives its own media_state',
    !sender.frames.some(f => f.type === 'media_state' && f.from === 'huawei' && f.title === 'Song One'));

  const mediaRest = await rest('samsung', 'GET', '/media');
  const mrow = (mediaRest.json?.media || []).find(m => m.from_device === 'huawei');
  check('GET /media returns the latest state (any device auth)',
    mediaRest.status === 200 && !!mrow && mrow.app === 'Spotify' && mrow.title === 'Song One' &&
    mrow.artist === 'Artist One' && mrow.playing === true && mrow.online === true, mrow);
  const mediaUnauth = await fetch(BASE + '/media');
  check('GET /media without device auth → 401/403', [401, 403].includes(mediaUnauth.status),
    { status: mediaUnauth.status });

  // update: pause state replaces the latest
  sender.send({ type: 'media_state', app: 'Spotify', title: 'Song One', artist: 'Artist One', playing: false, ts: mts + 1 });
  let mfan2; try { mfan2 = await receiver.waitFrame(f => f.type === 'media_state' && f.title === 'Song One' && f.playing === false); } catch { mfan2 = null; }
  const mediaRest2 = await rest('huawei', 'GET', '/media');
  const mrow2 = (mediaRest2.json?.media || []).find(m => m.from_device === 'huawei');
  check('media_state update replaces the latest per device', !!mfan2 && mrow2?.playing === false && mrow2?.ts === mts + 1, mrow2);

  // bad media_state → error frame
  sender.send({ type: 'media_state', app: '', title: 'x' });
  let mbad; try { mbad = await sender.waitFrame(f => f.type === 'error' && f.code === 'bad_media_state'); } catch { mbad = null; }
  check('bad media_state (empty app) → error frame', !!mbad, mbad);

  // media_cmd: unknown action → bad_media_cmd
  sender.send({ type: 'media_cmd', id: `${PREFIX}cmdbad`, target: 'samsung', action: 'rewind' });
  let cbad; try { cbad = await sender.waitFrame(f => f.type === 'error' && f.code === 'bad_media_cmd'); } catch { cbad = null; }
  check('media_cmd with unknown action → bad_media_cmd', !!cbad, cbad);

  // media_cmd: ACL deny (explicit allowed=0 row)
  db.prepare('INSERT OR REPLACE INTO cmd_acl (source_device, target_device, allowed) VALUES (?, ?, 0)')
    .run('huawei', 'samsung');
  sender.send({ type: 'media_cmd', id: `${PREFIX}deny`, target: 'samsung', action: 'pause' });
  let deny; try { deny = await sender.waitFrame(f => f.type === 'error' && f.code === 'media_denied'); } catch { deny = null; }
  await sleep(300);
  check('media_cmd denied by cmd_acl → media_denied, nothing relayed',
    !!deny && !receiver.frames.some(f => f.type === 'media_cmd_evt' && f.id === `${PREFIX}deny`), deny);
  db.prepare('DELETE FROM cmd_acl WHERE source_device = ? AND target_device = ?').run('huawei', 'samsung');

  // media_cmd relay: sender → hub → target media_cmd_evt → target media_ack → sender
  const cmdId = `${PREFIX}cmd1`;
  sender.send({ type: 'media_cmd', id: cmdId, target: 'samsung', action: 'pause' });
  let evt; try { evt = await receiver.waitFrame(f => f.type === 'media_cmd_evt' && f.id === cmdId); } catch { evt = null; }
  check('media_cmd relayed to the target as media_cmd_evt',
    !!evt && evt.from === 'huawei' && evt.action === 'pause', evt);
  receiver.send({ type: 'media_ack', id: cmdId, ok: true });
  let ack; try { ack = await sender.waitFrame(f => f.type === 'media_ack' && f.id === cmdId); } catch { ack = null; }
  check('media_ack routed back to the sender (ok:true)', !!ack && ack.ok === true, ack);

  // ack ok:false with error text
  const cmdId2 = `${PREFIX}cmd2`;
  sender.send({ type: 'media_cmd', id: cmdId2, target: 'samsung', action: 'next' });
  let evt2; try { evt2 = await receiver.waitFrame(f => f.type === 'media_cmd_evt' && f.id === cmdId2); } catch { evt2 = null; }
  receiver.send({ type: 'media_ack', id: cmdId2, ok: false, error: 'no media session' });
  let ack2; try { ack2 = await sender.waitFrame(f => f.type === 'media_ack' && f.id === cmdId2); } catch { ack2 = null; }
  check('media_ack ok:false + error relayed to the sender',
    !!evt2 && !!ack2 && ack2.ok === false && ack2.error === 'no media session', ack2);

  // offline target → direct media_ack ok:false
  sender.send({ type: 'media_cmd', id: `${PREFIX}off`, target: 'pixel', action: 'play' });
  let off; try { off = await sender.waitFrame(f => f.type === 'media_ack' && f.id === `${PREFIX}off`); } catch { off = null; }
  check('media_cmd to an offline target → media_ack ok:false (offline)',
    !!off && off.ok === false && /offline/.test(off.error || ''), off);

  // a bogus media_ack → unknown_media_ack error, socket stays up
  receiver.send({ type: 'media_ack', id: `${PREFIX}nope`, ok: true });
  let unk; try { unk = await receiver.waitFrame(f => f.type === 'error' && f.code === 'unknown_media_ack'); } catch { unk = null; }
  check('media_ack matching no pending relay → unknown_media_ack', !!unk, unk);

  // close the sender → its media snapshot is dropped (now-playing is ephemeral)
  sender.close();
  await sleep(400);
  const mediaAfter = await rest('samsung', 'GET', '/media');
  check('disconnect drops the device\'s media snapshot',
    !(mediaAfter.json?.media || []).some(m => m.from_device === 'huawei'));
}

try {
  await main();
} catch (e) {
  check('test crashed', false, { error: e.message });
} finally {
  for (const s of sims) { try { s.close(); } catch { /* */ } }
  await sleep(300);
  try {
    // restore clip_history (rowid included so prune ordering is unchanged),
    // cmd_acl and the devices' online/capabilities rows.
    db.exec('DELETE FROM clip_history');
    const ins = db.prepare(`INSERT INTO clip_history
      (rowid, id, from_device, text, image_mime, image_b64, pinned, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?)`);
    for (const r of clipSnap) {
      ins.run(r._rowid, r.id, r.from_device, r.text, r.image_mime ?? null,
        r.image_b64 ?? null, r.pinned ?? 0, r.created_at);
    }
    db.exec('DELETE FROM cmd_acl');
    const insAcl = db.prepare('INSERT INTO cmd_acl (source_device, target_device, allowed) VALUES (?, ?, ?)');
    for (const r of aclSnap) insAcl.run(r.source_device, r.target_device, r.allowed);
    const upd = db.prepare('UPDATE devices SET online = ?, capabilities = ?, app_version = ? WHERE id = ?');
    for (const d of devSnap) upd.run(d.online, d.capabilities, d.app_version, d.id);
  } catch (e) {
    console.log(JSON.stringify({ cleanup_error: e.message }));
  }
  db.close();
  console.log(JSON.stringify({ ok: failed === 0, checks: results.length, failed }));
  process.exit(failed === 0 ? 0 : 1);
}
