// Mastermind desktop UI — plain JS (no framework), Operate-mode behavior:
// every section has loading/empty/error states; status chip follows the
// daemon's broadcast events; destructive buttons are danger-styled.

const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;

const $ = (id) => document.getElementById(id);
const fmtSize = (n) =>
  n >= 1048576 ? `${(n / 1048576).toFixed(1)} MB`
  : n >= 1024 ? `${(n / 1024).toFixed(1)} KB`
  : `${n} B`;

function setStatus(status) {
  const dot = $("conn-dot");
  const text = $("conn-text");
  dot.className = "dot " + (
    status === "online" ? "dot-green"
    : status === "not enrolled" ? "dot-red"
    : status === "reconnecting" ? "dot-amber"
    : "dot-grey"
  );
  text.textContent = status === "online" ? "Connected" : status;
}

function setError(id, msg) {
  const el = $(id);
  el.textContent = msg || "";
  el.classList.toggle("error", !!msg);
}

// --- Connection + Fleet ------------------------------------------------------

let enrolled = false;

async function refreshSnapshot() {
  const s = await invoke("snapshot");
  enrolled = s.enrolled;
  $("enroll-card").classList.toggle("hidden", s.enrolled);
  $("clip-backend").textContent = s.clipBackend;
  $("conn-input").textContent = "Remote input: " + (s.inputReady ? "ready" : "unavailable") +
    (s.inputBackend ? " — " + s.inputBackend : "");
  $("conn-screen").textContent = "Screen streaming: " + (s.screenReady ? "ready" : "unavailable") +
    (s.screenBackend ? " — " + s.screenBackend : "");
  if (!s.enrolled) {
    setStatus("not enrolled");
    $("conn-device").textContent = "";
    $("conn-hub").textContent = s.configPath;
    return;
  }
  $("conn-device").textContent = s.deviceId;
  $("conn-hub").textContent = s.hubUrl;
  if (s.status) setStatus(s.status);
  renderPresets(s.presets);
}

async function refreshFleet() {
  if (!enrolled) {
    $("fleet-body").innerHTML = '<div class="state muted">not enrolled — see the Enroll card below</div>';
    return;
  }
  $("fleet-body").innerHTML = '<div class="state muted">loading…</div>';
  setError("file-result", "");
  try {
    const rows = await invoke("devices");
    if (!rows.length) {
      $("fleet-body").innerHTML = '<div class="state muted">no devices in the fleet</div>';
      return;
    }
    $("fleet-body").innerHTML = rows.map((d) => `
      <div class="fleet-row">
        <span class="dot ${d.online ? "dot-green" : "dot-grey"}"></span>
        <span class="fleet-id">${d.id}</span>
        <span class="fleet-meta">
          <span>${d.kind || d.role || ""}</span>
          ${d.battery != null ? `<span>${d.charging ? "⚡" : ""}${d.battery}%</span>` : ""}
          <span>${d.online ? "online" : "offline"}</span>
        </span>
      </div>`).join("");
    // Cmd targets: every device; current device first.
    const sel = $("cmd-target");
    const current = rows.find((d) => d.online) || rows[0];
    sel.innerHTML = rows.map((d) => `<option value="${d.id}">${d.id}</option>`).join("");
    if (current) sel.value = current.id;
  } catch (e) {
    $("fleet-body").innerHTML = `<div class="state error">fleet error: ${String(e)}</div>`;
  }
}

// --- Clipboard ---------------------------------------------------------------

function clipLine(detail) {
  $("clip-last").textContent = detail;
}

// v1.8 (Task 3.1) — inbound notify_evt feed (newest first, keep 30).
const notifFeed = [];
function notifLine(d) {
  const empty = $("notif-empty");
  if (empty) empty.remove();
  const ts = d.ts ? new Date(d.ts).toLocaleTimeString() : "";
  notifFeed.unshift(
    `<div><div><strong>${escapeHtml(d.title || d.app)}</strong> <span class="muted tiny">${escapeHtml(d.app)} · ${escapeHtml(d.from)}${ts ? " · " + ts : ""}</span></div><div class="muted small">${escapeHtml(d.text || "")}</div></div>`
  );
  if (notifFeed.length > 30) notifFeed.length = 30;
  $("notif-feed").innerHTML = notifFeed.join("");
}
function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}

// v0.17.0 (Task 3.4) — image clips received from the fleet: decode the
// base64 in the webview (img data URL). Preview only, no clipboard write.
function clipImageLine(d) {
  const wrap = $("clip-images");
  if (!wrap || !d || !d.b64 || !d.mime) return;
  const el = document.createElement("div");
  el.className = "clip-image";
  const img = document.createElement("img");
  img.src = `data:${d.mime};base64,${d.b64}`;
  img.alt = `clipboard image from ${d.from || "?"}`;
  const cap = document.createElement("div");
  cap.className = "muted tiny";
  cap.textContent = `image from ${d.from || "?"}`;
  el.appendChild(img);
  el.appendChild(cap);
  wrap.prepend(el);
  while (wrap.children.length > 3) wrap.lastChild.remove();
}

