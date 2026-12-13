// Task 2.0b live test: hub-hosted folders drive — grants, upload/download,
// path safety, size cap, admin gates. Runs against the RUNNING hub through
// Caddy mTLS (https://mind.kranium.me, device certs from pki/).
// Prints one JSON line per step; exits 0 only if EVERY step passed.
// Self-cleaning: deletes the test share (folder + grants) at the end.
import { readFileSync, existsSync } from 'node:fs';
import { randomBytes, createHash } from 'node:crypto';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import https from 'node:https';

const HOST = 'mind.kranium.me';
const PKI = join(dirname(fileURLToPath(import.meta.url)), '..', 'pki');
const SHARE = 'test-drive';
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

// One REST call with a device cert. Returns { status, headers, buf }.
// options.body: Buffer to send (content-length set). options.sendLength:
// lie about content-length (cap pre-check test). options.chunked: stream
// `chunkedBytes` of zeros with Transfer-Encoding: chunked (streaming overrun).
// options.giveUpMs: stop waiting after this long (hub kills the socket on
// a mid-stream cap overrun — a dead connection IS the expected outcome).
function rest(method, as, path, { body = null, json = false, sendLength = null, chunkedBytes = 0, giveUpMs = 0 } = {}) {
  return new Promise(resolve => {
    const req = https.request({
      host: HOST, path, method, agent: agent(as),
      headers: {
        ...(body ? { 'content-type': json ? 'application/json' : 'application/octet-stream' } : {}),
        ...(sendLength ? { 'content-length': String(sendLength) } : {}),
        ...(chunkedBytes ? { 'transfer-encoding': 'chunked', 'content-type': 'application/octet-stream' } : {}),
      },
      timeout: 120_000,
    }, res => {
      const chunks = [];
      res.on('data', c => chunks.push(c));
      res.on('end', () => resolve({
        status: res.statusCode,
        headers: res.headers,
        buf: Buffer.concat(chunks),
      }));
      res.on('error', e => resolve({ status: 0, headers: {}, buf: Buffer.from(String(e)) }));
    });
    req.on('error', e => resolve({ status: 0, reset: true, buf: Buffer.from(String(e)) }));
    req.on('timeout', () => {
      req.destroy(new Error('timeout'));
      resolve({ status: 0, reset: true, buf: Buffer.from('timeout') });
    });
    if (giveUpMs) setTimeout(() => req.destroy(new Error('giveup')), giveUpMs).unref();
    if (chunkedBytes) {
      // Zeros in 64 KB chunks — cheap on loopback, no disk file needed.
      const CHUNK = 64 * 1024;
      const zero = Buffer.alloc(CHUNK);
      let sent = 0;
      const pump = () => {
        while (sent < chunkedBytes) {
          const size = Math.min(CHUNK, chunkedBytes - sent);
          sent += size;
          // ONE write per chunk: header + data + trailer buffered atomically,
          // so backpressure can never split a chunk (split framing = the hub
          // mis-parses and the body ends early).
          if (!req.write(Buffer.concat([
            Buffer.from(`${size.toString(16)}\r\n`),
            zero.subarray(0, size),
            Buffer.from('\r\n'),
          ]))) return; // wait for drain
        }
        req.end('0\r\n\r\n');
      };
      req.on('drain', pump);
      process.nextTick(pump);
    } else {
      req.end(body ?? undefined);
    }
  });
}

const json = r => { try { return JSON.parse(r.buf.toString()); } catch { return null; } };

// ---- 0. cleanup any previous run -------------------------------------------
await rest('DELETE', 'pixel', `/shares/${SHARE}`);
step('cleanup-prior-run', true);

// ---- 1. share creation gates ------------------------------------------------
{
  const huawei = json(await rest('POST', 'huawei', '/shares', { json: true, body: Buffer.from('{"name":"' + SHARE + '"}') }));
  step('create-by-huawei-denied', huawei?.statusCode === undefined && huawei?.error?.includes('can_enroll'), huawei);
  const r = json(await rest('POST', 'pixel', '/shares', { json: true, body: Buffer.from(`{"name":"${SHARE}"}`) }));
  step('create-as-pixel', r?.ok === true && r?.name === SHARE, r);
  const dup = await rest('POST', 'pixel', '/shares', { json: true, body: Buffer.from(`{"name":"${SHARE}"}`) });
  step('create-duplicate-409', dup.status === 409, json(dup));
  const bad = await rest('POST', 'pixel', '/shares', { json: true, body: Buffer.from('{"name":"../evil"}') });
  step('create-bad-name-400', bad.status === 400, json(bad));
}

