// Task 1.5 test: full enroll flow over the legacy-header transition path.
// Usage: node test/enroll-test.mjs <authorizerDevice> <newDeviceId> [hubUrl] [wgeApi]
//   authorizerDevice  e.g. pixel (x-client-cn header, direct to hub)
//   newDeviceId       throwaway device id to enroll
// Does: POST /enroll → decode QR bundle → write cert/key/ca + wg-quick conf
// to /tmp → verify cert chain against the CA → cross-check WG keys against
// wg-easy's own record. Prints one small JSON object.
import { readFileSync, writeFileSync } from 'node:fs';
import zlib from 'node:zlib';
import { execFile } from 'node:child_process';

const [authDevice, newDevice, hub = 'http://127.0.0.1:7020', wge = 'http://127.0.0.1:51821'] =
  process.argv.slice(2);
const j = x => JSON.stringify(x);

const res = await fetch(`${hub}/enroll`, {
  method: 'POST',
  headers: { 'content-type': 'application/json', 'x-client-cn': authDevice },
  body: JSON.stringify({ deviceId: newDevice }),
});
const body = await res.json();
if (!res.ok) { console.log(j({ error: 'enroll failed', status: res.status, body })); process.exit(1); }

// --- decode the QR bundle ---------------------------------------------------
const { inflateRawSync } = zlib;
const b64 = body.qr.startsWith('MM1.') ? body.qr.slice(4) : body.qr;
const bundle = JSON.parse(inflateRawSync(Buffer.from(b64, 'base64url')).toString());

writeFileSync(`/tmp/${newDevice}.crt`, bundle.cert);
writeFileSync(`/tmp/${newDevice}.key`, bundle.key);
writeFileSync('/tmp/mind-ca.crt', bundle.ca);
writeFileSync(`/tmp/${newDevice}.conf`, [
  '[Interface]',
  `PrivateKey = ${bundle.wg.priv}`,
  `Address = ${bundle.wg.addr}`,
  `DNS = ${bundle.wg.dns}`,
  '',
  '[Peer]',
  `PublicKey = ${bundle.wg.pub}`,
  `PresharedKey = ${bundle.wg.psk}`,
  `AllowedIPs = ${bundle.wg.allowed}`,
  `Endpoint = ${bundle.wg.endpoint}`,
  'PersistentKeepalive = 25',
  '',
].join('\n'));

// --- verify cert chain against the CA ---------------------------------------
const opensslVerify = await new Promise(resolve => {
  execFile('openssl', ['verify', '-CAfile', '/tmp/mind-ca.crt', `/tmp/${newDevice}.crt`],
    (err, stdout, stderr) => resolve({ ok: !err, out: (stdout + stderr).trim() }));
});

// --- cross-check WG keys against wg-easy's own record -----------------------
const list = await (await fetch(`${wge}/api/wireguard/client`)).json();
const peer = list.find(c => c.name === `mm-${newDevice}`) || null;
const wgCheck = peer
  ? { found: true, pubkey_match: peer.publicKey === bundle.wg.pub,
      address_match: peer.address === bundle.wg.addr.split('/')[0] }
  : { found: false };
if (peer) {
  const t = await (await fetch(`${wge}/api/wireguard/client/${peer.id}/configuration`)).text();
  wgCheck.conf_key_match = new RegExp(
    `^PrivateKey\\s*=\\s*${bundle.wg.priv.replace(/[+/=]/g, c => '\\' + c)}$`, 'm').test(t);
}

console.log(j({
  enrollment_id: body.id,
  expires: body.expires,
  qr_chars: body.qr_chars,
  bundle: { device: bundle.device, hub: bundle.hub, wg_addr: bundle.wg.addr,
            endpoint: bundle.wg.endpoint, has_psk: !!bundle.wg.psk },
  cert_chain: opensslVerify,
  wg_peer: wgCheck,
  files: [`/tmp/${newDevice}.crt`, `/tmp/${newDevice}.key`, `/tmp/${newDevice}.conf`],
}));
