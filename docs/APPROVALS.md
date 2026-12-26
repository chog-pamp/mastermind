# AI-agent approvals (Task 3.8, v0.21.0)

Permission prompts from AI coding agents (Claude Code first) show up on the
Mastermind phone as a full-screen PANEL overlay: **Allow**, **Deny**, **Always
allow**. High-risk requests show a red banner with a 60 s countdown, auto-deny
when it hits zero, and **Allow** needs a second tap (**Confirm**). The phone
also gets a system notification for every new request, and multiple requests
queue.

The hub is the broker: the agent asks, the hub pushes over WS, the phone
answers, the agent's long-poll resolves.

## 1. Hub side

The hub creates `~/homelab/mastermind/data/approval-token` at boot if it does
not exist: 32 random bytes as 64 hex chars, `chmod 600`. It is a **separate**
bearer from `MIND_TOKEN` and from device mTLS — only the agent routes use it.

```bash
# read the token (never commit it, never paste it into chat)
cat ~/homelab/mastermind/data/approval-token
```

Agent routes:

| Method | Path | Auth | Purpose |
| --- | --- | --- | --- |
| `POST` | `/approvals` | `Authorization: Bearer <approval-token>` | create a request → `201 {id}` |
| `GET` | `/approvals/:id?wait=1` | same bearer | long-poll ≤90 s → `{decision}` |
| `GET` | `/approvals?pending=1` | device auth | pending list (phone/debug) |
| `POST` | `/approvals/:id/decide` | device auth | REST alternative to the WS answer |

`decision` is `allow`, `deny` or `always`. While pending it is `null`. On a
90 s long-poll timeout the response is `{decision: null, timeout: true}`.
Pending rows older than 15 min are auto-denied by a hub sweeper.

## 2. Claude Code hook setup

The hook lives at `~/homelab/mastermind/scripts/claude-approval-hook.mjs`. It
reads Claude Code's `PreToolUse` JSON from stdin (`tool_name`, `tool_input`,
`cwd`), POSTs to the hub, long-polls, and exits:

- `0` → allow / always
- `2` → deny, timeout, or hub unreachable (Claude Code blocks the tool call
  and feeds the stderr reason back to the model)

### Token + hub URL for the hook

The hook runs on the rig, next to the hub, so the default hub URL is
`http://127.0.0.1:7020` (no Caddy/mTLS needed). It looks for the token in
this order:

1. `MIND_APPROVAL_TOKEN` env var
2. `argv[2]` or `MIND_APPROVAL_TOKEN_FILE` (path to a token file)
3. `~/.config/mastermind/approval-token`
4. `~/homelab/mastermind/data/approval-token`

Hub URL order: `MIND_HUB_URL` env, then `~/.config/mastermind/hub-url`, then
`http://127.0.0.1:7020`.

Recommended one-time setup (copies the token out of the repo, mode 600):

```bash
mkdir -p ~/.config/mastermind
cp ~/homelab/mastermind/data/approval-token ~/.config/mastermind/approval-token
chmod 600 ~/.config/mastermind/approval-token
echo 'http://127.0.0.1:7020' > ~/.config/mastermind/hub-url
```

Or use env vars instead:

```bash
export MIND_HUB_URL=http://127.0.0.1:7020
export MIND_APPROVAL_TOKEN=$(cat ~/homelab/mastermind/data/approval-token)
```

### `~/.claude/settings.json`

Add a `PreToolUse` hook for the tools that can change things (skip read-only
tools so browsing the repo does not spam the phone):

```json
{
  "hooks": {
    "PreToolUse": [
      {
        "matcher": "Bash|Edit|Write|MultiEdit|NotebookEdit",
        "hooks": [
          {
            "type": "command",
            "command": "node /home/leo/homelab/mastermind/scripts/claude-approval-hook.mjs"
          }
        ]
      }
    ]
  }
}
```

Use `"matcher": "*"` to gate every tool call. The hook takes no arguments; a
different hub or token file is configured through the env vars above.

### Risk heuristic

`Bash` commands matching destructive patterns are flagged `high` (red banner,
60 s countdown, second tap to allow): `rm -rf`, `sudo`, `mkfs`, `dd if=`,
`shutdown`/`reboot`, `git push --force`, `git reset --hard`, `chmod -R 777`,
`curl|sh`, `wget|sh`, fork bombs, `killall`, `pkill -9`. Everything else is
`low` (no countdown, single-tap Allow). Edit the `HIGH_RISK` list in the hook
to tune it.

### Manual test

```bash
# 1) phone/tablet connected (or use test/approvals-test.mjs)
# 2) ask for an approval:
echo '{"tool_name":"Bash","tool_input":{"command":"ls -la"},"cwd":"/home/leo/homelab/mastermind"}' \
  | node ~/homelab/mastermind/scripts/claude-approval-hook.mjs
# exits 0 on Allow/Always allow, 2 on Deny or after the 90 s timeout
```

## 3. Phone UI

- **PANEL overlay**: project, tool, detail, source; buttons Deny / Allow and
  Always allow. High risk adds the red "HIGH RISK — auto-deny in Ns" banner
  and turns Allow into a two-tap Confirm.
- **Notification**: a high-importance "Approval needed: <project>" (or
  "⚠ High-risk approval: <project>") notification; tapping opens the app.
- **Queue**: several pending requests are shown one at a time (oldest
  first); the overlay notes how many are queued. A decision is sent as the
  `approval_resp` WS frame; the hub broadcasts `approval_done` and every
  device drops the entry.
- **Replay**: a phone that reconnects gets pending requests replayed after
  the clip catch-up, so nothing is lost across a drop.

## 4. Security notes

- The token file is `chmod 600` and gitignored (`data/` is not committed).
- Agent routes accept only the approval bearer; device routes accept only
  device auth. Do not put the token in a repo or in a shared shell profile.
- High-risk requests fail closed: no answer within 60 s (phone countdown) or
  90 s (hub long-poll) means deny.
- `always` is recorded as the decision; remembering it across requests is the
  agent/tool's job for now (the hub does not auto-allow later requests).