// ---- 2. grants ----------------------------------------------------------------
{
  const g = json(await rest('POST', 'pixel', `/shares/${SHARE}/grant`, { json: true, body: Buffer.from('{"device":"huawei","rw":"ro"}') }));
  step('grant-huawei-ro', g?.ok === true && g?.rw === 'ro', g);
  const gp = json(await rest('POST', 'pixel', `/shares/${SHARE}/grant`, { json: true, body: Buffer.from('{"device":"pixel","rw":"rw"}') }));
  step('grant-pixel-rw', gp?.ok === true && gp?.rw === 'rw', gp);
  const badDev = await rest('POST', 'pixel', `/shares/${SHARE}/grant`, { json: true, body: Buffer.from('{"device":"nobody","rw":"rw"}') });
  step('grant-unknown-device-404', badDev.status === 404, json(badDev));
  const badRw = await rest('POST', 'pixel', `/shares/${SHARE}/grant`, { json: true, body: Buffer.from('{"device":"huawei","rw":"admin"}') });
  step('grant-bad-rw-400', badRw.status === 400, json(badRw));
  const list = json(await rest('GET', 'pixel', '/shares'));
  const mine = list?.shares?.find(s => s.name === SHARE);
  step('shares-list-admin-view', !!mine && Array.isArray(mine.grants) && mine.grants.length === 2 && mine.rw === 'rw', mine);
  const huaweiList = json(await rest('GET', 'huawei', '/shares'));
  const hw = huaweiList?.shares?.find(s => s.name === SHARE);
  step('shares-list-huawei-ro', hw?.rw === 'ro' && hw?.grants === undefined, hw);
}

// ---- 3. no grant = no access ---------------------------------------------------
{
  const samsung = await rest('GET', 'samsung', `/shares/${SHARE}/list?path=`);
  step('samsung-no-grant-403', samsung.status === 403, json(samsung));
}

// ---- 4. upload / list / download / byte-compare ---------------------------------
{
  const payload = randomBytes(1024 * 1024); // 1 MB random
  const up = json(await rest('PUT', 'pixel', `/shares/${SHARE}/file?path=docs%2Ftest.bin`, { body: payload }));
  step('upload-as-pixel-rw', up?.ok === true && up?.bytes === payload.length, up);

  const ls = json(await rest('GET', 'huawei', `/shares/${SHARE}/list?path=`));
  const dir = json(await rest('GET', 'huawei', `/shares/${SHARE}/list?path=docs`));
  step('list-as-huawei', Array.isArray(ls?.entries) && ls.entries[0]?.isDir === true &&
    dir?.entries?.some(e => e.name === 'test.bin' && e.size === payload.length && e.isDir === false), { root: ls?.entries, docs: dir?.entries });

  const dl = await rest('GET', 'huawei', `/shares/${SHARE}/file?path=docs%2Ftest.bin`);
  const sha = h => createHash('sha256').update(h).digest('hex');
  step('download-as-huawei-bytes-match',
    dl.status === 200 && dl.headers['content-length'] == payload.length && sha(dl.buf) === sha(payload),
    { status: dl.status, len: dl.buf.length });

  const ro = await rest('PUT', 'huawei', `/shares/${SHARE}/file?path=x.bin`, { body: Buffer.from('nope') });
  step('upload-as-huawei-ro-403', ro.status === 403, json(ro));
  const del = await rest('DELETE', 'huawei', `/shares/${SHARE}/file?path=docs%2Ftest.bin`);
  step('delete-as-huawei-ro-403', del.status === 403, json(del));
  const noGrantFile = await rest('GET', 'samsung', `/shares/${SHARE}/file?path=docs%2Ftest.bin`);
  step('samsung-download-403', noGrantFile.status === 403, json(noGrantFile));
}

