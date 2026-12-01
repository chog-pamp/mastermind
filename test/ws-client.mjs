#!/usr/bin/env node
// test/ws-client.mjs — Mastermind protocol v1 test client (Task 1.2).
// Speaks the WS protocol of docs/PROTOCOL.md so the full flow is verifiable
// end-to-end without a real client app. node file.mjs works (node -e does not
// on this rig — known quirk, do not inline this).
//
// Usage:
//   node test/ws-client.mjs [device] [--duration=SECONDS] [--url=ws://127.0.0.1:7020/ws]
//
// Behavior: connects with x-client-cn=<device> (mTLS placeholder), sends
// hello v:1, then heartbeats every heartbeat_interval seconds. On a cmd:
//   action "ping"  → ack ok:true {pong:<ms>}
//   anything else  → ack ok:false {error:'unsupported action'}
// Every frame in/out is printed as one JSON line for the verification trail.
import WebSocket from 'ws';

const args = process.argv.slice(2);
const device = args.find(a => !a.startsWith('--')) || 'pixel';
const durArg = args.find(a => a.startsWith('--duration='));
const urlArg = args.find(a => a.startsWith('--url='));
const DURATION = durArg ? Number(durArg.split('=')[1]) : 10; // s; 0 = stay until killed
const URL = urlArg ? urlArg.split('=')[1] : 'ws://127.0.0.1:7020/ws';

const log = (dir, frame) => console.log(JSON.stringify({ t: new Date().toISOString(), dir, ...frame }));
let hbTimer = null;
let hbInterval = 30;

const ws = new WebSocket(URL, { headers: { 'x-client-cn': device } });

ws.on('open', () => {
  log('out', { type: 'hello', v: 1, device, caps: ['ping'] });
  ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps: ['ping'] }));
});

ws.on('message', raw => {
  let frame;
  try { frame = JSON.parse(raw.toString()); } catch { return log('in', { raw: raw.toString() }); }
  log('in', frame);

  if (frame.type === 'hello_ok') {
    hbInterval = frame.heartbeat_interval ?? 30;
    const beat = () => {
      const hb = { type: 'hb', battery: 87, charging: false, screen: true };
      log('out', hb);
      ws.send(JSON.stringify(hb));
    };
    beat(); // first hb right away, then every heartbeat_interval
    if (DURATION === 0 || hbInterval < DURATION) hbTimer = setInterval(beat, hbInterval * 1000);
  }

  if (frame.type === 'cmd') {
    const ack = frame.action === 'ping'
      ? { type: 'ack', id: frame.id, ok: true, result: { pong: Date.now() } }
      : { type: 'ack', id: frame.id, ok: false, result: { error: 'unsupported action' } };
    log('out', ack);
    ws.send(JSON.stringify(ack));
  }
});

ws.on('close', (code, reason) => {
  log('in', { type: 'ws_close', code, reason: reason.toString() });
  clearInterval(hbTimer);
  process.exit(0);
});
ws.on('error', err => { console.log(JSON.stringify({ t: new Date().toISOString(), error: err.message })); process.exit(1); });

if (DURATION > 0) setTimeout(() => { log('out', { type: 'client_exit' }); ws.close(1000, 'test client done'); }, DURATION * 1000);
