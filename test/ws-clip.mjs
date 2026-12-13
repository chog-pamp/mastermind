// Task 1.8 test: global clipboard sync (protocol v1.2, additive).
// Legacy-header path (TRANSITION still on). Phases:
//   push      — connect pixel + samsung, pixel sends a clip, samsung must
//               receive { type:'clip', from:'pixel', text } (fan-out; the
//               sender itself must NOT receive its own clip back).
//   reconnect — a FRESH samsung connection must receive the latest clip as
//               the frame right after presets (catch-up, frame order holds).
//   oversize  — pixel sends 70 KB of text → error frame 'bad_clip', socket
//               stays open.
// Usage: node test/ws-clip.mjs <push|reconnect|oversize>
import WebSocket from 'ws';

const hub = process.env.HUB || 'ws://127.0.0.1:7020/ws';
const phase = process.argv[2] || 'push';

const open = (device) => new Promise((resolve, reject) => {
  const ws = new WebSocket(hub, { headers: { 'x-client-cn': device } });
  const frames = [];
  ws.on('open', () => ws.send(JSON.stringify({ type: 'hello', v: 1, device, caps: ['ping'] })));
  ws.on('message', (raw) => frames.push(JSON.parse(raw.toString())));
  ws.on('error', reject);
  // wait until presets has landed (frame #2 per the order rule)
  const ready = new Promise((res) => {
    const t = setInterval(() => {
      if (frames.some(f => f.type === 'presets')) { clearInterval(t); res(); }
    }, 50);
  });
  resolve({ ws, frames, ready });
});

const fail = (msg) => { console.log(JSON.stringify({ error: msg })); process.exit(1); };

if (phase === 'push') {
  const a = await open('pixel');    await a.ready;
  const b = await open('samsung');  await b.ready;
  const text = 'hello-from-test';
  const before = b.frames.length;
  a.ws.send(JSON.stringify({ type: 'clip', id: 'clip-test-1', text }));
  await new Promise(r => setTimeout(r, 1500));
  const got = b.frames.slice(before).find(f => f.type === 'clip');
  if (!got) fail('samsung did not receive the clip fan-out');
  if (got.from !== 'pixel' || got.text !== text || got.id !== 'clip-test-1')
    fail(`fan-out frame mismatch: ${JSON.stringify(got).slice(0, 120)}`);
  if (a.frames.some(f => f.type === 'clip')) fail('sender received its own clip back');
  console.log(JSON.stringify({ ok: true, fanout: true, from: got.from, id: got.id, len: got.text.length }));
  a.ws.close(); b.ws.close(); process.exit(0);
}

if (phase === 'reconnect') {
  const b = await open('samsung');
  await b.ready;
  // give the catch-up clip a beat to arrive after presets
  await new Promise(r => setTimeout(r, 800));
  const idxPreset = b.frames.findIndex(f => f.type === 'presets');
  const clip = b.frames.find(f => f.type === 'clip');
  if (!clip) fail('no catch-up clip after presets');
  if (clip.text !== 'hello-from-test') fail(`wrong catch-up text: ${clip.text.slice(0, 60)}`);
  // order rule: presets must precede the catch-up clip
  const idxClip = b.frames.findIndex(f => f.type === 'clip');
  if (idxClip < idxPreset) fail('catch-up clip arrived BEFORE presets');
  console.log(JSON.stringify({ ok: true, catchup: true, order: 'hello_ok,presets,clip', from: clip.from }));
  b.ws.close(); process.exit(0);
}

if (phase === 'oversize') {
  const a = await open('pixel'); await a.ready;
  a.ws.send(JSON.stringify({ type: 'clip', id: 'clip-too-big', text: 'x'.repeat(70 * 1024) }));
  await new Promise(r => setTimeout(r, 1000));
  const err = a.frames.find(f => f.type === 'error');
  if (!err) fail('no error frame for 70 KB clip');
  if (err.code !== 'bad_clip') fail(`unexpected error code: ${err.code}`);
  console.log(JSON.stringify({ ok: true, rejected: err.code, message: err.message }));
  a.ws.close(); process.exit(0);
}

fail(`unknown phase: ${phase}`);