// ---- 5. path safety (the #1 review point) ---------------------------------------
{
  const cases = [
    ['traversal-plain', 'file', '?path=..%2F..%2F.env'],
    ['traversal-deep', 'file', '?path=docs%2F..%2F..%2F..%2Fetc%2Fpasswd'],
    ['traversal-dotdot-encoded', 'file', '?path=%2e%2e%2f.env'],
    ['absolute-path', 'file', '?path=%2Fetc%2Fhosts'],
    ['traversal-list', 'list', '?path=..%2F..'],
  ];
  for (const [name, route, q] of cases) {
    const r = await rest('GET', 'huawei', `/shares/${SHARE}/${route}${q}`);
    step(`path-safety-${name}`, r.status === 400, { status: r.status, body: r.buf.toString().slice(0, 80) });
  }
  // DELETE with a traversal path (as the rw-holder — hub checks grant first,
  // but the path must still be refused for a device that has write access).
  const del = await rest('DELETE', 'pixel', `/shares/${SHARE}/file?path=..%2F..%2F.env`);
  step('path-safety-traversal-delete', del.status === 400, { status: del.status, body: del.buf.toString().slice(0, 80) });
}

// ---- 6. size cap -----------------------------------------------------------------
{
  // (a) honest Content-Length over the cap → 413 before reading the body.
  const pre = await rest('PUT', 'pixel', `/shares/${SHARE}/file?path=big.bin`,
    { sendLength: 600_000_000, body: Buffer.alloc(1024), giveUpMs: 10_000 });
  step('cap-content-length-413', pre.status === 413 || (pre.reset === true), { status: pre.status, reset: pre.reset });
  const bigGone = json(await rest('GET', 'pixel', `/shares/${SHARE}/list?path=`));
  step('cap-no-bigbin-listed', !JSON.stringify(bigGone).includes('big.bin'), bigGone);

  // (b) chunked stream overrun → hub counts bytes, destroys the socket
  // mid-stream. Through Caddy the client sees the abort as a 502 (upstream
  // closed mid-request) or a raw reset — either IS "aborted cleanly".
  const over = await rest('PUT', 'pixel', `/shares/${SHARE}/file?path=big.bin`,
    { chunkedBytes: 520 * 1024 * 1024, giveUpMs: 120_000 });
  step('cap-chunked-overrun-aborted', over.reset === true || over.status === 413 || over.status === 502,
    { reset: over.reset, status: over.status });
  const health = json(await rest('GET', 'pixel', '/health'));
  step('hub-healthy-after-overrun', health?.ok === true, health);
  const bigGone2 = json(await rest('GET', 'pixel', `/shares/${SHARE}/list?path=`));
  step('cap-overrun-no-bigbin', !JSON.stringify(bigGone2).includes('big.bin'), bigGone2);
}

// ---- 7. subfolder delete + share teardown ----------------------------------------
{
  const mk = json(await rest('PUT', 'pixel', `/shares/${SHARE}/file?path=tmp%2Ft.txt`, { body: Buffer.from('x') }));
  step('upload-subdir', mk?.ok === true, mk);
  const rd = json(await rest('DELETE', 'pixel', `/shares/${SHARE}/file?path=tmp`));
  step('delete-dir', rd?.ok === true, rd);
  const gone = json(await rest('GET', 'pixel', `/shares/${SHARE}/list?path=tmp`));
  step('deleted-dir-404', gone?.error?.includes('ENOENT') || gone?.error?.includes('not found'), gone);
}

// ---- 8. teardown ------------------------------------------------------------------
{
  const r = json(await rest('DELETE', 'pixel', `/shares/${SHARE}`));
  step('delete-share', r?.ok === true, r);
  const after = json(await rest('GET', 'pixel', '/shares'));
  step('share-gone-from-list', !JSON.stringify(after).includes(`"${SHARE}"`), after);
  const folderGone = !existsSync(join(PKI, '..', 'data', 'shares', SHARE));
  step('share-folder-gone', folderGone, { path: 'data/shares/test-drive' });
  const samsungFinal = await rest('GET', 'samsung', `/shares/${SHARE}/list`);
  step('revoked-access-403', samsungFinal.status === 403, json(samsungFinal));
}

const health = json(await rest('GET', 'pixel', '/health'));
step('hub-healthy-final', health?.ok === true, health);

console.log(JSON.stringify({ result: failures === 0 ? 'ALL PASS' : `${failures} FAILURES` }));
process.exit(failures === 0 ? 0 : 1);
