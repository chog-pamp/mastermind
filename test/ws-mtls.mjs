// Task 1.7 test: full WS handshake through Caddy mTLS with a device cert.
// Usage: node test/ws-mtls.mjs <crt> <key> <device> [url] [origin-ip]
//   url       default wss://mind.kranium.me/ws
//   origin-ip optional — pin the connection to the origin IP (DNS/SNI stays
//             mind.kranium.me). Needed locally: the public name is
//             Cloudflare-proxied and client certs do not traverse CF.
import { readFileSync } from 'node:fs';
import { lookup } from 'node:dns';
import https from 'node:https';
import WebSocket from 'ws';

const [crt, key, device, url = 'wss://mind.kranium.me/ws', originIp] = process.argv.slice(2);
const agent = new https.Agent({
  cert: readFileSync(crt),
  key: readFileSync(key),
  ...(originIp ? {
    lookup: (host, opts, cb) => cb(null, [{ address: originIp, family: 4 }]),
  } : {}),
});
const ws = new WebSocket(url, { agent });
ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps: ['ping'] })));
ws.on('message', (raw) => {
  const msg = JSON.parse(raw.toString());
  console.log(JSON.stringify(msg));
  if (msg.type === 'hello_ok') process.exit(0);
  if (msg.type === 'error') process.exit(1);
});
ws.on('error', (e) => { console.error('ws error:', e.message); process.exit(1); });
ws.on('unexpected-response', (_req, res) => { console.error('rejected:', res.statusCode); process.exit(1); });
setTimeout(() => { console.error('timeout'); process.exit(1); }, 8000).unref();
