package me.kranium.mastermind

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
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

// Mastermind Android client (Task 1.4b) — foreground service speaking the
// Mastermind WS protocol v1 (docs/PROTOCOL.md), same cycle as the Rust
// reference client (client/src/main.rs):
//
//   connect → hello {v:1, device, caps} within 5s → hello_ok(heartbeat_interval)
//   hb {battery, charging, screen} every heartbeat_interval — REAL battery APIs
//   cmd → ack within 30s (ok:false + error for anything we cannot run)
//
// Actions: ping → {pong}; tasker.* → Android broadcast with payload extras
// (Tasker "Intent Received" bridge); unknown → ok:false. Toast on every ack.
// Reconnect with 1s → 60s exponential backoff, reset after a real session.
// Every command + a /devices snapshot land in the SQLite cache (CacheDb).
class MastermindService : Service() {

    companion object {
        const val CHANNEL_ID = "mastermind"
        const val NOTIF_ID = 1
        const val HELLO_TIMEOUT_MS = 5_000L
        const val BACKOFF_MIN = 1L
        const val BACKOFF_MAX = 60L
        const val MAX_RESULT_BYTES = 4 * 1024
        const val CLOSED = "\u0000__closed__"

        // Cheap status channel for the config screen (UI polls this).
        @Volatile
        var status: String = "stopped"
        @Volatile var lastError: String? = null
    }

    private lateinit var cache: CacheDb
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ackScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var http: OkHttpClient
    private var loopStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        cache = CacheDb(this)
        http = OkHttpClient.Builder()
            // Transport-level keepalive (WS pings handled by the hub's ws lib);
            // protocol heartbeats stay JSON frames per PROTOCOL.md.
            .pingInterval(20, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground("starting…")
        if (!loopStarted) {
            loopStarted = true
            val cfg = ConfigStore.load(this)
            sessionScope.launch { connectLoop(cfg) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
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
        val ws = http.newWebSocket(
            Request.Builder()
                .url(cfg.wsUrl())
                .header("x-client-cn", cfg.deviceId)
                .build(),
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
                    // hello_ok (late duplicate), hb_ok (reserved), error → ignore
                }
            }
            return true
        } finally {
            hbJob?.cancel()
            try {
                ws.close(1000, "client reconnect")
            } catch (_: Exception) {
            }
            ws.cancel()
        }
    }

    // --- protocol frames -------------------------------------------------------

    private fun helloFrame(deviceId: String): String = JSONObject()
        .put("type", "hello")
        .put("v", 1)
        .put("device", deviceId)
        .put("caps", JSONArray(listOf("ping", "tasker")))
        .toString()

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
        val (ok, result) = execute(action, payload)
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

    private fun execute(action: String, payload: JSONObject): Pair<Boolean, JSONObject> {
        return when {
            action == "ping" -> true to JSONObject().put("pong", System.currentTimeMillis())

            // Tasker bridge: any action starting with "tasker." is dispatched as an
            // Android broadcast (Tasker "Intent Received" event can match it);
            // payload keys become typed extras, plus the whole payload as JSON.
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

            else -> false to JSONObject().put("error", "unsupported action: $action")
        }
    }

    // Offline cache: GET /devices with the identity header, snapshot into SQLite.
    private suspend fun refreshDevices(cfg: ClientConfig) = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(cfg.httpBase() + "/devices")
                .header("x-client-cn", cfg.deviceId)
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
