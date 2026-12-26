package me.kranium.mastermind

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.app.PendingIntent
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import rikka.shizuku.Shizuku

// Task 2.0a — a preset as advertised in the v1.3 `presets` catalog frame
// (destructive presets are PIN-gated in the UI before the cmd_up is sent).
data class PresetInfo(val name: String, val label: String, val destructive: Boolean)

// Task 3.0 (v1.7) — one row of the `actions` catalog frame: shell (rig
// command + run_mode) or phone (native action type + params). `spec` is the
// raw JSON object so the editor can round-trip command/run_mode/type/params.
data class ActionInfo(
    val id: String,
    val label: String,
    val kind: String,
    val target: String,
    val spec: JSONObject,
    val destructive: Boolean,
)

// Task 3.1 (v1.8) — a notification mirrored by another fleet device.
data class FleetNotif(
    val id: String,
    val from: String,
    val app: String,
    val title: String,
    val text: String,
    val ts: Long,
)

// Task 3.8 (v1.14) — an AI-agent permission prompt awaiting a decision.
data class ApprovalReq(
    val id: String,
    val source: String,
    val project: String,
    val tool: String,
    val detail: String,
    val risk: String,
    val ts: Long,
)

// Mastermind Android client (Task 1.4b) — foreground service speaking the
// Mastermind WS protocol v1 (docs/PROTOCOL.md), same cycle as the Rust
// reference client (client/src/main.rs):
//
//   connect → hello {v:1, device, caps} within 5s → hello_ok(heartbeat_interval)
//   hb {battery, charging, screen} every heartbeat_interval — REAL battery APIs
//   cmd → ack within 30s (ok:false + error for anything we cannot run)
//
// Actions: ping → {pong}; tasker.* → Android broadcast with payload extras
// (Tasker "Intent Received" bridge); native actions since v0.2.0:
//   notify {title,text}           → NotificationManager post (id = cmd id hash)
//   open_url {url}                → ACTION_VIEW (https links + app deep-links)
//   flashlight {on}               → CameraManager.setTorchMode
//   volume {stream,level}         → AudioManager.setStreamVolume
//   dnd {on}                      → setInterruptionFilter (needs policy access)
//   clipboard_write {text}        → ClipboardManager (focused-window limits A10+)
//   shizuku {command}             → EXPERIMENTAL Shevery/Shizuku shell bridge
// unknown → ok:false. Toast on every ack.
// Reconnect with 1s → 60s exponential backoff, reset after a real session.
// Every command + a /devices snapshot land in the SQLite cache (CacheDb).
class MastermindService : Service() {

    companion object {
        const val CHANNEL_ID = "mastermind"
        const val APPROVAL_CHANNEL_ID = "approvals"
        const val NOTIF_ID = 1
        const val UPDATE_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        const val HELLO_TIMEOUT_MS = 5_000L
        const val BACKOFF_MIN = 1L
        const val BACKOFF_MAX = 60L
        const val MAX_RESULT_BYTES = 4 * 1024
        const val CLOSED = "\u0000__closed__"
        // notify() ids must never collide with NOTIF_ID (1, the foreground notif).
        const val NOTIFY_ID_BASE = 10
        const val NOTIFY_ID_RANGE = 100_000

        // Caps advertised in hello and shown live on the config screen (v0.2.0).
        // tasker.* stays; everything else runs natively in the app.
        // v0.18.0 (Task 3.5): `input_sink` / `screen_src` are DYNAMIC — added by
        // computeCaps() only while the accessibility service / the
        // MediaProjection capture session is actually available.
        val BASE_CAPS = listOf(
            "ping", "tasker", "notify", "open_url", "flashlight",
            "volume", "dnd", "clipboard_write", "shizuku"
        )
        val CAPS = BASE_CAPS

        // Cheap status channel for the config screen (UI polls this).
        @Volatile
        var status: String = "stopped"
        @Volatile var lastError: String? = null
        @Volatile var caps: List<String> = BASE_CAPS

        /** Effective caps: base + input_sink (a11y on) + screen_src (capture active). */
        fun computeCaps(ctx: Context): List<String> {
            val list = BASE_CAPS.toMutableList()
            if (ClipboardMonitor.isEnabled(ctx)) list.add("input_sink")
            if (ScreenSourceService.isActive) list.add("screen_src")
            return list
        }

        /**
         * Recompute caps and, when they CHANGED, reconnect so the next hello
         * carries them (the hub only accepts hello before registration, so a
         * live session cannot be updated in place).
         */
        fun refreshCaps(ctx: Context) {
            val next = computeCaps(ctx)
            if (next == caps) return
            caps = next
            instance?.requestReconnect()
        }

        // v1.1 preset commands (pushed by the hub after hello) + the latest
        // cmd_up result. v1.3 (Task 2.0a): the catalog carries a `destructive`
        // flag — destructive presets get a PIN prompt before the cmd_up.
        @Volatile var presets: List<PresetInfo> = emptyList()
        // v1.7: full action catalog (shell + phone) pushed right after presets.
        @Volatile var actions: List<ActionInfo> = emptyList()
        @Volatile var lastUpResult: String? = null
        // v1.9 (Task 3.2): result of the most recent input_ack relayed to us.
        @Volatile var lastInputAck: JSONObject? = null
        // v0.17.0 (Task 3.4): result of the most recent media_ack relayed to us.
        @Volatile var lastMediaAck: JSONObject? = null
        // v1.10 (Task 3.3): the newest screen_frame for the device we are
        // watching (null until the first frame arrives). `seq` bumps on every
        // frame so the viewer can skip frames it already decoded.
        @Volatile var lastScreenFrame: ScreenFrame? = null
        @Volatile var screenFrameSeq: Long = 0
        @Volatile var instance: MastermindService? = null

        // v1.2 global clipboard: latest fleet clip (fan-out or catch-up) and
        // the id of OUR last push, so the echo of our own clip (reconnect
        // catch-up replays it) doesn't toast as if it came from someone else.
        @Volatile var latestClip: FleetClip? = null
        @Volatile var ownLastClipId: String? = null

        // Task 3.1 (v1.8): notifications mirrored by OTHER devices, newest
        // first — the HOME bell sheet merges these with GET /notifications.
        @Volatile var recentNotifications: List<FleetNotif> = emptyList()

        // Task 3.8: pending AI-agent approval prompts, oldest first — the
        // PANEL overlay shows the first; multiple requests queue.
        @Volatile var pendingApprovals: List<ApprovalReq> = emptyList()

        // Task 2.2 (v1.5 echo-loop guard): sha-256 16-hex prefixes of the last
        // clip RECEIVED/APPLIED from the fleet and the last clip PUSHED by us.
        // A device only auto-pushes when hash(local) differs from BOTH, so
        // phone-push → rig-apply → rig stays silent, and desktop-copy →
        // phone-apply → the phone's monitor stays silent. The catch-up clip on
        // reconnect rides the same inbound handler, so a reconnecting phone
        // never re-pushes what it just caught up. The ClipboardMonitor
        // accessibility service reads these.
        @Volatile var lastClipHash: String? = null
        @Volatile var lastSentHash: String? = null

        // sha-256, hex, first 16 chars — must stay IDENTICAL to the Rust
        // clip::clip_hash (both compare full 16-char prefixes).
        fun clipHash(text: String): String {
            val d = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return d.take(8).joinToString("") { "%02x".format(it) }
        }
    }

