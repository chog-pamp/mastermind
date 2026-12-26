#!/usr/bin/env node
// Task 3.8 (v0.21.0) — live test for AI-AGENT APPROVALS.
// Covers: data/approval-token (created, 64 hex, chmod 600); POST /approvals
// 401 without the bearer; 201 + WS approval_req broadcast; long-poll
// GET /approvals/:id?wait=1 resolving allow / deny / always via WS
// approval_resp; approval_done broadcast; REST /decide alternative; pending
// list; hello replay (after clip catch-up); unknown id 404; validation 400s.
//
// Self-cleaning: deletes every approvals row it created, closes the simulated
// sockets, restores devices.online/capabilities. Uses huawei + samsung (offline
// inventory devices) so no live client is disturbed.
// Local direct auth: x-mind-proxy + x-client-cn (secret read from .env, never
// printed). Agent bearer comes from data/approval-token (never printed).
import WebSocket from 'ws';
import Database from 'better-sqlite3';
import { readFileSync, statSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const BASE = process.env.HUB_HTTP || 'http://127.0.0.1:7020';
const WSURL = process.env.HUB_WS || 'ws://127.0.0.1:7020/ws';
const env = readFileSync(join(ROOT, '.env'), 'utf8');
const SECRET = (/^MIND_PROXY_SECRET=(.*)$/m.exec(env) || [])[1]?.trim();
if (!SECRET) { console.log(JSON.stringify({ ok: false, error: 'MIND_PROXY_SECRET missing from .env' })); process.exit(1); }
const TOKEN_PATH = join(ROOT, 'data', 'approval-token');
let TOKEN = '';
try { TOKEN = readFileSync(TOKEN_PATH, 'utf8').trim(); } catch { /* checked below */ }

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

// Agent-side call: bearer token only, NO proxy headers.
async function agent(method, path, body, token = TOKEN) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      ...(token ? { authorization: `Bearer ${token}` } : {}),
      ...(body !== undefined ? { 'content-type': 'application/json' } : {}),
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  let json = null;
  try { json = await res.json(); } catch { /* empty */ }
  return { status: res.status, json };
}

const sleep = ms => new Promise(r => setTimeout(r, ms));

// --- simulated device socket ------------------------------------------------
function connectSim(device) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WSURL, {
      headers: { 'x-mind-proxy': SECRET, 'x-client-cn': `CN=${device}` },
    });
    const frames = [];
    const reqWaiters = [];
    const doneWaiters = [];
    const errorWaiters = [];
    const timer = setTimeout(() => reject(new Error(`hello timeout for ${device}`)), 8000);
    ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device })));
    ws.on('message', raw => {
      let f; try { f = JSON.parse(raw.toString()); } catch { return; }
      frames.push(f);
      if (f.type === 'hello_ok') {
        clearTimeout(timer);
        ws.send(JSON.stringify({ type: 'hb', battery: 80, charging: false, screen: true }));
        resolve({
          device, ws, frames,
          send: o => ws.send(JSON.stringify(o)),
          reqs: () => frames.filter(x => x.type === 'approval_req'),
          waitReq: (pred, ms = 5000) => new Promise((res, rej) => {
            const hit = frames.find(f => f.type === 'approval_req' && pred(f));
            if (hit) return res(hit);
            const to = setTimeout(() => rej(new Error('approval_req timeout')), ms);
            reqWaiters.push({ pred, res, to });
          }),
          waitDone: (pred, ms = 5000) => new Promise((res, rej) => {
            const hit = frames.find(f => f.type === 'approval_done' && pred(f));
            if (hit) return res(hit);
            const to = setTimeout(() => rej(new Error('approval_done timeout')), ms);
            doneWaiters.push({ pred, res, to });
          }),
          waitError: (pred = () => true, ms = 5000) => new Promise((res, rej) => {
            const hit = frames.find(f => f.type === 'error' && pred(f));
            if (hit) return res(hit);
            const to = setTimeout(() => rej(new Error('error frame timeout')), ms);
            errorWaiters.push({ pred, res, to });
          }),
          close: () => { try { ws.close(1000, 'test done'); } catch { /* */ } },
        });
      }
      if (f.type === 'approval_req') {
        for (let i = reqWaiters.length - 1; i >= 0; i--) {
          if (reqWaiters[i].pred(f)) { const w = reqWaiters.splice(i, 1)[0]; clearTimeout(w.to); w.res(f); }
        }
      }
      if (f.type === 'approval_done') {
        for (let i = doneWaiters.length - 1; i >= 0; i--) {
          if (doneWaiters[i].pred(f)) { const w = doneWaiters.splice(i, 1)[0]; clearTimeout(w.to); w.res(f); }
        }
      }
      if (f.type === 'error') {
        for (let i = errorWaiters.length - 1; i >= 0; i--) {
          if (errorWaiters[i].pred(f)) { const w = errorWaiters.splice(i, 1)[0]; clearTimeout(w.to); w.res(f); }
        }
      }
    });
    ws.on('error', e => { clearTimeout(timer); reject(e); });
  });
}

