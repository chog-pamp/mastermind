// Task 1.7 test: legacy-path cmd_up flow (direct to hub, x-client-cn header —
// TRANSITION MODE). Connects as pixel, runs the 'status' preset on rig, expects
// ack_up ok:true with real rig output. Usage: node test/ws-cmdup-legacy.mjs
import WebSocket from 'ws';

const hub = process.env.HUB || 'ws://127.0.0.1:7020/ws';
const ws = new WebSocket(hub, { headers: { 'x-client-cn': 'pixel' } });
ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device: 'pixel', caps: ['ping'] })));
let presetsSeen = false;
ws.on('message', (raw) => {
  const msg = JSON.parse(raw.toString());
  if (msg.type === 'hello_ok') return; // presets frame follows
  if (msg.type === 'presets' && !presetsSeen) {
    presetsSeen = true;
    ws.send(JSON.stringify({ type: 'cmd_up', target: 'rig', preset: 'status' }));
    return;
  }
  if (msg.type === 'ack_up') {
    const ok = msg.ok === true && msg.result && typeof msg.result.stdout === 'string';
    console.log(JSON.stringify({ ok: msg.ok, has_stdout: ok, preview: String(JSON.stringify(msg.result)).slice(0, 80) }));
    process.exit(ok ? 0 : 1);
  }
  if (msg.type === 'error') { console.log(JSON.stringify(msg)); process.exit(1); }
});
ws.on('error', (e) => { console.error('ws error:', e.message); process.exit(1); });
setTimeout(() => { console.error('timeout'); process.exit(1); }, 30000).unref();