// v0.17.0 (Task 3.4) — now-playing per device + transport buttons. The hub
// fans out media_state and replays the latest states on connect, so no REST
// call is needed here; buttons send media_cmd to the device that owns the
// state (the phone's notification PendingIntents do the actual work).
const mediaStates = new Map();
function renderMedia() {
  const wrap = $("media-feed");
  if (!wrap || !mediaStates.size) return;
  const empty = $("media-empty");
  if (empty) empty.remove();
  wrap.innerHTML = [...mediaStates.values()].map((m) => `
    <div class="media-row">
      <div class="media-meta">
        <div><strong>${escapeHtml(m.title || "(no title)")}</strong> <span class="muted tiny">${escapeHtml(m.artist || "")}</span></div>
        <div class="muted tiny">${escapeHtml(m.app || "")} · ${escapeHtml(m.from)} · ${m.playing ? "▶ playing" : "⏸ paused"}</div>
      </div>
      <div class="media-btns">
        <button class="btn ghost small" data-media="prev" data-target="${escapeHtml(m.from)}">⏮</button>
        <button class="btn ghost small" data-media="${m.playing ? "pause" : "play"}" data-target="${escapeHtml(m.from)}">${m.playing ? "⏸" : "▶"}</button>
        <button class="btn ghost small" data-media="next" data-target="${escapeHtml(m.from)}">⏭</button>
      </div>
    </div>`).join("");
  for (const b of wrap.querySelectorAll("[data-media]")) {
    b.addEventListener("click", async () => {
      const target = b.dataset.target;
      const action = b.dataset.media;
      setError("media-result", `${action} → ${target}…`);
      try {
        await invoke("media_cmd", { target, action });
      } catch (e) {
        setError("media-result", `failed: ${String(e)}`);
      }
    });
  }
}
function mediaLine(d) {
  if (!d || !d.from) return;
  mediaStates.set(d.from, d);
  renderMedia();
}

// --- Rig commands ------------------------------------------------------------

function renderPresets(presets) {
  if (!presets || !presets.length) return; // keep the empty state visible
  $("cmd-presets").innerHTML = presets.map((p) => `
    <button class="btn" data-preset="${p.name}">${p.label || p.name}</button>
  `).join("");
  for (const btn of $("cmd-presets").querySelectorAll("button")) {
    btn.addEventListener("click", () => runPreset(btn));
  }
}

async function runPreset(btn) {
  const target = $("cmd-target").value;
  const preset = btn.dataset.preset;
  if (!target) return setError("cmd-result", "no target device");
  setError("cmd-result", `running ${preset} on ${target}…`);
  btn.disabled = true;
  try {
    const id = await invoke("send_cmd", { target, preset });
    // Result arrives via the AckUp event; remember which id we fired.
    pendingAck.set(id, { preset, target, btn });
    setTimeout(() => {
      if (pendingAck.has(id)) {
        pendingAck.delete(id);
        btn.disabled = false;
        setError("cmd-result", `${preset}: no ack within 10 s`, true);
      }
    }, 10000);
  } catch (e) {
    setError("cmd-result", `failed: ${String(e)}`);
    btn.disabled = false;
  }
}

const pendingAck = new Map();

// --- Files -------------------------------------------------------------------

let currentShare = "";
let currentPath = "";

async function refreshShares() {
  if (!enrolled) {
    $("file-share").innerHTML = '<option value="">not enrolled</option>';
    return;
  }
  try {
    const res = await invoke("shares_list");
    const shares = res.shares || [];
    $("file-share").innerHTML = shares.length
      ? shares.map((s) => `<option value="${s.name}">${s.name}${s.rw === false ? " (ro)" : ""}</option>`).join("")
      : '<option value="">no shares granted</option>';
    currentShare = shares.length ? shares[0].name : "";
    currentPath = "";
    if (currentShare) listFiles();
  } catch (e) {
    $("file-share").innerHTML = '<option value="">error</option>';
    setError("file-result", `shares: ${String(e)}`);
  }
}