    // Immutable snapshot of the most recent fleet clipboard entry.
    // v0.17.0 (Task 3.4): image clips carry imageMime + imageB64; `text` is
    // empty for a pure image clip (or the caption when both were pushed).
    data class FleetClip(
        val id: String,
        val from: String,
        val text: String,
        val imageMime: String? = null,
        val imageB64: String? = null,
    )

    // v1.10 (Task 3.3): one captured screen frame as relayed by the hub.
    data class ScreenFrame(
        val from: String, val jpeg: String, val w: Int, val h: Int, val ts: Long, val seq: Long
    )

    private lateinit var cache: CacheDb
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ackScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var http: OkHttpClient
    private var certMode = false // Task 1.7: cert bundle present → mTLS identity
    private var loopStarted = false
    private var updateLoopStarted = false
    @Volatile private var activeWs: WebSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        cache = CacheDb(this)
        http = CertAuth.build(this)?.also { certMode = true }
            // No cert bundle (or broken one) → legacy build: identity via header.
            ?: OkHttpClient.Builder()
                // Transport-level keepalive (WS pings handled by the hub's ws lib);
                // protocol heartbeats stay JSON frames per PROTOCOL.md.
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startUpdateLoop()
        startAsForeground("starting…")
        if (!loopStarted) {
            loopStarted = true
            val cfg = ConfigStore.load(this)
            sessionScope.launch { connectLoop(cfg) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        activeWs = null
        loopStarted = false
        status = "stopped"
        sessionScope.cancel()
        ackScope.cancel()
        cache.close()
        super.onDestroy()
    }

    // --- reconnect loop: exponential backoff 1s → 60s, reset after a real session
    private suspend fun connectLoop(cfg: ClientConfig) {
        var backoff = BACKOFF_MIN
        while (sessionScope.isActive) {
            status = "connecting…"
            updateNotification(status)
            val lived = runSession(cfg) // true = hello_ok landed (session was real)
            if (lived) backoff = BACKOFF_MIN
            if (!sessionScope.isActive) break
            status = "reconnecting in ${backoff}s" + (lastError?.let { " — $it" } ?: "")
            updateNotification(status)
            delay(backoff * 1000)
            backoff = (backoff * 2).coerceAtMost(BACKOFF_MAX)
        }
    }

    // Returns true only if the handshake completed (hello_ok received) — the
    // caller uses that to decide whether to reset the backoff.
    private suspend fun runSession(cfg: ClientConfig): Boolean {
        val inbound = Channel<String>(capacity = Channel.BUFFERED)
        var hbJob: Job? = null
        // Cert bundle present → the cert IS the identity (no header). Legacy
        // builds keep x-client-cn (transition mode until the hub cutover).
        val rb = Request.Builder().url(cfg.wsUrl())
        if (!certMode) rb.header("x-client-cn", cfg.deviceId)
        val ws = http.newWebSocket(
            rb.build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    // Handshake: hello within 5s of connect (hub closes 4401 otherwise).
                    webSocket.send(helloFrame(cfg.deviceId))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    inbound.trySend(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    inbound.trySend(CLOSED)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    lastError = t.message ?: ("http " + (response?.code ?: 0))
                    inbound.trySend(CLOSED)
                }
            }
        )
        try {
            val first = withTimeoutOrNull(HELLO_TIMEOUT_MS) {
                inbound.receive()
            } ?: run { lastError = "no handshake within ${HELLO_TIMEOUT_MS / 1000}s"; return false }
            if (first == CLOSED) return false
            val hello = parseFrame(first) ?: return false
            if (hello.optString("type") != "hello_ok") return false
            val hbSecs = hello.optLong("heartbeat_interval", 30).coerceAtLeast(1)

            status = "online as ${cfg.deviceId}"
            activeWs = ws
            updateNotification(status)

            // Offline cache: snapshot the hub device list once per connection.
            ackScope.launch { refreshDevices(cfg) }

            // First hb right away, then every advertised interval (like the Rust client).
            hbJob = ackScope.launch {
                sendHb(ws)
                while (isActive) {
                    delay(hbSecs * 1000)
                    sendHb(ws)
                }
            }

            while (true) {
                val text = inbound.receive()
                if (text == CLOSED) break
                val frame = parseFrame(text) ?: continue
                when (frame.optString("type")) {
                    "cmd" -> {
                        val id = frame.optString("id")
                        if (id.isNotEmpty()) {
                            val action = frame.optString("action")
                            val payload = frame.optJSONObject("payload") ?: JSONObject()
                            ackScope.launch { handleCmd(ws, id, action, payload) }
                        }
                    }
                    "presets" -> {
                        // v1.1: catalog push after hello; v1.3 adds `destructive`.
                        val arr = frame.optJSONArray("presets") ?: JSONArray()
                        val list = ArrayList<PresetInfo>(arr.length())
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val n = o.optString("name")
                            if (n.isNotEmpty()) {
                                list.add(PresetInfo(n, o.optString("label"), o.optBoolean("destructive")))
                            }
                        }
                        presets = list
                    }
                    "actions" -> {
                        // v1.7: full action catalog (shell + phone), AFTER
                        // presets. Old clients never see this branch.
                        val arr = frame.optJSONArray("actions") ?: JSONArray()
                        val list = ArrayList<ActionInfo>(arr.length())
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val id = o.optString("id")
                            if (id.isNotEmpty()) {
                                list.add(
                                    ActionInfo(
                                        id = id,
                                        label = o.optString("label"),
                                        kind = o.optString("kind"),
                                        target = o.optString("target"),
                                        spec = o.optJSONObject("spec") ?: JSONObject(),
                                        destructive = o.optBoolean("destructive"),
                                    )
                                )
                            }
                        }
                        actions = list
                    }
                    "ack_up" -> {
                        // v1.1: terminal result of a preset command we asked for.
                        val res = frame.optJSONObject("result")?.toString() ?: "no result"
                        val ok = frame.optBoolean("ok", false)
                        val text = (if (ok) "✅ " else "⚠️ ") + res.take(1500)
                        lastUpResult = text
                        toast(text)
                    }
                    "clip" -> {
                        // v1.2: a fleet device pushed its clipboard (fan-out) or
                        // this is the reconnect catch-up of the latest clip.
                        // Task 2.2 (v1.5 echo-loop guard + auto-apply):
                        //  - the hash of EVERY inbound clip (catch-up included)
                        //    is recorded as lastClipHash, so a reconnecting
                        //    phone never re-pushes what it just caught up, and
                        //  - the text is ALWAYS written to the system clipboard
                        //    (setPrimaryClip), so the desktop content is
                        //    natively available in Android apps. Toast stays.
                        //    Android 10+ may silently drop a write from a
                        //    background service without input focus — the
                        //    in-app Copy button remains the reliable path.
                        val id = frame.optString("id")
                        val from = frame.optString("from")
                        val text = frame.optString("text")
                        val imageMime = frame.optString("image_mime").takeIf { it.isNotEmpty() }
                        val imageB64 = frame.optString("image_b64").takeIf { it.isNotEmpty() }
                        if (imageB64 != null && imageMime != null) {
                            // v0.17.0 (Task 3.4): an image clip. Record its
                            // hash (the b64 string, same convention as the
                            // ClipboardMonitor image read), keep it for the
                            // CLIPBOARD page preview, and write it to the
                            // system clipboard as a content URI.
                            latestClip = FleetClip(id, from, text, imageMime, imageB64)
                            lastClipHash = clipHash(imageB64)
                            writeSystemClipboardImage(imageB64, imageMime)
                            if (id.isNotEmpty() && id == ownLastClipId) {
                                ownLastClipId = null
                            } else {
                                toast("Image clipboard from $from")
                            }
                        } else if (text.isNotEmpty()) {
                            latestClip = FleetClip(id, from, text)
                            lastClipHash = clipHash(text)
                            writeSystemClipboard(text)
                            // Our own push coming back (catch-up) is not news.
                            if (id.isNotEmpty() && id == ownLastClipId) {
                                ownLastClipId = null
                            } else {
                                toast("Clipboard from $from")
                            }
                        }
                    }
                    "share_evt" -> {
                        // v1.4 (Task 2.0b): a fleet device uploaded/deleted a
                        // file in a shared folder — lightweight notification.
                        val share = frame.optString("share")
                        val from = frame.optString("from")
                        val path = frame.optString("path")
                        val op = frame.optString("op")
                        toast("${if (op == "put") "📄" else "🗑"} $share/$path — $from")
                    }
                    "input_ack" -> {
                        // v1.9 (Task 3.2): the target desktop applied (or
                        // rejected) one of our input frames.
                        lastInputAck = frame
                    }
                    "input_evt" -> {
                        // v0.18.0 (Task 3.5): another device wants to control
                        // THIS phone. Apply via the accessibility service and
                        // ack the hub (which routes it back to the sender).
                        val id = frame.optString("id")
                        if (id.isNotEmpty()) {
                            ackScope.launch { handleInputEvt(id, frame) }
                        }
                    }
                    "screen_watch" -> {
                        // v0.18.0 (Task 3.5): hub tells the screen SOURCE to
                        // start/stop capturing. Only meaningful while
                        // ScreenSourceService is active; otherwise ignored (the
                        // hub only sends it to targets advertising screen_src).
                        val on = frame.optBoolean("on", false)
                        ScreenSourceService.setWatch(on)
                    }
                    "media_cmd_evt" -> {
                        // v0.17.0 (Task 3.4): another device asked us to
                        // control the phone's current media player. Fire the
                        // stored notification PendingIntent and ack the hub.
                        val id = frame.optString("id")
                        val action = frame.optString("action")
                        if (id.isNotEmpty()) {
                            ackScope.launch {
                                val ok = NotifListener.fireMediaAction(action)
                                sendMediaAck(id, ok, if (ok) null else "no media action: $action")
                            }
                        }
                    }
                    "media_state" -> {
                        // v0.17.0: now-playing state of another device — the
                        // phone has no media card, ignore (desktop shows it).
                    }
                    "media_ack" -> {
                        // v0.17.0: result of a media_cmd this phone sent (the
                        // phone UI has no transport buttons yet — remember it
                        // like lastInputAck for debugging).
                        lastMediaAck = frame
                    }
                    "screen_frame" -> {
                        // v1.10 (Task 3.3): a JPEG frame from the device we are
                        // watching. Kept in memory only — the viewer decodes it
                        // on its own thread; never logged (it is a whole screen).
                        val jpeg = frame.optString("jpeg")
                        if (jpeg.isNotEmpty()) {
                            screenFrameSeq += 1
                            lastScreenFrame = ScreenFrame(
                                from = frame.optString("from"),
                                jpeg = jpeg,
                                w = frame.optInt("w"),
                                h = frame.optInt("h"),
                                ts = frame.optLong("ts"),
                                seq = screenFrameSeq,
                            )
                        }
                    }
                    // hello_ok (late duplicate), hb_ok (reserved), error → ignore
                    "notify_evt" -> {
                        // v1.8 (Task 3.1): another device mirrored one of its
                        // notifications. Show it through the existing notify
                        // mechanism (same channel/ids as the `notify` action)
                        // and remember it for the HOME bell sheet.
                        val from = frame.optString("from")
                        val app = frame.optString("app")
                        val title = frame.optString("title")
                        val text = frame.optString("text")
                        val ts = frame.optLong("ts", System.currentTimeMillis())
                        val nid = "$ts-$from-$app"
                        recentNotifications = (listOf(
                            FleetNotif(nid, from, app, title, text, ts)
                        ) + recentNotifications).take(50)
                        if (text.isNotEmpty() || title.isNotEmpty()) {
                            val payload = JSONObject()
                                .put("title", (if (title.isNotEmpty()) title else app).take(512))
                                .put("text", (if (text.isNotEmpty()) text else app).take(4096))
                            ackScope.launch { actionNotify(payload, nid) }
                        }
                    }
                    "approval_req" -> {
                        // v1.14 (Task 3.8): an AI agent asks for permission.
                        // Queue it (multiple requests wait their turn), show a
                        // system notification, and let the PANEL overlay answer.
                        val id = frame.optString("id")
                        if (id.isNotEmpty()) {
                            val req = ApprovalReq(
                                id = id,
                                source = frame.optString("source"),
                                project = frame.optString("project"),
                                tool = frame.optString("tool"),
                                detail = frame.optString("detail"),
                                risk = frame.optString("risk", "low"),
                                ts = frame.optLong("ts", System.currentTimeMillis()),
                            )
                            if (pendingApprovals.none { it.id == id }) {
                                pendingApprovals = pendingApprovals + req
                                notifyApproval(req)
                            }
                        }
                    }
                    "approval_done" -> {
                        // Another device (or the REST fallback) decided; drop
                        // it from the local queue and clear its notification.
                        val id = frame.optString("id")
                        if (id.isNotEmpty()) {
                            pendingApprovals = pendingApprovals.filterNot { it.id == id }
                            cancelApprovalNotif(id)
                        }
                    }
                }
            }
            return true
        } finally {
            hbJob?.cancel()
            if (activeWs === ws) activeWs = null
            try {
                ws.close(1000, "client reconnect")
            } catch (_: Exception) {
            }
            ws.cancel()
        }
    }

    // v1.1: fire a preset command at another device over the live socket.
    // v1.3 (Task 2.0a): `pin` rides inside the cmd_up payload for DESTRUCTIVE
    // presets — the hub verifies it against the TARGET device's stored hash
    // before dispatch; the target never sees the PIN, and it is never logged.
    // Returns false (no toast spam) when there is no session — the UI can
    // show the "not connected" state itself via status.
    fun sendCmdUp(target: String, preset: String, pin: String? = null): Boolean {
        val ws = activeWs ?: return false
        return try {
            val frame = JSONObject()
                .put("type", "cmd_up")
                .put("id", randomId())
                .put("target", target)
                .put("preset", preset)
            if (!pin.isNullOrBlank()) frame.put("pin", pin)
            ws.send(frame.toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    // v1.7 (Task 3.0): run an ACTION from the catalog (shell or phone). The
    // hub resolves the slug, owns the target, checks cmd_acl and the
    // destructive PIN gate (same pin field as the legacy path).
    fun sendAction(actionId: String, pin: String? = null): Boolean {
        val ws = activeWs ?: return false
        return try {
            val frame = JSONObject()
                .put("type", "cmd_up")
                .put("id", randomId())
                .put("action", actionId)
            if (!pin.isNullOrBlank()) frame.put("pin", pin)
            ws.send(frame.toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    // Task 3.8 (v1.14): answer an AI-agent approval request over the live
    // socket. Drops it from the local queue optimistically so the overlay
    // advances at once; the hub's approval_done broadcast is idempotent.
    fun sendApprovalDecision(id: String, decision: String): Boolean {
        val ws = activeWs ?: return false
        return try {
            ws.send(JSONObject()
                .put("type", "approval_resp")
                .put("id", id)
                .put("decision", decision)
                .toString())
            pendingApprovals = pendingApprovals.filterNot { it.id == id }
            cancelApprovalNotif(id)
            true
        } catch (_: Exception) {
            false
        }
    }

    // v1.2: push THIS device's clipboard text to the fleet over the live
    // socket. Records the frame id so the reconnect catch-up echo of our own
    // clip can be recognized (and not toasted) by the inbound handler.
    // Task 2.2: also records the content hash (lastSentHash) so the
    // ClipboardMonitor poll doesn't re-push this exact content.
    fun sendClip(text: String): Boolean {
        if (text.isEmpty()) return false
        val ws = activeWs ?: return false
        val id = randomId()
        return try {
            ownLastClipId = id
            lastSentHash = clipHash(text)
            ws.send(
                JSONObject()
                    .put("type", "clip")
                    .put("id", id)
                    .put("text", text)
                    .toString()
            )
            true
        } catch (_: Exception) {
            ownLastClipId = null
            false
        }
    }

    // v0.17.0 (Task 3.4): push an IMAGE clipboard (base64 PNG/JPEG) to the
    // fleet. Same echo bookkeeping as sendClip; the hash is over the base64
    // string so the ClipboardMonitor's image read-back is recognized.
    fun sendClipImage(imageB64: String): Boolean {
        if (imageB64.isEmpty()) return false
        val ws = activeWs ?: return false
        val id = randomId()
        return try {
            ownLastClipId = id
            lastSentHash = clipHash(imageB64)
            ws.send(
                JSONObject()
                    .put("type", "clip")
                    .put("id", id)
                    .put("image_b64", imageB64)
                    .toString()
            )
            true
        } catch (_: Exception) {
            ownLastClipId = null
            false
        }
    }

    // v0.17.0 (Task 3.4): report this phone's now-playing state (parsed from a
    // MediaStyle notification by NotifListener) to the hub.
    fun sendMediaState(app: String, title: String, artist: String, playing: Boolean, ts: Long): Boolean {
        val ws = activeWs ?: return false
        return try {
            ws.send(
                JSONObject()
                    .put("type", "media_state")
                    .put("app", app)
                    .put("title", title)
                    .put("artist", artist)
                    .put("playing", playing)
                    .put("ts", ts)
                    .toString()
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    // v0.19.0 (Task 3.6): send a media_cmd transport request to a target
    // device (the PANEL media widget's ⏮ ⏸ ⏭). Same frame the desktop sends;
    // the hub checks cmd_acl and relays media_cmd_evt, the ack lands in
    // lastMediaAck. Returns false when there is no live session.
    fun sendMediaCmd(target: String, action: String): Boolean {
        val ws = activeWs ?: return false
        return try {
            ws.send(
                JSONObject()
                    .put("type", "media_cmd")
                    .put("id", randomId())
                    .put("target", target)
                    .put("action", action)
                    .toString()
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    // v0.17.0: ack a media_cmd_evt after firing (or failing to fire) the
    // stored transport PendingIntent.
    fun sendMediaAck(id: String, ok: Boolean, error: String? = null): Boolean {
        val ws = activeWs ?: return false
        return try {
            val frame = JSONObject().put("type", "media_ack").put("id", id).put("ok", ok)
            if (!ok && error != null) frame.put("error", error.take(200))
            ws.send(frame.toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    // v1.9 (Task 3.2): send ONE remote-input event to a target device over
    // the live socket. `fields` carries the kind + payload (dx/dy, button,
    // key/mods, text). The hub checks cmd_acl, relays as input_evt and routes
    // the target's input_ack back (see lastInputAck). Returns false when there
    // is no live session.
    fun sendInput(target: String, fields: JSONObject): Boolean {
        val ws = activeWs ?: return false
        return try {
            val frame = JSONObject()
                .put("type", "input")
                .put("id", randomId())
                .put("target", target)
            val it = fields.keys()
            while (it.hasNext()) {
                val k = it.next()
                frame.put(k, fields.get(k))
            }
            ws.send(frame.toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    // v0.18.0 (Task 3.5): ack an inbound input_evt after applying (or failing to
    // apply) the gesture. Routed by the hub back to the originating sender.
    fun sendInputAck(id: String, ok: Boolean, error: String? = null): Boolean {
        val ws = activeWs ?: return false
        return try {
            val frame = JSONObject().put("type", "input_ack").put("id", id).put("ok", ok)
            if (!ok && error != null) frame.put("error", error.take(200))
            ws.send(frame.toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    // v0.18.0 (Task 3.5): one captured screen frame (base64 JPEG + real w/h) to
    // the hub, which relays it to the current viewers with drop-oldest. Only
    // called by ScreenSourceService while a viewer is watching.
    fun sendScreenFrame(jpeg: String, w: Int, h: Int): Boolean {
        val ws = activeWs ?: return false
        return try {
            ws.send(
                JSONObject()
                    .put("type", "screen_frame")
                    .put("jpeg", jpeg)
                    .put("w", w)
                    .put("h", h)
                    .put("ts", System.currentTimeMillis())
                    .toString()
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    // v0.18.0 (Task 3.5): apply ONE inbound input_evt on this phone. Absolute
    // kinds (tap/longpress/swipe/global/text) go through the accessibility
    // service; the relative desktop kinds (move/click/scroll/key) are not
    // meaningful on a phone → ack ok:false. Always acks (within ~4 s).
    private suspend fun handleInputEvt(id: String, frame: JSONObject) {
        val kind = frame.optString("kind")
        val a11y = ClipboardMonitor.instance
        if (a11y == null) {
            sendInputAck(id, false, "accessibility service not enabled")
            return
        }
        if (kind !in setOf("tap", "longpress", "swipe", "global", "text")) {
            sendInputAck(id, false, "unsupported kind on phone: $kind")
            return
        }
        val res = withTimeoutOrNull(4_000) {
            suspendCancellableCoroutine<Pair<Boolean, String?>> { cont ->
                val done = { ok: Boolean, err: String? ->
                    if (cont.isActive) cont.resume(ok to err)
                }
                try {
                    when (kind) {
                        "tap" -> a11y.dispatchTap(frame.optInt("x"), frame.optInt("y"), 60L, done)
                        "longpress" -> a11y.dispatchTap(frame.optInt("x"), frame.optInt("y"), 700L, done)
                        "swipe" -> a11y.dispatchSwipe(
                            frame.optInt("x1"), frame.optInt("y1"),
                            frame.optInt("x2"), frame.optInt("y2"),
                            frame.optLong("ms", 300L), done
                        )
                        "global" -> a11y.performGlobal(frame.optString("action"), done)
                        "text" -> a11y.setText(frame.optString("text"), done)
                    }
                } catch (_: Exception) {
                    done(false, "input dispatch failed")
                }
            }
        }
        if (res == null) sendInputAck(id, false, "gesture timeout")
        else sendInputAck(id, res.first, res.second)
    }

    // v1.10 (Task 3.3): subscribe to / unsubscribe from a target device's
    // screen frames. The hub checks cmd_acl, adds this socket as a subscriber
    // and sends the target `screen_watch {on:true}`; the LAST subscriber
    // leaving (screen_unsub or socket close) turns the capture off. Frames
    // arrive as `screen_frame` (see lastScreenFrame) — they never touch the
    // actions/notify paths.
    fun sendScreenSub(target: String): Boolean {
        val ws = activeWs ?: return false
        return try {
            ws.send(JSONObject().put("type", "screen_sub").put("target", target).toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    fun sendScreenUnsub(target: String): Boolean {
        val ws = activeWs ?: return false
        return try {
            ws.send(JSONObject().put("type", "screen_unsub").put("target", target).toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    // Task 3.1 (v1.8): mirror ONE local notification to the fleet. Called by
    // NotifListener after its filters/dedupe/rate-limit. Returns false when
    // there is no live session (nothing is queued — notifications are
    // ephemeral). The hub stores it and fans it out to the other devices.
    fun sendNotifyEvt(id: String, app: String, title: String, text: String, ts: Long): Boolean {
        val ws = activeWs ?: return false
        return try {
            ws.send(
                JSONObject()
                    .put("type", "notify_evt")
                    .put("id", id)
                    .put("app", app)
                    .put("title", title)
                    .put("text", text)
                    .put("ts", ts)
                    .toString()
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    // Task 2.2 — write inbound fleet text to the system clipboard so Android
    // apps see it natively. Must run on the main thread (ClipboardManager).
    // Task 2.2 (v0.10.1): the service context is background-restricted on
    // Android 13+ — clipboard WRITES can be silently dropped. The
    // accessibility service (when the user enabled auto-sync) is exempt:
    // route the write through its context. Both paths are attempted; never
    // crash, the UI's Copy button stays the last-resort path.
    private fun writeSystemClipboard(text: String) {
        val write = { ctx: Context ->
            try {
                val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("mastermind", text))
                true
            } catch (_: Exception) {
                false
            }
        }
        mainHandler.post {
            val viaMonitor = ClipboardMonitor.instance?.let { write(it) } == true
            if (!viaMonitor) write(this)
        }
    }

    private fun randomId(): String =
        java.util.UUID.randomUUID().toString()

    // v0.17.0 (Task 3.4): write an inbound IMAGE clip to the system clipboard
    // as a content URI (FileProvider over cacheDir/clip-images). Same
    // background-write caveat as writeSystemClipboard — the accessibility
    // service context is preferred when it is connected.
    private fun writeSystemClipboardImage(imageB64: String, mime: String) {
        val write = { ctx: Context ->
            try {
                val bytes = android.util.Base64.decode(imageB64, android.util.Base64.DEFAULT)
                val ext = if (mime.contains("jpeg")) "jpg" else "png"
                val dir = java.io.File(ctx.cacheDir, "clip-images").apply { mkdirs() }
                val f = java.io.File(dir, "clip-${System.currentTimeMillis()}.$ext")
                f.writeBytes(bytes)
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    ctx, ctx.packageName + ".fileprovider", f
                )
                val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newUri(ctx.contentResolver, "mastermind", uri))
                true
            } catch (_: Exception) {
                false
            }
        }
        mainHandler.post {
            val viaMonitor = ClipboardMonitor.instance?.let { write(it) } == true
            if (!viaMonitor) write(this)
        }
    }

    // --- protocol frames -------------------------------------------------------

    // Task 2.3 (protocol v1.6, additive): hello carries `app_version` so the
    // hub's device row (and Fleet UI) shows who runs what — the outdated-old-
    // app-version class of confusion dies here.
    // v0.18.0 (Task 3.5): caps changed (accessibility toggled, capture session
    // started/stopped) — close the live socket so connectLoop reconnects and
    // the new hello advertises the current caps.
    fun requestReconnect() {
        try {
            activeWs?.close(1000, "caps changed")
        } catch (_: Exception) {
        }
    }

    private fun helloFrame(deviceId: String): String {
        caps = computeCaps(this)
        return JSONObject()
            .put("type", "hello")
            .put("v", 1)
            .put("device", deviceId)
            .put("app_version", UpdateChecker.installedVersion(this))
            .put("caps", JSONArray(caps))
            .toString()
    }

    private fun sendHb(ws: WebSocket) {
        val frame = JSONObject()
            .put("type", "hb")
            .put("battery", batteryLevel())
            .put("charging", isCharging())
            .put("screen", screenOn())
        try {
            ws.send(frame.toString())
        } catch (_: Exception) {
        }
    }

    private fun parseFrame(text: String): JSONObject? =
        try {
            JSONObject(text)
        } catch (_: Exception) {
            null // non-JSON frame, ignored
        }

    // --- command execution -----------------------------------------------------

    // Runs the action and always acks (ok:false with error on failure).
    private suspend fun handleCmd(ws: WebSocket, id: String, action: String, payload: JSONObject) {
        val (ok, result) = execute(action, payload, id)
        cache.storeCommand(action, ok, result.toString())
        val ack = JSONObject()
            .put("type", "ack")
            .put("id", id)
            .put("ok", ok)
            .put("result", result)
        try {
            ws.send(ack.toString())
        } catch (_: Exception) {
        }
        toast("mastermind: $action → ${if (ok) "ok" else "failed"}")
    }

    private fun execute(action: String, payload: JSONObject, cmdId: String): Pair<Boolean, JSONObject> {
        return when {
            action == "ping" -> true to JSONObject().put("pong", System.currentTimeMillis())

            // Tasker bridge: any action starting with "tasker." is dispatched as an
            // Android broadcast (Tasker "Intent Received" event can match it);
            // payload keys become typed extras, plus the whole payload as JSON.
            // UNTOUCHED in v0.2.0 — the native actions below complement it.
            action.startsWith("tasker.") -> {
                try {
                    val intent = Intent(action)
                    val keys = payload.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        when (val v = payload.get(key)) {
                            is Boolean -> intent.putExtra(key, v)
                            is Int -> intent.putExtra(key, v)
                            is Long -> intent.putExtra(key, v)
                            is Double -> intent.putExtra(key, v)
                            else -> intent.putExtra(key, v.toString())
                        }
                    }
                    intent.putExtra("payload", payload.toString())
                    applicationContext.sendBroadcast(intent)
                    true to JSONObject()
                        .put("sent", action)
                        .put("extras", payload.toString())
                } catch (e: Exception) {
                    false to JSONObject().put("error", "tasker dispatch failed: ${e.message}")
                }
            }

            action == "notify" -> actionNotify(payload, cmdId)
            action == "open_url" -> actionOpenUrl(payload)
            action == "flashlight" -> actionFlashlight(payload)
            action == "volume" -> actionVolume(payload)
            action == "dnd" -> actionDnd(payload)
            action == "clipboard_write" -> actionClipboard(payload)
            action == "shizuku" -> actionShizuku(payload) // EXPERIMENTAL

            else -> false to JSONObject().put("error", "unsupported action: $action")
        }
    }

    // --- native actions (v0.2.0) -------------------------------------------------

    // Task 3.8: system notification for a new approval request. A separate
    // HIGH-importance channel so it heads-up even while the service channel
    // is LOW; tapping opens the app (the PANEL overlay is the decision UI).
    private fun approvalNotifId(id: String): Int =
        NOTIFY_ID_BASE + (id.hashCode().let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) } % NOTIFY_ID_RANGE)

    private fun notifyApproval(req: ApprovalReq) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        APPROVAL_CHANNEL_ID,
                        "AI approvals",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val tap = PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val title = if (req.risk == "high") "⚠ High-risk approval: ${req.project}"
                else "Approval needed: ${req.project}"
            val text = listOf(req.tool, req.detail).filter { it.isNotBlank() }.joinToString(" — ").take(500)
            nm.notify(
                approvalNotifId(req.id),
                NotificationCompat.Builder(this, APPROVAL_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (_: Exception) {
        }
    }

    private fun cancelApprovalNotif(id: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(approvalNotifId(id))
        } catch (_: Exception) {
        }
    }

    // notify {title, text} → post on the app's existing channel; separate
    // notification id derived from the command id so commands don't overwrite
    // each other (nor the foreground-service notification, id 1).
    private fun actionNotify(payload: JSONObject, cmdId: String): Pair<Boolean, JSONObject> {
        val text = payload.optString("text")
        if (text.isEmpty()) {
            return false to JSONObject().put("error", "notify requires payload.text:string")
        }
        val title = payload.optString("title").ifEmpty { "Mastermind" }
        val notifId = NOTIFY_ID_BASE + (cmdId.hashCode().let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) } % NOTIFY_ID_RANGE)
        return try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                notifId,
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .build()
            )
            true to JSONObject().put("notification_id", notifId)
        } catch (e: SecurityException) {
            false to JSONObject().put("error", "notification permission denied: ${e.message}")
        } catch (e: Exception) {
            false to JSONObject().put("error", "notify failed: ${e.message}")
        }
    }

    // open_url {url} → ACTION_VIEW; handles https links AND app deep-links
    // (e.g. rustdesk://…). ActivityNotFound → ok:false, never crash.
    private fun actionOpenUrl(payload: JSONObject): Pair<Boolean, JSONObject> {
        val url = payload.optString("url")
        if (url.isEmpty()) {
            return false to JSONObject().put("error", "open_url requires payload.url:string")
        }
        return try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true to JSONObject().put("opened", url)
        } catch (e: ActivityNotFoundException) {
            false to JSONObject().put("error", "no activity handles: $url")
        } catch (e: Exception) {
            false to JSONObject().put("error", "open_url failed: ${e.message}")
        }
    }

    // flashlight {on} → torch mode on the first camera with a flash unit.
    // No flash unit (or camera busy) → ok:false, never crash.
    private fun actionFlashlight(payload: JSONObject): Pair<Boolean, JSONObject> {
        val on = payload.optBoolean("on", false)
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val torchId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false to JSONObject().put("error", "no flash unit on this device")
            cm.setTorchMode(torchId, on)
            true to JSONObject().put("torch", on)
        } catch (e: CameraAccessException) {
            false to JSONObject().put("error", "flashlight failed: ${e.message}")
        } catch (e: Exception) {
            false to JSONObject().put("error", "flashlight failed: ${e.message}")
        }
    }

    // volume {stream: media|ring, level: 0-100} → setStreamVolume; the ack
    // reports the APPLIED level (mapped into the stream's 0..max range).
    private fun actionVolume(payload: JSONObject): Pair<Boolean, JSONObject> {
        val which = payload.optString("stream", "media")
        val stream = when (which) {
            "media" -> AudioManager.STREAM_MUSIC
            "ring" -> AudioManager.STREAM_RING
            else -> return false to JSONObject().put("error", "volume requires stream: media|ring")
        }
        val level = payload.optInt("level", -1)
        if (level < 0 || level > 100) {
            return false to JSONObject().put("error", "volume requires level: 0-100")
        }
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(stream)
            val applied = kotlin.math.round(level / 100.0 * max).toInt().coerceIn(0, max)
            am.setStreamVolume(stream, applied, 0)
            true to JSONObject().put("stream", which).put("level", applied).put("max", max)
        } catch (e: SecurityException) {
            // e.g. ring volume changes are blocked while DND is active
            false to JSONObject().put("error", "volume change blocked: ${e.message}")
        } catch (e: Exception) {
            false to JSONObject().put("error", "volume failed: ${e.message}")
        }
    }

    // dnd {on} → setInterruptionFilter. Needs the user's explicit "Do Not
    // Disturb access" grant (Settings → Special app access); without it we
    // ack ok:false "dnd policy access required" instead of crashing.
    private fun actionDnd(payload: JSONObject): Pair<Boolean, JSONObject> {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            return false to JSONObject().put("error", "dnd policy access required")
        }
        val on = payload.optBoolean("on", false)
        return try {
            nm.setInterruptionFilter(
                if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            true to JSONObject().put("dnd", on)
        } catch (e: Exception) {
            false to JSONObject().put("error", "dnd failed: ${e.message}")
        }
    }

    // clipboard_write {text} → setPrimaryClip. Android 10+ silently ignores
    // clipboard writes from background apps, so the ack carries a result note.
    private fun actionClipboard(payload: JSONObject): Pair<Boolean, JSONObject> {
        val text = payload.optString("text")
        if (text.isEmpty()) {
            return false to JSONObject().put("error", "clipboard_write requires payload.text:string")
        }
        return try {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("mastermind", text))
            val res = JSONObject().put("written_chars", text.length)
            if (Build.VERSION.SDK_INT >= 29) {
                res.put("note", "requires-focused-window on Android 10+")
            }
            true to res
        } catch (e: Exception) {
            false to JSONObject().put("error", "clipboard_write failed: ${e.message}")
        }
    }

    // EXPERIMENTAL: shizuku {command} → run a shell command via the Shizuku
    // server (Shevery is a Shizuku fork speaking the same
    // moe.shizuku.privileged.api binder protocol). Absence of the server or
    // of the permission acks ok:false — this path NEVER crashes the service.
    // Shizuku#newProcess is deprecated upstream ( UserService is the long-term
    // path) and private in some API versions, so it is reached reflectively;
    // a missing method degrades to ok:false "shizuku not running".
    private fun actionShizuku(payload: JSONObject): Pair<Boolean, JSONObject> {
        val cmd = payload.optString("command")
        if (cmd.isEmpty()) {
            return false to JSONObject().put("error", "shizuku requires payload.command:string")
        }
        return try {
            if (!Shizuku.pingBinder()) {
                return false to JSONObject().put("error", "shizuku not running")
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                return false to JSONObject().put("error", "shizuku permission not granted")
            }
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                *arrayOf<Class<*>>(
                    Array<String>::class.java, Array<String>::class.java, String::class.java
                )
            )
            m.isAccessible = true
            val proc = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
            runShizukuProcess(cmd, proc)
        } catch (e: Throwable) {
            false to JSONObject().put("error", "shizuku not running: ${e.message}")
        }
    }

    // Read a Shizuku remote process' output with a hard deadline; every path
    // destroys the process so a hung command can't leak a binder connection.
    private fun runShizukuProcess(cmd: String, proc: Process): Pair<Boolean, JSONObject> {
        val out = StringBuilder()
        val err = StringBuilder()
        val tOut = Thread {
            runCatching {
                val buf = CharArray(2048)
                val r = proc.inputStream.reader()
                while (out.length < MAX_RESULT_BYTES) {
                    val n = r.read(buf)
                    if (n < 0) break
                    out.append(buf, 0, n)
                }
            }
        }
        val tErr = Thread {
            runCatching {
                val buf = CharArray(2048)
                val r = proc.errorStream.reader()
                while (err.length < MAX_RESULT_BYTES) {
                    val n = r.read(buf)
                    if (n < 0) break
                    err.append(buf, 0, n)
                }
            }
        }
        tOut.isDaemon = true
        tErr.isDaemon = true
        tOut.start()
        tErr.start()
        val done = try {
            proc.waitFor(15, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!done) {
            runCatching { proc.destroyForcibly() }
            return false to JSONObject().put("error", "shizuku command exceeded 15s: $cmd")
        }
        val res = JSONObject()
            .put("stdout", out.toString().trimEnd().take(MAX_RESULT_BYTES))
            .put("stderr", err.toString().trimEnd().take(MAX_RESULT_BYTES / 2))
            .put("exit", proc.exitValue())
        return (proc.exitValue() == 0) to res
    }

    // Task 1.4b3 — periodic self-update check (every 6h). A newer release on
    // GitHub → notification "tap to update", which starts the DownloadManager
    // through the UpdateChecker receiver. Checking NEVER disturbs the
    // control-plane loop: all failures are swallowed.
    private fun startUpdateLoop() {
        if (updateLoopStarted) return
        updateLoopStarted = true
        UpdateChecker.registerReceiver(this)
        sessionScope.launch {
            while (isActive) {
                checkForUpdate()
                delay(UPDATE_CHECK_INTERVAL_MS)
            }
        }
    }

    private fun checkForUpdate() {
        try {
            val info = UpdateChecker.checkLatest() ?: return
            if (UpdateChecker.isNewer(info.version, UpdateChecker.installedVersion(this))) {
                UpdateChecker.latest = info
                val tap = PendingIntent.getBroadcast(
                    this, 0,
                    Intent(UpdateChecker.ACTION_START_DOWNLOAD).setPackage(packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(
                    UpdateChecker.UPDATE_NOTIF_ID, // = 2, NOTIF_ID (foreground) is 1
                    NotificationCompat.Builder(this, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle("Update available: Mastermind v${info.version}")
                        .setContentText("Tap to download & install")
                        .setContentIntent(tap)
                        .setAutoCancel(true)
                        .build()
                )
            }
        } catch (e: Exception) {
            // Update checking is best-effort only.
        }
    }

    // Offline cache: GET /devices with the identity header, snapshot into SQLite.
    private suspend fun refreshDevices(cfg: ClientConfig) = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(cfg.httpBase() + "/devices")
                .apply { if (!certMode) header("x-client-cn", cfg.deviceId) }
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = resp.body?.string() ?: return@use
                val arr = JSONArray(body)
                val rows = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    if (row.optString("id").isNotEmpty()) rows.add(row)
                }
                cache.storeDevices(rows)
            }
        } catch (_: Exception) {
            // cache refresh is best-effort
        }
    }

    // --- device state (real Android battery APIs) -------------------------------

    private fun batteryLevel(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (cap == Int.MIN_VALUE || cap < 0) 0 else cap.coerceAtMost(100)
    }

    private fun isCharging(): Boolean {
        val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return false
        val st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return st == BatteryManager.BATTERY_STATUS_CHARGING ||
            st == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun screenOn(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    // --- notification + toast ---------------------------------------------------

    private fun startAsForeground(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Mastermind connection",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val notif = buildNotification(text)
        ServiceCompat.startForeground(
            this, NOTIF_ID, notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Mastermind")
            .setContentText(text)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun toast(msg: String) {
        mainHandler.post {
            try {
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun nowIso(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date())
}
