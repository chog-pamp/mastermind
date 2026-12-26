#!/usr/bin/env node
// Task 3.6 (v0.19.0) — live test for the control-panel WIDGETS API.
// Covers: type registry + page-0 seeds; GET /widgets shape; POST/PATCH/DELETE/
// reorder as can_enroll (rig) vs 403 as a non-enroller (huawei); validation
// 400s; GET /widgets/data providers (connection, actions, fleet, system, pm2,
// docker, media, clip, notifications) with sane shapes; 5s cache; unauth 403.
//
// Self-cleaning: deletes the widget it creates and restores the seeded rows
// (title/size/config/enabled + original order) from a snapshot taken at start.
// Seeds are never deleted. Local direct auth: x-mind-proxy + x-client-cn (the
// Caddy-only secret, read from .env and never printed).
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const BASE = process.env.HUB_HTTP || 'http://127.0.0.1:7020';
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

async function rest(device, method, path, body, { noAuth = false } = {}) {
  const headers = { ...(body !== undefined ? { 'content-type': 'application/json' } : {}) };
  if (!noAuth) {
    headers['x-mind-proxy'] = SECRET;
    headers['x-client-cn'] = `CN=${device}`;
  }
  const res = await fetch(BASE + path, {
    method, headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  let json = null;
  try { json = await res.json(); } catch { /* empty */ }
  return { status: res.status, json };
}

const TYPE_NAMES = ['connection', 'actions', 'fleet', 'system', 'pm2', 'docker',
  'media', 'clip', 'notifications', 'processes', 'clock'];
const TEST_TITLE = `mm widget ${Date.now().toString(36)}`;
const sleep = ms => new Promise(r => setTimeout(r, ms));

async function main() {
  // Snapshot the seeded layout so cleanup can restore it exactly.
  const before = await rest('rig', 'GET', '/widgets');
  const snap = before.json?.widgets || [];
  const snapIds = snap.map(w => w.id);
  // v0.20.0: the panel layout is leo-editable (widgets can be deleted from the
  // phone). Ensure every type under test exists for this run; anything we add
  // here is deleted again in cleanup so the live layout is restored exactly.
  const createdIds = [];
  for (const t of TYPE_NAMES) {
    if (snap.some(w => w.type === t)) continue;
    const r = await rest('rig', 'POST', '/widgets', { type: t, title: t });
    if (r.status === 201 && r.json?.widget?.id) createdIds.push(r.json.widget.id);
  }
  const full = (await rest('rig', 'GET', '/widgets')).json?.widgets || [];
  const fullIds = full.map(w => w.id);

  // 1) registry + seeds (any device auth)
  check('GET /widgets any-device (huawei)', before.status === 200 &&
    Array.isArray(before.json?.types) && Array.isArray(before.json?.widgets),
    { status: before.status });
  const types = before.json?.types || [];
  check('registry has all eleven types', TYPE_NAMES.every(t => types.some(x => x.type === t)) &&
    types.length === 11, { types: types.map(t => t.type) });
  check('registry entries have name/description/size/default_config',
    types.every(t => typeof t.name === 'string' && t.name.length > 0 &&
      typeof t.description === 'string' && typeof t.size === 'string' &&
      t.default_config && typeof t.default_config === 'object'));
  // Task 3.8 (v0.21.0): every catalog entry carries a short `requires` hint
  // shown in the PanelEditor add-list.
  check('registry entries have requires hint (non-empty short text)',
    types.length > 0 && types.every(t => typeof t.requires === 'string' &&
      t.requires.length > 0 && t.requires.length <= 80),
    { requires: types.map(t => ({ type: t.type, requires: t.requires })) });
  check('page-0 seeds: all eleven present, ordered, enabled',
    TYPE_NAMES.every(t => full.some(w => w.type === t)) &&
    full.every(w => w.page === 0 && w.enabled === true) &&
    full.map(w => w.position).every((p, i, a) => i === 0 || p >= a[i - 1]),
    { ids: fullIds, addedForTest: createdIds });
  check('seed sizes: wide for actions/media/clip/notifications',
    ['actions', 'media', 'clip', 'notifications'].every(t =>
      full.find(w => w.type === t)?.size === 'wide') &&
    full.find(w => w.type === 'docker')?.size === 'sm');

  // 2) unauth → 403
  const noAuth = await rest('rig', 'GET', '/widgets', undefined, { noAuth: true });
  check('GET /widgets without proxy headers 403', noAuth.status === 403, { status: noAuth.status });
  const noAuthData = await rest('rig', 'GET', '/widgets/data', undefined, { noAuth: true });
  check('GET /widgets/data without proxy headers 403', noAuthData.status === 403, { status: noAuthData.status });

  // 3) write gating: non-enroller 403 on every mutation
  const fPost = await rest('huawei', 'POST', '/widgets', { type: 'docker' });
  check('POST /widgets non-enroller 403', fPost.status === 403, { status: fPost.status });
  const fPatch = await rest('huawei', 'PATCH', '/widgets/docker', { title: 'x' });
  check('PATCH /widgets/:id non-enroller 403', fPatch.status === 403, { status: fPatch.status });
  const fDel = await rest('huawei', 'DELETE', '/widgets/docker');
  check('DELETE /widgets/:id non-enroller 403', fDel.status === 403, { status: fDel.status });
  const fOrder = await rest('huawei', 'POST', '/widgets/reorder', { order: snapIds });
  check('POST /widgets/reorder non-enroller 403', fOrder.status === 403, { status: fOrder.status });

  // 4) validation 400s
  const badType = await rest('rig', 'POST', '/widgets', { type: 'wat' });
  check('POST unknown type 400', badType.status === 400, { status: badType.status, error: badType.json?.error });
  const badSize = await rest('rig', 'POST', '/widgets', { type: 'docker', size: 'huge' });
  check('POST bad size 400', badSize.status === 400, { status: badSize.status });
  const badConfig = await rest('rig', 'POST', '/widgets', { type: 'docker', config: [1, 2] });
  check('POST non-object config 400', badConfig.status === 400, { status: badConfig.status });
  const badTitle = await rest('rig', 'POST', '/widgets', { type: 'docker', title: '' });
  check('POST empty title 400', badTitle.status === 400, { status: badTitle.status });
  const badPatchSize = await rest('rig', 'PATCH', '/widgets/docker', { size: 'xl' });
  check('PATCH bad size 400', badPatchSize.status === 400, { status: badPatchSize.status });
  const badPatchCfg = await rest('rig', 'PATCH', '/widgets/docker', { config: 'nope' });
  check('PATCH non-object config 400', badPatchCfg.status === 400, { status: badPatchCfg.status });
  const badOrder = await rest('rig', 'POST', '/widgets/reorder', { order: ['no-such-widget'] });
  check('reorder unknown id 400', badOrder.status === 400, { status: badOrder.status });
  const badOrderType = await rest('rig', 'POST', '/widgets/reorder', { order: 'docker' });
  check('reorder non-array 400', badOrderType.status === 400, { status: badOrderType.status });
  const badOrderDup = await rest('rig', 'POST', '/widgets/reorder', { order: ['docker', 'docker'] });
  check('reorder duplicate ids 400', badOrderDup.status === 400, { status: badOrderDup.status });

  // 5) CRUD + reorder as enroller
  const created = await rest('rig', 'POST', '/widgets', { type: 'docker', title: TEST_TITLE });
  const testId = created.json?.widget?.id;
  check('POST /widgets 201 + slug id', created.status === 201 && typeof testId === 'string' &&
    testId.startsWith('mm-widget-'), { status: created.status, id: testId });
  check('POST defaults: registry size + default config + enabled',
    created.json?.widget?.size === 'sm' && created.json?.widget?.enabled === true &&
    typeof created.json?.widget?.config === 'object', { widget: created.json?.widget });

  const patched = await rest('rig', 'PATCH', `/widgets/${testId}`, {
    title: TEST_TITLE + ' edited', size: 'wide', config: { note: 'x' }, enabled: false,
  });
  check('PATCH updates title/size/config/enabled', patched.status === 200 &&
    patched.json?.widget?.title === TEST_TITLE + ' edited' &&
    patched.json?.widget?.size === 'wide' &&
    patched.json?.widget?.config?.note === 'x' &&
    patched.json?.widget?.enabled === false, { status: patched.status });

  const listAfterCreate = await rest('rig', 'GET', '/widgets');
  check('new widget appears in GET /widgets', (listAfterCreate.json?.widgets || []).some(w => w.id === testId));

  // reorder: new widget first, everything else follows in snapshot order
  const order = [testId, ...fullIds];
  const reordered = await rest('rig', 'POST', '/widgets/reorder', { order });
  const afterOrder = reordered.json?.widgets || [];
  check('reorder 200 + new widget at position 0',
    reordered.status === 200 && afterOrder.find(w => w.id === testId)?.position === 0 &&
    afterOrder.length === full.length + 1,
    { status: reordered.status, head: afterOrder.slice(0, 3).map(w => [w.id, w.position]) });

  // 6) GET /widgets/data — every provider shape
  const dataRes = await rest('rig', 'GET', '/widgets/data');
  const d = dataRes.json?.data || {};
  check('GET /widgets/data 200 {ts, data}', dataRes.status === 200 &&
    typeof dataRes.json?.ts === 'number' && d && typeof d === 'object', { status: dataRes.status });
  check('data has an entry for every widget id (incl. new)',
    [...fullIds, testId].every(id => Object.prototype.hasOwnProperty.call(d, id)));

  // The live layout may have renamed widget ids (leo edits from the phone), so
  // provider payloads are looked up by TYPE, not by the seed id.
  const idOfType = t => full.find(w => w.type === t)?.id;
  const conn = d[idOfType('connection')];
  check('connection: online/device/app_version/hub', conn &&
    typeof conn.online === 'boolean' && conn.device === 'rig' &&
    'app_version' in conn && typeof conn.hub === 'string', { conn });

  check('actions: enabled catalog entries {id,label,kind,target,destructive}',
    Array.isArray(d.actions) && d.actions.length > 0 &&
    d.actions.every(a => typeof a.id === 'string' && typeof a.label === 'string' &&
      (a.kind === 'shell' || a.kind === 'phone') && typeof a.target === 'string' &&
      typeof a.destructive === 'boolean'), { count: d.actions?.length });

  const fleet = d.fleet;
  const rigRow = Array.isArray(fleet) ? fleet.find(x => x.id === 'rig') : null;
  check('fleet: rows with online/caps, rig online', Array.isArray(fleet) && fleet.length >= 2 &&
    rigRow && rigRow.online === true && Array.isArray(rigRow.caps) &&
    fleet.every(x => typeof x.id === 'string' && typeof x.online === 'boolean' &&
      Array.isArray(x.caps) && 'app_version' in x), { fleet });

  const sys = d.system;
  check('system: uptime/mem/disk/load sane numbers', sys &&
    sys.uptime_s > 0 && sys.mem_total > 0 && sys.mem_used_pct > 0 && sys.mem_used_pct <= 100 &&
    sys.disk_used_pct > 0 && sys.disk_used_pct <= 100 && sys.disk_free > 0 &&
    typeof sys.load1 === 'number' && sys.load1 >= 0, { system: sys });

  const pm2 = d.pm2;
  check('pm2: online/total/names includes mastermind', pm2 &&
    pm2.total > 0 && pm2.online > 0 && pm2.online <= pm2.total &&
    Array.isArray(pm2.names) && pm2.names.includes('mastermind'), { pm2: { ...pm2, names: pm2?.names?.slice(0, 5) } });

  const docker = d.docker;
  check('docker: {running,total} or null', docker === null ||
    (typeof docker.running === 'number' && typeof docker.total === 'number' &&
      docker.running >= 0 && docker.total >= docker.running),
    { docker });

  const media = d[idOfType('media')];
  check('media: array of {device,app,title,artist,playing}', Array.isArray(media) &&
    media.every(m => typeof m.device === 'string' && typeof m.app === 'string' &&
      typeof m.title === 'string' && typeof m.artist === 'string' &&
      typeof m.playing === 'boolean'), { media });

  const clip = d.clip;
  check('clip: null or {text,from,ts,has_image,pinned}', clip === null ||
    (typeof clip.text === 'string' && clip.text.length <= 200 &&
      typeof clip.from === 'string' && 'ts' in clip &&
      typeof clip.has_image === 'boolean' && typeof clip.pinned === 'boolean'), { clip });

  check('notifications: array of ≤5 {app,title,text,ts,from}', Array.isArray(d.notifications) &&
    d.notifications.length <= 5 &&
    d.notifications.every(n => typeof n.app === 'string' && typeof n.title === 'string' &&
      typeof n.text === 'string' && typeof n.ts === 'number' && typeof n.from === 'string'),
    { count: d.notifications?.length });

  // Task 3.7 (v0.20.0): processes provider + clock (no hub data).
  const proc = d.processes;
  check('processes: {ts,total_cpu,items[]} with ≤16 numeric rows', proc &&
    typeof proc.ts === 'number' && typeof proc.total_cpu === 'number' &&
    Array.isArray(proc.items) && proc.items.length > 0 && proc.items.length <= 16 &&
    proc.items.every(p => typeof p.name === 'string' && p.name.length > 0 &&
      typeof p.cpu === 'number' && p.cpu >= 0 &&
      typeof p.mem_mb === 'number' && p.mem_mb >= 0 &&
      Number.isInteger(p.count) && p.count >= 1) &&
    proc.items.every((p, i, a) => i === 0 || p.cpu <= a[i - 1].cpu),
    { total_cpu: proc?.total_cpu, count: proc?.items?.length,
      top: proc?.items?.slice(0, 3) });
  check('clock: seeded, registry entry, data entry null',
    full.some(w => w.type === 'clock') &&
    types.some(t => t.type === 'clock') && d.clock === null,
    { clockData: d.clock });

  // 7) ~5s cache: two immediate calls return the same ts
  const again = await rest('rig', 'GET', '/widgets/data');
  check('5s cache: repeated GET returns the same ts', again.json?.ts === dataRes.json?.ts,
    { ts1: dataRes.json?.ts, ts2: again.json?.ts });

  // 8) cleanup: delete the test widget, restore seeds exactly
  const del = await rest('rig', 'DELETE', `/widgets/${testId}`);
  check('DELETE enroller 200', del.status === 200, { status: del.status });
  for (const id of createdIds) await rest('rig', 'DELETE', `/widgets/${id}`);
  for (const w of snap) {
    await rest('rig', 'PATCH', `/widgets/${w.id}`, {
      title: w.title, size: w.size, config: w.config, enabled: w.enabled,
    });
  }
  await rest('rig', 'POST', '/widgets/reorder', { order: snapIds });
  const after = await rest('rig', 'GET', '/widgets');
  const final = after.json?.widgets || [];
  check('cleanup: seeds restored, test widget gone',
    final.length === snap.length &&
    snapIds.every(id => final.some(w => w.id === id)) &&
    !final.some(w => w.id === testId) &&
    final.map(w => w.id).join(',') === snapIds.join(',') &&
    snap.every(s => {
      const f = final.find(w => w.id === s.id);
      return f && f.title === s.title && f.size === s.size && f.enabled === s.enabled;
    }), { finalIds: final.map(w => w.id) });

  await sleep(100);
}

main().then(() => {
  console.log(JSON.stringify({ ok: failed === 0, checks: results.length, failed }));
  process.exit(failed === 0 ? 0 : 1);
}).catch(async e => {
  console.log(JSON.stringify({ ok: false, error: e.message }));
  // best-effort cleanup of the test widget
  try {
    const cur = await rest('rig', 'GET', '/widgets');
    for (const w of cur.json?.widgets || []) {
      if (w.id?.startsWith('mm-widget-')) await rest('rig', 'DELETE', `/widgets/${w.id}`);
    }
  } catch { /* */ }
  process.exit(1);
});