async function listFiles() {
  if (!currentShare) {
    $("file-list").innerHTML = '<div class="state muted">no share selected</div>';
    return;
  }
  $("file-list").innerHTML = '<div class="state muted">loading…</div>';
  try {
    const res = await invoke("share_files", { share: currentShare, path: currentPath });
    const entries = res.entries || [];
    $("file-path").textContent = `${currentShare}/${currentPath || ""}`;
    const up = currentPath
      ? `<div class="file-row"><span class="file-name dir" id="go-up">↩ ..</span></div>`
      : "";
    $("file-list").innerHTML =
      (entries.length ? "" : '<div class="state muted">empty folder</div>') + up +
      entries.map((e, i) => `
        <div class="file-row">
          <span class="file-name ${e.isDir ? "dir" : ""}" data-i="${i}">${e.isDir ? "▸" : "📄"} ${e.name}</span>
          <span class="file-size">${e.isDir ? "" : fmtSize(e.size)}</span>
          ${e.isDir ? "" : `<button class="btn ghost small" data-dl="${i}">Download</button>
                            <button class="btn danger small" data-del="${i}">Delete</button>`}
        </div>`).join("");
    for (const el of $("file-list").querySelectorAll(".file-name")) {
      el.addEventListener("click", () => {
        const e = entries[+el.dataset.i];
        if (e.isDir) {
          currentPath = currentPath ? `${currentPath}/${e.name}` : e.name;
          listFiles();
        }
      });
    }
    const upEl = $("go-up");
    if (upEl) upEl.addEventListener("click", () => {
      currentPath = currentPath.split("/").slice(0, -1).join("/");
      listFiles();
    });
    for (const b of $("file-list").querySelectorAll("[data-dl]")) {
      b.addEventListener("click", async () => {
        const e = entries[+b.dataset.dl];
        setError("file-result", `downloading ${e.name}…`);
        try {
          const where = await invoke("share_download", { share: currentShare, path: currentPath ? `${currentPath}/${e.name}` : e.name });
          setError("file-result", `saved ${where}`);
        } catch (err) {
          setError("file-result", `download failed: ${String(err)}`);
        }
      });
    }
    for (const b of $("file-list").querySelectorAll("[data-del]")) {
      b.addEventListener("click", async () => {
        const e = entries[+b.dataset.del];
        if (!confirm(`Delete ${currentShare}/${currentPath}/${e.name}?`)) return;
        setError("file-result", `deleting ${e.name}…`);
        try {
          const msg = await invoke("share_delete", { share: currentShare, path: currentPath ? `${currentPath}/${e.name}` : e.name });
          setError("file-result", msg);
          listFiles();
        } catch (err) {
          setError("file-result", `delete failed: ${String(err)}`);
        }
      });
    }
  } catch (e) {
    $("file-list").innerHTML = `<div class="state error">${String(e)}</div>`;
  }
}

// --- wiring ------------------------------------------------------------------

$("btn-refresh-fleet").addEventListener("click", refreshFleet);
$("file-share").addEventListener("change", (ev) => {
  currentShare = ev.target.value;
  currentPath = "";
  listFiles();
});
$("btn-upload").addEventListener("click", async () => {
  if (!currentShare) return setError("file-result", "no share selected");
  setError("file-result", "pick a file…");
  try {
    const msg = await invoke("share_upload", { share: currentShare, path: currentPath });
    setError("file-result", msg);
    listFiles();
  } catch (e) {
    if (String(e).includes("no file picked")) setError("file-result", "");
    else setError("file-result", `upload failed: ${String(e)}`);
  }
});

listen("mm", (e) => {
  const ev = e.payload;
  if (ev.kind === "Status") setStatus(ev.data);
  if (ev.kind === "Presets") renderPresets(ev.data);
  if (ev.kind === "Clip") clipLine(`last: ${ev.data.dir} — ${ev.data.detail}`);
  if (ev.kind === "ClipImage") clipImageLine(ev.data);
  if (ev.kind === "Notify") notifLine(ev.data);
  if (ev.kind === "Media") mediaLine(ev.data);
  if (ev.kind === "MediaAck") {
    setError("media-result", ev.data.ok ? "ok" : `failed${ev.data.error ? ": " + ev.data.error : ""}`);
  }
  if (ev.kind === "AckUp") {
    const fired = pendingAck.get(ev.data.id);
    if (fired) {
      pendingAck.delete(ev.data.id);
      fired.btn.disabled = false;
      const preview = typeof ev.data.result === "string"
        ? ev.data.result
        : JSON.stringify(ev.data.result).slice(0, 400);
      $("cmd-result").textContent = `${fired.preset} on ${fired.target}: ${ev.data.ok ? "ok" : "FAILED"}\n${preview || ""}`;
      $("cmd-result").classList.toggle("error", !ev.data.ok);
      $("cmd-result").classList.toggle("ok", ev.data.ok);
    }
  }
});

refreshSnapshot().then(() => {
  refreshFleet();
  refreshShares();
});
setInterval(() => { if (enrolled) refreshFleet(); }, 15000);