const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('busy_timeout = 5000');
const sims = [];
const createdIds = [];
let orig = {};

const payload = (extra = {}) => ({
  source: 'claude-code', project: 'mastermind', tool: 'Bash',
  detail: 'ls -la', ...extra,
});

async function createApproval(extra) {
  const r = await agent('POST', '/approvals', payload(extra));
  if (r.json?.id) createdIds.push(r.json.id);
  return r;
}

async function main() {
  // 0) token file: 64 hex chars, chmod 600.
  let mode = null, size = 0;
  try { const st = statSync(TOKEN_PATH); mode = st.mode & 0o777; size = st.size; } catch { /* missing */ }
  check('data/approval-token exists (64 hex) and is chmod 600',
    /^[0-9a-f]{64}$/.test(TOKEN) && mode === 0o600, { exists: !!TOKEN, mode: mode?.toString(8) });

  // snapshot simulated devices
  const devBefore = await rest('huawei', 'GET', '/devices');
  for (const d of devBefore.json || []) {
    if (d.id === 'huawei' || d.id === 'samsung') {
      orig[d.id] = { online: d.online, capabilities: d.capabilities ? JSON.stringify(d.capabilities) : null };
    }
  }
  const phone = await connectSim('huawei');
  const second = await connectSim('samsung');
  sims.push(phone, second);

  // 1) token gate
  const noTok = await agent('POST', '/approvals', payload(), '');
  check('POST /approvals without bearer → 401', noTok.status === 401, { status: noTok.status });
  const badTok = await agent('POST', '/approvals', payload(), 'deadbeef');
  check('POST /approvals with wrong bearer → 401', badTok.status === 401, { status: badTok.status });
  const noTokGet = await agent('GET', '/approvals/whatever?wait=1', undefined, '');
  check('GET /approvals/:id without bearer → 401', noTokGet.status === 401, { status: noTokGet.status });

  // 2) validation
  const missing = await agent('POST', '/approvals', { source: 'claude-code', project: 'x' });
  check('POST /approvals missing fields → 400', missing.status === 400, { status: missing.status });
  const badRisk = await agent('POST', '/approvals', payload({ risk: 'extreme' }));
  check('POST /approvals bad risk → 400', badRisk.status === 400, { status: badRisk.status });
  const unknown = await agent('GET', '/approvals/no-such-id?wait=1');
  check('GET /approvals/:id unknown → 404', unknown.status === 404, { status: unknown.status });
  const unknownDecide = await rest('huawei', 'POST', '/approvals/no-such-id/decide', { decision: 'allow' });
  check('POST /approvals/:id/decide unknown → 404', unknownDecide.status === 404, { status: unknownDecide.status });

  // 3) create → 201 + WS approval_req to both online devices
  const a1 = await createApproval({ risk: 'high', detail: 'rm -rf /tmp/x' });
  check('POST /approvals with bearer → 201 {id}', a1.status === 201 && typeof a1.json?.id === 'string',
    { status: a1.status, id: a1.json?.id });
  const id1 = a1.json?.id;
  let req1 = null, req1b = null;
  try { req1 = await phone.waitReq(f => f.id === id1); } catch { /* */ }
  try { req1b = await second.waitReq(f => f.id === id1); } catch { /* */ }
  check('WS approval_req pushed to both online devices',
    !!req1 && !!req1b && req1.source === 'claude-code' && req1.project === 'mastermind' &&
    req1.tool === 'Bash' && req1.detail === 'rm -rf /tmp/x' && req1.risk === 'high' &&
    typeof req1.ts === 'number', req1);

  // 4) non-wait GET returns pending decision null
  const peek = await agent('GET', `/approvals/${id1}`);
  check('GET /approvals/:id (no wait) → {decision:null}', peek.status === 200 && peek.json?.decision === null,
    { status: peek.status, decision: peek.json?.decision });

  // 5) long-poll + WS approval_resp allow
  const wait1 = agent('GET', `/approvals/${id1}?wait=1`);
  await sleep(150);
  const done1 = phone.waitDone(f => f.id === id1);
  phone.send({ type: 'approval_resp', id: id1, decision: 'allow' });
  const resolved1 = await wait1;
  let doneFrame1 = null; try { doneFrame1 = await done1; } catch { /* */ }
  check('WS approval_resp allow → long-poll resolves {decision:allow}',
    resolved1.status === 200 && resolved1.json?.decision === 'allow', resolved1.json);
  check('approval_done {id, decision:allow} broadcast', !!doneFrame1 && doneFrame1.decision === 'allow', doneFrame1);

  // 6) deny
  const a2 = await createApproval();
  const id2 = a2.json?.id;
  try { await phone.waitReq(f => f.id === id2); } catch { /* */ }
  const wait2 = agent('GET', `/approvals/${id2}?wait=1`);
  await sleep(150);
  phone.send({ type: 'approval_resp', id: id2, decision: 'deny' });
  const resolved2 = await wait2;
  check('WS approval_resp deny → long-poll resolves deny', resolved2.json?.decision === 'deny', resolved2.json);

  // 7) always
  const a3 = await createApproval();
  const id3 = a3.json?.id;
  try { await phone.waitReq(f => f.id === id3); } catch { /* */ }
  const wait3 = agent('GET', `/approvals/${id3}?wait=1`);
  await sleep(150);
  phone.send({ type: 'approval_resp', id: id3, decision: 'always' });
  const resolved3 = await wait3;
  check('WS approval_resp always → long-poll resolves always', resolved3.json?.decision === 'always', resolved3.json);

  // 8) REST decide alternative
  const a4 = await createApproval();
  const id4 = a4.json?.id;
  try { await phone.waitReq(f => f.id === id4); } catch { /* */ }
  const wait4 = agent('GET', `/approvals/${id4}?wait=1`);
  await sleep(150);
  const dec4 = await rest('samsung', 'POST', `/approvals/${id4}/decide`, { decision: 'allow' });
  const resolved4 = await wait4;
  check('POST /approvals/:id/decide (device auth) → 200 + resolves long-poll',
    dec4.status === 200 && resolved4.json?.decision === 'allow', { decide: dec4.status, poll: resolved4.json });
  const decAgain = await rest('samsung', 'POST', `/approvals/${id4}/decide`, { decision: 'deny' });
  check('deciding twice → 409', decAgain.status === 409, { status: decAgain.status });
  const badDec = await rest('samsung', 'POST', `/approvals/${id4}/decide`, { decision: 'maybe' });
  check('decide bad decision → 400', badDec.status === 400, { status: badDec.status });

  // 9) pending list (device auth) + unauth
  const a5 = await createApproval({ tool: 'Edit', detail: 'src/app.kt' });
  const a6 = await createApproval({ risk: 'high', tool: 'Bash', detail: 'sudo reboot' });
  const id5 = a5.json?.id, id6 = a6.json?.id;
  const pending = await rest('samsung', 'GET', '/approvals?pending=1');
  const pIds = (pending.json?.approvals || []).map(a => a.id);
  check('GET /approvals?pending=1 lists pending (decision null)',
    pending.status === 200 && pIds.includes(id5) && pIds.includes(id6) &&
    (pending.json?.approvals || []).filter(a => [id5, id6].includes(a.id)).every(a => a.decision === null),
    { ids: pIds });
  const pendingNoAuth = await fetch(BASE + '/approvals?pending=1');
  check('GET /approvals without device auth → 401/403', [401, 403].includes(pendingNoAuth.status),
    { status: pendingNoAuth.status });

  // 10) hello replay: reconnect huawei while id5/id6 are pending.
  phone.close();
  await sleep(300);
  const phone2 = await connectSim('huawei');
  sims.push(phone2);
  await sleep(400);
  const types = phone2.frames.map(f => f.type);
  const helloIdx = types.indexOf('hello_ok');
  const clipIdx = types.lastIndexOf('clip');
  const reqIdx5 = types.indexOf('approval_req');
  const replayed = phone2.reqs().map(r => r.id);
  check('hello replays pending approvals after clip catch-up',
    helloIdx === 0 && replayed.includes(id5) && replayed.includes(id6) &&
    (clipIdx === -1 || reqIdx5 > clipIdx),
    { types, replayed });

  // 11) unknown approval over WS → error frame, socket stays up
  const errWait = phone2.waitError(f => f.code === 'unknown_approval');
  phone2.send({ type: 'approval_resp', id: 'no-such-id', decision: 'allow' });
  let err = null; try { err = await errWait; } catch { /* */ }
  check('WS approval_resp unknown id → error, socket stays open',
    !!err && phone2.ws.readyState === WebSocket.OPEN, err);
}

try {
  await main();
} catch (e) {
  check('test crashed', false, { error: e.message });
} finally {
  for (const s of sims) { try { s.close(); } catch { /* */ } }
  await sleep(300);
  try {
    const del = db.prepare('DELETE FROM approvals WHERE id = ?');
    for (const id of createdIds) del.run(id);
    const updOnline = db.prepare('UPDATE devices SET online = ? WHERE id = ?');
    const updCaps = db.prepare('UPDATE devices SET capabilities = ? WHERE id = ?');
    for (const [id, o] of Object.entries(orig)) {
      updOnline.run(o.online, id);
      updCaps.run(o.capabilities, id);
    }
  } catch (e) {
    console.log(JSON.stringify({ cleanup_error: e.message }));
  }
  db.close();
  console.log(JSON.stringify({ ok: failed === 0, checks: results.length, failed }));
  process.exit(failed === 0 ? 0 : 1);
}
