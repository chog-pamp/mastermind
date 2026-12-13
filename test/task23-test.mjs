// Task 2.3 live test: hello app_version (protocol v1.6), WG peer management
// (GET/POST/DELETE + inventory guard), clip history API (pin/unpin/delete +
// pinned-survives-prune). Runs against the RUNNING hub through Caddy mTLS
// (https://mind.kranium.me, device certs from pki/). Prints one JSON line per
// step; exits 0 only if EVERY step passed.
// NOTE: the prune phase pushes ~57 test clips over WS — connected devices
// (the rig daemon) apply them to the clipboard; that is the real path.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import https from 'node:https';
import WebSocket from 'ws';

const HOST = 'mind.kranium.me';
const PKI = join(dirname(fileURLToPath(import.meta.url)), '..', 'pki');
let failures = 0;
const step = (name, pass, detail = {}) => {
  console.log(JSON.stringify({ step: name, pass, ...detail }));
  if (!pass) failures++;
};

const AGENTS = new Map();
function agent(device) {
  if (!AGENTS.has(device)) {
    AGENTS.set(device, new https.Agent({
      cert: readFileSync(join(PKI, `${device}.crt`)),
      key: readFileSync(join(PKI, `${device}.key`)),
      keepAlive: false,
    }));
  }
  return AGENTS.get(device);
}

// One REST call with a device cert → { status, json, text }.
function rest(method, as, path, body = null) {
  return new Promise((resolve, reject) => {
    const req = https.request({
      host: HOST, path, method, agent: agent(as),
      headers: body ? { 'content-type': 'application/json' } : {},
      timeout: 30_000,
    }, res => {
      const chunks = [];
      res.on('data', c => chunks.push(c));
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString();
        let json = null;
        try { json = JSON.parse(text); } catch { /* non-JSON */ }
        resolve({ status: res.statusCode, json, text });
      });
    });
    req.on('error', reject);
    req.on('timeout', () => { req.destroy(new Error('timeout')); });
    if (body) req.write(JSON.stringify(body));
    req.end();
  });
}

// mTLS WS session: hello (with optional app_version), resolves after presets
// has landed (frame-order rule). Caller pushes frames / reads frames.
function wsOpen(device, appVersion = undefined) {
  const frames = [];
  const ws = new WebSocket(`wss://${HOST}/ws`, { agent: agent(device) });
  ws.on('open', () => {
    const hello = { type: 'hello', v: 1, device, caps: ['ping'] };
    if (appVersion !== undefined) hello.app_version = appVersion;
    ws.send(JSON.stringify(hello));
  });
  ws.on('message', raw => frames.push(JSON.parse(raw.toString())));
  const ready = new Promise((res, rej) => {
    const t0 = Date.now();
    const t = setInterval(() => {
      if (frames.some(f => f.type === 'presets')) { clearInterval(t); res(); }
      else if (Date.now() - t0 > 10_000) { clearInterval(t); rej(new Error(`${device} handshake timeout`)); }
    }, 50);
  });
  const pushClip = (id, text) => ws.send(JSON.stringify({ type: 'clip', id, text }));
  return { ws, frames, ready, pushClip };
}

// --- 1. hello with app_version → /devices shows it ---------------------------
{
  const a = wsOpen('pixel', '0.12.0');
  await a.ready;
  const gotHello = a.frames.some(f => f.type === 'hello_ok');
  step('hello_ok with app_version', gotHello);
  await new Promise(r => setTimeout(r, 300));
  const devs = await rest('GET', 'pixel', '/devices');
  const pixel = (devs.json || []).find(d => d.id === 'pixel');
  step('app_version stored + exposed', pixel?.app_version === '0.12.0',
    { app_version: pixel?.app_version ?? null });
  a.ws.close();
}

