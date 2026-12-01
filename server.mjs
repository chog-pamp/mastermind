// mastermind — control plane scaffold (Task 1.1)
// Fastify + better-sqlite3, pm2-managed, 127.0.0.1:7020.
// Auth model (settled): per-device mTLS client certs, CN → device mapping,
// MIND_TOKEN bearer reserved for server-to-server webhooks only.
import Fastify from 'fastify';
import Database from 'better-sqlite3';
import { readFileSync, mkdirSync, existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

process.loadEnvFile(); // .env — MIND_TOKEN lives here, never in code

const ROOT = dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.PORT || 7020);
const HOST = process.env.HOST || '127.0.0.1';

// --- state ---------------------------------------------------------------
mkdirSync(join(ROOT, 'data'), { recursive: true });
const db = new Database(join(ROOT, 'data', 'mastermind.db'));
db.pragma('journal_mode = WAL');
db.exec(readFileSync(join(ROOT, 'migrations', '001-init.sql'), 'utf8'));

// Bootstrap import: devices.json seeds the inventory exactly once.
// JSON is retired as state after this — SQLite is the source of record.
if (!db.prepare('SELECT 1 FROM config WHERE key = ?').get('imported_from_json')) {
  const inv = JSON.parse(readFileSync(join(ROOT, 'devices.json'), 'utf8'));
  const ins = db.prepare(`INSERT INTO devices
    (id, wg_ip, role, kind, capabilities, vpn_enrolled, cert_cn)
    VALUES (?, ?, ?, ?, ?, ?, ?)`);
  const tx = db.transaction(() => {
    for (const [id, d] of Object.entries(inv)) {
      ins.run(
        id, d.wg_ip ?? null, d.role, d.role, // kind defaults to role until onboarding refines it
        d.capabilities ? JSON.stringify(d.capabilities) : null,
        d.vpn_enrolled ? 1 : 0,
        d.cert_cn ?? id, // scaffold assumption: cert CN == device id
      );
    }
    db.prepare('INSERT INTO config (key, value) VALUES (?, ?)')
      .run('imported_from_json', new Date().toISOString());
  });
  tx();
  console.log('[mastermind] imported devices.json into sqlite');
}

// --- auth hook (pluggable) ------------------------------------------------
// Placeholder for Caddy-terminated mTLS: in production the client cert is
// verified at the proxy and its CN arrives here; CN must map to a device row.
// Returns { device } or { error }.
export function verifyCert(request) {
  const cn = request.headers['x-client-cn']; // Caddy placeholder until mTLS lands
  if (!cn) return { error: 'no client certificate' };
  const device = db.prepare('SELECT id FROM devices WHERE cert_cn = ?').get(cn);
  if (!device) return { error: `unknown certificate CN: ${cn}` };
  return { device: device.id };
}

// Bearer fallback — ONLY for server-to-server webhooks (PhoneBox etc.),
// never for device requests. Devices authenticate with mTLS, no tokens.
function verifyBearer(request) {
  const auth = request.headers.authorization || '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7) : '';
  return token.length > 0 && token === process.env.MIND_TOKEN;
}

const deviceAuth = async (request, reply) => {
  const cert = verifyCert(request);
  if (!cert.error) { request.device = cert.device; return; }
  if (verifyBearer(request)) { request.device = '_webhook'; return; }
  return reply.code(403).send({ error: cert.error });
};

// --- app ------------------------------------------------------------------
const app = Fastify({ logger: true });

app.get('/health', async () => ({ ok: true }));

app.get('/devices', { preHandler: deviceAuth }, async () =>
  db.prepare('SELECT * FROM devices').all()
    .map(d => ({ ...d, capabilities: d.capabilities ? JSON.parse(d.capabilities) : null })));

app.get('/devices/:id', { preHandler: deviceAuth }, async (req, reply) => {
  const d = db.prepare('SELECT * FROM devices WHERE id = ?').get(req.params.id);
  if (!d) return reply.code(404).send({ error: 'unknown device' });
  return { ...d, capabilities: d.capabilities ? JSON.parse(d.capabilities) : null };
});

app.listen({ port: PORT, host: HOST });
