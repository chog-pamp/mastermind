#!/usr/bin/env node
// Task 3.8 (v0.21.0) — Claude Code PreToolUse hook → Mastermind AI approvals.
//
// Reads the hook JSON from stdin ({ tool_name, tool_input, cwd, ... }),
// POSTs an approval request to the hub, long-polls for the phone's decision,
// then exits 0 (allow / always) or 2 (deny / timeout / error). Claude Code
// treats exit 2 as "block this tool call" and feeds stderr back to the model.
//
// Config (first match wins):
//   token: MIND_APPROVAL_TOKEN env, then argv[2] / MIND_APPROVAL_TOKEN_FILE,
//          then ~/.config/mastermind/approval-token, then <repo>/data/approval-token
//   hub:   MIND_HUB_URL env, then ~/.config/mastermind/hub-url,
//          then http://127.0.0.1:7020 (the hook runs on the rig, next to the hub)
import { readFileSync, existsSync } from 'node:fs';
import { homedir } from 'node:os';
import { join, basename, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');

function readStdin() {
  return new Promise(resolve => {
    let buf = '';
    process.stdin.setEncoding('utf8');
    process.stdin.on('data', c => { buf += c; });
    process.stdin.on('end', () => resolve(buf));
    process.stdin.on('error', () => resolve(buf));
    // Claude Code always closes stdin; guard against a stuck pipe anyway.
    setTimeout(() => resolve(buf), 5_000).unref();
  });
}

function token() {
  if (process.env.MIND_APPROVAL_TOKEN) return process.env.MIND_APPROVAL_TOKEN.trim();
  const candidates = [
    process.argv[2],
    process.env.MIND_APPROVAL_TOKEN_FILE,
    join(homedir(), '.config', 'mastermind', 'approval-token'),
    join(ROOT, 'data', 'approval-token'),
  ].filter(Boolean);
  for (const p of candidates) {
    try {
      if (existsSync(p)) {
        const t = readFileSync(p, 'utf8').trim();
        if (t) return t;
      }
    } catch { /* try next */ }
  }
  return '';
}

function hubUrl() {
  if (process.env.MIND_HUB_URL) return process.env.MIND_HUB_URL.replace(/\/+$/, '');
  const p = join(homedir(), '.config', 'mastermind', 'hub-url');
  try {
    if (existsSync(p)) {
      const u = readFileSync(p, 'utf8').trim();
      if (u) return u.replace(/\/+$/, '');
    }
  } catch { /* default */ }
  return 'http://127.0.0.1:7020';
}

// Compact human-readable detail: the command for Bash, the path for file
// tools, otherwise the JSON payload (capped — the phone shows ~4 KB).
function describe(tool, input) {
  if (!input || typeof input !== 'object') return '';
  if (typeof input.command === 'string') return input.command.slice(0, 4000);
  if (typeof input.file_path === 'string') {
    const extra = typeof input.content === 'string' ? `\n${input.content.slice(0, 600)}`
      : typeof input.new_string === 'string' ? `\n→ ${input.new_string.slice(0, 600)}` : '';
    return (input.file_path + extra).slice(0, 4000);
  }
  try { return JSON.stringify(input).slice(0, 4000); } catch { return ''; }
}

const HIGH_RISK = [
  /\brm\s+(-[a-zA-Z]*[rf][a-zA-Z]*\s+)+/, /\brm\s+-rf\b/, /\bsudo\b/,
  /\bmkfs\b/, /\bdd\s+if=/, /\bshutdown\b/, /\breboot\b/,
  /\bgit\s+push\s+.*(--force|-f)\b/, /\bgit\s+reset\s+--hard\b/,
  /\bchmod\s+-R\s+777\b/, /\b(curl|wget)\b[^|]*\|\s*(ba)?sh\b/,
  /:\(\)\s*\{.*\};:/, /\bkillall\b/, /\bpkill\s+-9\b/,
];
function riskOf(tool, detail) {
  if (tool === 'Bash' && HIGH_RISK.some(re => re.test(detail))) return 'high';
  return 'low';
}

const block = (reason) => {
  process.stderr.write(`[mastermind approval] ${reason}\n`);
  process.exit(2);
};

const raw = await readStdin();
let hook = {};
try { hook = JSON.parse(raw || '{}'); } catch { hook = {}; }

const tok = token();
if (!tok) block('no approval token — set MIND_APPROVAL_TOKEN or create data/approval-token');
const base = hubUrl();
const tool = typeof hook.tool_name === 'string' && hook.tool_name ? hook.tool_name : 'Unknown';
const input = hook.tool_input && typeof hook.tool_input === 'object' ? hook.tool_input : {};
const cwd = typeof hook.cwd === 'string' && hook.cwd ? hook.cwd : process.cwd();
const project = basename(cwd) || 'unknown';
const detail = describe(tool, input);
const risk = riskOf(tool, detail);

let id;
try {
  const res = await fetch(`${base}/approvals`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', authorization: `Bearer ${tok}` },
    body: JSON.stringify({ source: 'claude-code', project, tool, detail, risk }),
    signal: AbortSignal.timeout(15_000),
  });
  if (!res.ok) {
    const text = await res.text().catch(() => '');
    block(`POST /approvals HTTP ${res.status} ${text.slice(0, 200)}`);
  }
  const body = await res.json();
  id = body?.id;
  if (!id) block('hub returned no approval id');
} catch (e) {
  block(`hub unreachable at ${base}: ${e.message}`);
}

try {
  const res = await fetch(`${base}/approvals/${encodeURIComponent(id)}?wait=1`, {
    headers: { authorization: `Bearer ${tok}` },
    signal: AbortSignal.timeout(100_000), // hub long-poll caps at 90 s
  });
  if (!res.ok) block(`GET /approvals/${id} HTTP ${res.status}`);
  const body = await res.json();
  const decision = body?.decision;
  if (decision === 'allow' || decision === 'always') {
    process.stderr.write(`[mastermind approval] ${decision}: ${tool} in ${project}\n`);
    process.exit(0);
  }
  block(decision ? `denied by phone (${decision}): ${tool} in ${project}`
    : `no answer within 90 s — denied: ${tool} in ${project}`);
} catch (e) {
  block(`decision wait failed: ${e.message}`);
}
