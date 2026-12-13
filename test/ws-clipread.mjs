// Task 1.8 test: phone → rig clipboard PULL via the 'clip-read' preset
// (cmd_up → shell → ack_up, unchanged v1.1 path). Optional env SEED_CLIP
// writes that text to the rig X display's clipboard first (via the same
// xclip the daemon would use) so the read-back has real content.
// Usage: node test/ws-clipread.mjs
import WebSocket from 'ws';
import { execFileSync } from 'node:child_process';
import { readdirSync } from 'node:fs';

const hub = process.env.HUB || 'ws://127.0.0.1:7020/ws';
const seed = process.env.SEED_CLIP || '';

// First X socket in /tmp/.X11-unix — same discovery the rig daemon uses.
const xdisp = readdirSync('/tmp/.X11-unix')
  .map(n => n.match(/^X(\d+)$/)?.[1])
  .filter(Boolean)
  .map(n => `:${n}`)
  .sort()[0];

if (seed && xdisp) {
  execFileSync('/bin/sh', ['-c', `echo -n '${seed}' | xclip -selection clipboard -i`],
    { env: { ...process.env, DISPLAY: xdisp } });
}

const ws = new WebSocket(hub, { headers: { 'x-client-cn': 'pixel' } });
ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device: 'pixel', caps: ['ping'] })));
ws.on('message', (raw) => {
  const msg = JSON.parse(raw.toString());
  if (msg.type === 'hello_ok') return;
  if (msg.type === 'presets') {
    ws.send(JSON.stringify({ type: 'cmd_up', target: 'rig', preset: 'clip-read' }));
    return;
  }
  if (msg.type === 'ack_up') {
    const ok = msg.ok === true;
    const out = msg.result?.stdout ?? '';
    console.log(JSON.stringify({ ok, stdout: out.slice(0, 120), display: xdisp || null }));
    process.exit(ok && out.length > 0 ? 0 : 1);
  }
  if (msg.type === 'error') { console.log(JSON.stringify(msg)); process.exit(1); }
});
ws.on('error', (e) => { console.error('ws error:', e.message); process.exit(1); });
setTimeout(() => { console.error('timeout'); process.exit(1); }, 30000).unref();
