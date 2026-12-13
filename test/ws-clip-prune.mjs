// Task 1.8 test: clip_history prune — 55 rapid pushes must leave exactly the
// last 50 rows (prune runs on every insert, server-side).
// Usage: node test/ws-clip-prune.mjs  (then check with the .cjs one-liner)
import WebSocket from 'ws';
const ws = new WebSocket('ws://127.0.0.1:7020/ws', { headers: { 'x-client-cn': 'pixel' } });
ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device: 'pixel', caps: [] })));
ws.on('message', (raw) => {
  const m = JSON.parse(raw.toString());
  if (m.type === 'presets') {
    for (let i = 0; i < 55; i++) ws.send(JSON.stringify({ type: 'clip', id: 'prune-' + i, text: 't' + i }));
    setTimeout(() => process.exit(0), 2000);
  }
  if (m.type === 'error') { console.log(JSON.stringify(m)); process.exit(1); }
});