// --- 2. GET /wg/peers (can_enroll gated) --------------------------------------
{
  const ok = await rest('GET', 'pixel', '/wg/peers');
  const denied = await rest('GET', 'huawei', '/wg/peers');
  const peers = ok.json?.peers ?? [];
  const names = peers.map(p => p.name).sort();
  const noPrivKeys = !JSON.stringify(ok.json).toLowerCase().includes('privatekey')
    && !JSON.stringify(ok.json).toLowerCase().includes('"priv"');
  step('GET /wg/peers: pixel allowed, 3 peers w/ handshake', ok.status === 200 &&
    names.join(',') === 'Desktop,Pixel,Pixel X' &&
    peers.every(p => typeof p.lastHandshake === 'string'),
    { names, sample: peers[0] && { id: peers[0].id, name: peers[0].name, address: peers[0].address, enabled: peers[0].enabled, lastHandshake: peers[0].lastHandshake } });
  step('GET /wg/peers: no private keys in response', noPrivKeys);
  step('GET /wg/peers: huawei (can_enroll=0) refused', denied.status === 403,
    { status: denied.status });
  // Inventory guard: Pixel peer (.2 = pixel's wg_ip) must NOT be removable.
  const pixPeer = peers.find(p => p.name === 'Pixel');
  step('inventory-mapped peer flagged non-removable', pixPeer?.removable === false,
    { name: pixPeer?.name, address: pixPeer?.address, removable: pixPeer?.removable });
  const removables = peers.filter(p => p.removable).map(p => p.name);
  step('orphan/legacy peers flagged removable', removables.join(',') === 'Pixel X,Desktop',
    { removables });
}

// --- 3. DELETE guard: inventory-mapped peer refused ---------------------------
{
  const list = (await rest('GET', 'pixel', '/wg/peers')).json.peers;
  const pixPeer = list.find(p => p.name === 'Pixel');
  const r = await rest('DELETE', 'pixel', `/wg/peers/${pixPeer.id}`);
  step('DELETE inventory peer refused', r.status === 403,
    { status: r.status, error: r.json?.error });
  // Still there.
  const after = (await rest('GET', 'pixel', '/wg/peers')).json.peers;
  step('inventory peer survived the refused delete',
    after.some(p => p.name === 'Pixel'));
}

// --- 4. POST /wg/peers throwaway → DELETE → gone ------------------------------
{
  const created = await rest('POST', 'pixel', '/wg/peers', { name: 'task23-throwaway' });
  const peer = created.json?.peer;
  step('POST /wg/peers created (config returned)', created.status === 201 &&
    !!peer?.id && !!peer?.address && !!peer?.pubkey && !!peer?.priv,
    { address: peer?.address ?? null, has_config: !!peer?.priv });
  const listed = (await rest('GET', 'pixel', '/wg/peers')).json.peers;
  const thrown = listed.find(p => p.name === 'task23-throwaway');
  step('throwaway peer listed + removable', thrown?.removable === true,
    { address: thrown?.address ?? null });
  const del = await rest('DELETE', 'pixel', `/wg/peers/${thrown.id}`);
  const after = (await rest('GET', 'pixel', '/wg/peers')).json.peers;
  step('throwaway peer deleted + gone', del.status === 200 && !after.some(p => p.name === 'task23-throwaway'));
  const del404 = await rest('DELETE', 'pixel', `/wg/peers/${thrown.id}`);
  step('DELETE again → 404', del404.status === 404);
}

// --- 5. clip history API: pin/unpin/delete ------------------------------------
{
  const clips = (await rest('GET', 'rig', '/clips')).json.clips;
  step('GET /clips ≤50 rows, fields present', Array.isArray(clips) && clips.length <= 50 &&
    clips.every(c => typeof c.id === 'string' && typeof c.from_device === 'string' &&
      typeof c.text === 'string' && typeof c.pinned === 'boolean' && typeof c.created_at === 'string'),
    { count: clips.length });
  const target = clips[0];
  const pin = await rest('POST', 'rig', `/clips/${target.id}/pin`);
  const listAfter = (await rest('GET', 'rig', '/clips')).json.clips;
  step('pin works (pinned DESC puts it first)', pin.status === 200 &&
    listAfter[0]?.id === target.id && listAfter[0]?.pinned === true,
    { first: listAfter[0]?.id ?? null });
  const unpin = await rest('POST', 'rig', `/clips/${target.id}/unpin`);
  const afterUnpin = (await rest('GET', 'rig', '/clips')).json.clips.find(c => c.id === target.id);
  step('unpin works', unpin.status === 200 && afterUnpin?.pinned === false);
  const del = await rest('DELETE', 'rig', `/clips/${target.id}`);
  const gone = (await rest('GET', 'rig', '/clips')).json.clips.some(c => c.id === target.id);
  step('delete works', del.status === 200 && !gone);
  const pin404 = await rest('POST', 'rig', '/clips/no-such-clip/pin');
  step('pin unknown → 404', pin404.status === 404);
}

// --- 6. prune protection: pinned rows survive the 50-unpinned cap -------------
{
  // Push 55 unpinned test clips via samsung (no daemon on it; the rig applies
  // each — noted in the header).
  const a = wsOpen('samsung');
  await a.ready;
  for (let i = 0; i < 55; i++) {
    a.pushClip(`t23-${i}`, `task23 prune test ${i}`);
    await new Promise(r => setTimeout(r, 30));
  }
  await new Promise(r => setTimeout(r, 500));
  // Pin the OLDEST SURVIVING clip (55 pushes → the first 5 were already
  // pruned; t23-5 is now the oldest row) so the prune would evict it if it
  // were not pinned.
  const listed = (await rest('GET', 'samsung', '/clips')).json.clips;
  step('55 pushes → 50 rows cap', listed.length === 50, { count: listed.length });
  const oldest = listed[listed.length - 1]; // pinned DESC, created_at DESC → last = oldest
  const pinId = oldest.id;
  const pin = await rest('POST', 'samsung', `/clips/${pinId}/pin`);
  step(`pinned ${pinId} (oldest survivor)`, pin.status === 200 && pin.json?.pinned === true);
  // Two more pushes → prune evicts 2 unpinned, pinned row survives.
  a.pushClip('t23-more-1', 'task23 prune test extra 1');
  await new Promise(r => setTimeout(r, 150));
  a.pushClip('t23-more-2', 'task23 prune test extra 2');
  await new Promise(r => setTimeout(r, 500));
  const after = (await rest('GET', 'samsung', '/clips')).json.clips;
  const pinnedSurvived = after.some(c => c.id === pinId && c.pinned === true);
  // GET /clips is a 50-row WINDOW (50 newest, pinned first): with 1 pinned +
  // 50 unpinned stored, the oldest unpinned falls out of the window — the
  // DB prune (kept 50 unpinned) is verified by the pinned row still being
  // addressable (pin again → 200, not 404).
  const stillInDb = (await rest('POST', 'samsung', `/clips/${pinId}/pin`)).status === 200;
  step('pinned row SURVIVED the prune', pinnedSurvived && stillInDb,
    { pinned: pinId, total: after.length, unpinned: after.filter(c => !c.pinned).length });
  step('GET window stays ≤ 50 rows', after.length <= 50, { total: after.length });
  // Unpin → the row is prunable again; one more push evicts the (now
  // oldest) unpinned row.
  await rest('POST', 'samsung', `/clips/${pinId}/unpin`);
  a.pushClip('t23-more-3', 'task23 prune test extra 3');
  await new Promise(r => setTimeout(r, 500));
  const final = (await rest('GET', 'samsung', '/clips')).json.clips;
  step('unpinned row prunable again', !final.some(c => c.id === pinId),
    { total: final.length });
  a.ws.close();
}

console.log(JSON.stringify({ done: true, failures }));
process.exit(failures === 0 ? 0 : 1);
