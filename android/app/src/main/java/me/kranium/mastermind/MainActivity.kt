package me.kranium.mastermind

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File

// Task 2.0b helpers — humanized file size + share-relative path joins.
private fun humanSize(b: Long): String = when {
    b >= 1_000_000_000 -> "%.1f GB".format(b / 1.0e9)
    b >= 1_000_000 -> "%.1f MB".format(b / 1.0e6)
    b >= 1_000 -> "%.1f KB".format(b / 1.0e3)
    else -> "$b B"
}

private fun joinPath(base: String, name: String): String =
    if (base.isEmpty()) name else "$base/$name"

// --- Task 2.1 UI redesign ----------------------------------------------------
// Operate-mode redesign of the control console. LOGIC IS UNCHANGED: every state
// variable, worker thread, dialog and protocol call below is the v0.8.0 code
// path — only presentation was reorganized:
//   1. compact CONNECTION header (app name, live status chip, device id)
//   2. action zones as distinct cards: Fleet, Clipboard, Rig commands, Files
//   3. visually separated ADMIN zone (Trust + Enroll + Join + Connection setup)
// Material 3 colorScheme tokens throughout, dynamic color on API 31+,
// loading/empty/error states per async section, 48dp touch targets, haptics on
// command fire + copy, danger-styled destructive actions, AnimatedVisibility.

private enum class ConnState { ONLINE, CONNECTING, RECONNECTING, STOPPED }

private fun connStateOf(status: String): ConnState = when {
    status.startsWith("online") -> ConnState.ONLINE
    status.startsWith("connecting") -> ConnState.CONNECTING
    status.startsWith("reconnecting") -> ConnState.RECONNECTING
    else -> ConnState.STOPPED
}

// State colors: restrained, readable on both light and dark fallback schemes.
private val StateOnline = Color(0xFF43A047)
private val StateReconnecting = Color(0xFFFB8C00)
private val StateStopped = Color(0xFF9E9E9E)

private val MastermindDark = darkColorScheme(
    primary = Color(0xFFB0C4FF),
    onPrimary = Color(0xFF16264F),
    primaryContainer = Color(0xFF35477B),
    onPrimaryContainer = Color(0xFFDBE2FF),
    secondary = Color(0xFFBFC6DC),
    onSecondary = Color(0xFF293041),
    secondaryContainer = Color(0xFF3F4759),
    onSecondaryContainer = Color(0xFFDBE2F9),
    tertiary = Color(0xFFE0BBDD),
    onTertiary = Color(0xFF422748),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF10131A),
    onBackground = Color(0xFFE1E2E8),
    surface = Color(0xFF10131A),
    onSurface = Color(0xFFE1E2E8),
    surfaceVariant = Color(0xFF42474E),
    onSurfaceVariant = Color(0xFFC3C6CF),
    outline = Color(0xFF8D9199),
    outlineVariant = Color(0xFF42474E)
)

private val MastermindLight = lightColorScheme(
    primary = Color(0xFF41599B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDBE2FF),
    onPrimaryContainer = Color(0xFF001945),
    secondary = Color(0xFF575E71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDBE2F9),
    onSecondaryContainer = Color(0xFF141B2C),
    tertiary = Color(0xFF715573),
    onTertiary = Color(0xFFFFFFFF),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFDFBFF),
    onBackground = Color(0xFF1A1B20),
    surface = Color(0xFFFDFBFF),
    onSurface = Color(0xFF1A1B20),
    surfaceVariant = Color(0xFFE1E2EC),
    onSurfaceVariant = Color(0xFF44464F),
    outline = Color(0xFF75777F),
    outlineVariant = Color(0xFFC5C6D0)
)

@Composable
fun MastermindTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(LocalContext.current)
            else dynamicLightColorScheme(LocalContext.current)
        dark -> MastermindDark
        else -> MastermindLight
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

// Pulsing status dot — only the dot animates; pulse = "the hub connection is
// in flight" (connecting / reconnecting). Steady state never animates.
@Composable
private fun StatusDot(color: Color, pulsing: Boolean) {
    val alpha: Float
    if (pulsing) {
        val t = rememberInfiniteTransition(label = "statusDot")
        val a by t.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(700, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "statusDotAlpha"
        )
        alpha = a
    } else {
        alpha = 1f
    }
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha))
    )
}

// Section vocabulary: every action zone gets the same header (small caps label
// + hairline) and the same card shape. Admin adds a tinted container.
@Composable
private fun SectionHeader(title: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            letterSpacing = 1.5.sp
        )
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )
    }
}

@Composable
private fun SectionCard(
    admin: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (admin) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.surface,
            contentColor = if (admin) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (admin) 0.dp else 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

@Composable
private fun LoadingRow(label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun EmptyRow(label: String) {
    Text(
        label,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

// Mastermind Android client — config screen (Task 1.4b).
// Hub URL + device id, persisted via ConfigStore (SharedPreferences); the
// foreground WS service is started/stopped from here.
class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Task 2.0b share-sheet target: ACTION_SEND with EXTRA_STREAM (the
        // manifest advertises application/*) → hand the Uri to the Files card
        // dialog, which picks a destination share and uploads it.
        val incoming: Uri? = if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        } else null
        setContent {
            MastermindTheme {
                // Task 2.2 insets fix: safeDrawing padding at the root so
                // content no longer draws under the status bar (the clipped
                // "Enrollment authority" header) or the gesture/nav bars.
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                ) {
                    ConfigScreen(incomingUri = incoming)
                }
            }
        }
    }
}

@Composable
fun ConfigScreen(incomingUri: Uri? = null) {
    val ctx = LocalContext.current
    var hubUrl by remember { mutableStateOf(ConfigStore.load(ctx).hubUrl) }
    var deviceId by remember { mutableStateOf(ConfigStore.load(ctx).deviceId) }
    var status by remember { mutableStateOf(MastermindService.status) }
    var caps by remember { mutableStateOf(MastermindService.caps) }
    var update by remember { mutableStateOf<UpdateChecker.UpdateInfo?>(null) }
    var presets by remember { mutableStateOf(MastermindService.presets) }
    var upResult by remember { mutableStateOf(MastermindService.lastUpResult) }
    var fleetClip by remember { mutableStateOf(MastermindService.latestClip) }

    // Task 2.2 — Clipboard auto-sync: the toggle lives in ConfigStore; the
    // accessibility-service enable state is polled live alongside status.
    var autoSync by remember { mutableStateOf(ConfigStore.clipboardAutoSync(ctx)) }
    var a11yOn by remember { mutableStateOf(ClipboardMonitor.isEnabled(ctx)) }

    // Task 1.5 — QR onboarding state. Enroll (this device authorizes a NEW
    // device and shows the QR); Join (this device is NEW and pastes the
    // bundle). Both network/mTLS calls run on worker threads — results land
    // in Compose state, which is safe to write from any thread.
    var showEnroll by remember { mutableStateOf(false) }
    var enrollId by remember { mutableStateOf("") }
    var enrollQr by remember { mutableStateOf<String?>(null) }
    var enrollMsg by remember { mutableStateOf<String?>(null) }
    var enrollBusy by remember { mutableStateOf(false) }
    var showJoin by remember { mutableStateOf(false) }
    var joinText by remember { mutableStateOf("") }
    var joinMsg by remember { mutableStateOf<String?>(null) }
    var joinBusy by remember { mutableStateOf(false) }

    // Task 2.0a — device trust tiers. canEnroll: null = unknown (fetch in
    // flight), false = GET /trust said 403 (no enrollment authority — the
    // Trust section and the Enroll button hide), true = full Trust UI.
    var canEnroll by remember { mutableStateOf<Boolean?>(null) }
    var trust by remember { mutableStateOf<Trust.State?>(null) }
    var trustMsg by remember { mutableStateOf<String?>(null) }
    var hasLocalPin by remember { mutableStateOf(ConfigStore.hasLocalPin(ctx)) }
    // Destructive-preset PIN prompt (Rig commands section).
    var pinFor by remember { mutableStateOf<PresetInfo?>(null) }
    var pinEntry by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    // Local PIN set/clear dialog (Trust section).
    var showPinSet by remember { mutableStateOf(false) }
    var pinSetEntry by remember { mutableStateOf("") }
    // Task 1.4c-preview — Fleet card: the shared /devices snapshot (live
    // online flag + heartbeat battery/charging + wg_reachable) rendered on
    // THIS interface; desktop/other UIs render the same endpoint.
    var fleet by remember { mutableStateOf<List<JSONObject>>(emptyList()) }

    // Task 2.0b — Files card state: shares list (null = loading), open share
    // + cwd + entries, busy/message lines. Share-sheet incoming Uri (if any)
    // seeds the destination-share dialog on first open.
    var shares by remember { mutableStateOf<List<Shares.ShareInfo>?>(null) }
    var filesShare by remember { mutableStateOf<Shares.ShareInfo?>(null) }
    var filesPath by remember { mutableStateOf("") }
    var filesList by remember { mutableStateOf<List<Shares.Entry>?>(null) }
    var filesBusy by remember { mutableStateOf<String?>(null) }
    var filesMsg by remember { mutableStateOf<String?>(null) }
    var pendingUpload by remember { mutableStateOf(incomingUri) }
    fun refreshShares() {
        Thread {
            shares = try { Shares.list(ctx) } catch (e: Exception) { emptyList() }
        }.start()
    }

    fun loadFiles() {
        val s = filesShare ?: return
        filesList = null
        Thread {
            try {
                filesList = Shares.listFiles(ctx, s.name, filesPath)
            } catch (e: Exception) {
                filesMsg = e.message
                filesList = emptyList()
            }
        }.start()
    }

    fun openShare(s: Shares.ShareInfo) {
        filesShare = s
        filesPath = ""
        filesMsg = null
        loadFiles()
    }

    fun downloadFile(e: Shares.Entry) {
        val s = filesShare ?: return
        filesBusy = "downloading ${e.name}…"
        Thread {
            try {
                val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
                val out = File(File(dir, s.name).apply { mkdirs() }, e.name)
                Shares.download(ctx, s.name, joinPath(filesPath, e.name), out)
                filesMsg = "saved ${out.absolutePath}"
            } catch (err: Exception) {
                filesMsg = err.message
            }
            filesBusy = null
        }.start()
    }

    fun deleteFile(e: Shares.Entry) {
        val s = filesShare ?: return
        filesBusy = "deleting ${e.name}…"
        Thread {
            try {
                Shares.deleteFile(ctx, s.name, joinPath(filesPath, e.name))
                filesMsg = "deleted ${e.name}"
            } catch (err: Exception) {
                filesMsg = err.message
            }
            filesBusy = null
            loadFiles()
        }.start()
    }

    // ACTION_OPEN_DOCUMENT picker result → stream the Uri into the open share.
    fun uploadPicked(uri: Uri, share: String, base: String) {
        filesBusy = "uploading…"
        Thread {
            try {
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "upload.bin"
                val tmp = Shares.copyStreamToCache(ctx, uri, "upload.bin")
                    ?: throw Exception("cannot read the picked file")
                try { Shares.upload(ctx, share, joinPath(base, name), tmp) } finally { tmp.delete() }
                filesMsg = "uploaded $name"
            } catch (err: Exception) {
                filesMsg = err.message
            }
            filesBusy = null
            filesShare?.let { if (it.name == share) loadFiles() }
        }.start()
    }

    val pickUpload = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null && filesShare != null) uploadPicked(uri, filesShare!!.name, filesPath) }

    fun refreshFleet() {
        Thread {
            val arr = Trust.devices(ctx) ?: return@Thread
            val rows = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { if (it.optString("id").isNotEmpty()) rows.add(it) }
            }
            fleet = rows
        }.start()
    }

    fun refreshTrust() {
        Thread {
            try {
                val s = Trust.get(ctx)
                canEnroll = s != null
                trust = s
            } catch (e: Exception) {
                trustMsg = "trust fetch failed: ${e.message}"
            }
        }.start()
    }

    // Fetch the trust state once on open: a 403 (this device is not an
    // enroller) is itself the signal that hides the Trust section + Enroll.
    LaunchedEffect(Unit) { refreshTrust(); refreshShares() }

    // Follow the service status + live caps while the screen is open; every
    // ~15s also refresh the Fleet card's /devices snapshot (cheap: one REST
    // GET, no new protocol frames).
    LaunchedEffect(Unit) {
        var tick = 0
        while (true) {
            status = MastermindService.status
            caps = MastermindService.caps
            presets = MastermindService.presets
            upResult = MastermindService.lastUpResult
            fleetClip = MastermindService.latestClip
            a11yOn = ClipboardMonitor.isEnabled(ctx)
            if (tick % 15 == 0) refreshFleet()
            tick++
            delay(1000)
        }
    }

    // Task 1.4b3 — release check on open; also registers the receiver that
    // turns "download finished" into the system install prompt.
    LaunchedEffect(Unit) {
        UpdateChecker.registerReceiver(ctx)
        val info = UpdateChecker.checkLatest()
        if (info != null && UpdateChecker.isNewer(info.version, UpdateChecker.installedVersion(ctx))) {
            update = info
        }
    }

    val ready = hubUrl.isNotBlank() && deviceId.isNotBlank()
    val connected = status.startsWith("online")
    val conn = connStateOf(status)
    val haptics = LocalHapticFeedback.current
    val buzz = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }

    // Presentation-only UI state (expand/collapse).
    var setupOpen by remember { mutableStateOf(hubUrl.isBlank() || deviceId.isBlank()) }
    var trustOpen by remember { mutableStateOf(true) }
    var matrixOpen by remember { mutableStateOf(true) }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // --- (1) CONNECTION header: always-visible context ----------------
            item(key = "connection") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            "Mastermind",
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.weight(1f)
                        )
                        // Live status chip: colored dot + humanized state label.
                        Card(
                            shape = RoundedCornerShape(999.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                StatusDot(
                                    color = when (conn) {
                                        ConnState.ONLINE -> StateOnline
                                        ConnState.CONNECTING -> MaterialTheme.colorScheme.primary
                                        ConnState.RECONNECTING -> StateReconnecting
                                        ConnState.STOPPED -> StateStopped
                                    },
                                    pulsing = conn == ConnState.CONNECTING || conn == ConnState.RECONNECTING
                                )
                                Text(
                                    when (conn) {
                                        ConnState.ONLINE -> "online"
                                        ConnState.CONNECTING -> "connecting"
                                        ConnState.RECONNECTING -> "reconnecting"
                                        ConnState.STOPPED -> "stopped"
                                    },
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                    Text(
                        "device: ${deviceId.ifBlank { "not set" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // Raw service status (carries the error detail while
                    // reconnecting) — the humanized chip shows the state,
                    // this line keeps the exact service message.
                    Text(
                        status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Update banner — actionable, sits directly under the header.
            update?.let { info ->
                item(key = "update") {
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "Update available: v${info.version}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    "installed: v${UpdateChecker.installedVersion(ctx)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            FilledTonalButton(onClick = {
                                UpdateChecker.latest = info
                                UpdateChecker.startDownload(ctx, info.apkUrl)
                                Toast.makeText(ctx, "downloading update…", Toast.LENGTH_SHORT).show()
                            }) { Text("Install") }
                        }
                    }
                }
            }

            // --- (2a) FLEET --------------------------------------------------
            item(key = "fleet") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader("Fleet")
                    SectionCard {
                        if (fleet.isEmpty()) {
                            EmptyRow(
                                if (connected) "No devices seen yet — the fleet refreshes every ~15s."
                                else "No fleet yet — connect to the hub to see devices."
                            )
                        }
                        for (d in fleet) {
                            val online = d.optInt("online") == 1
                            val batt = d.optInt("battery", -1)
                            val charging = d.optBoolean("charging", false)
                            val wg = if (d.has("wg_reachable") && !d.isNull("wg_reachable"))
                                d.optInt("wg_reachable") else null
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                StatusDot(
                                    color = if (online) StateOnline else StateStopped,
                                    pulsing = false
                                )
                                Text(
                                    d.optString("id"),
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (wg != null) {
                                    Text(
                                        if (wg == 1) "wg ✓" else "wg ✕",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (wg == 1) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.error
                                    )
                                }
                                // "online · 87% · charging" — one readable line.
                                val line = buildString {
                                    append(if (online) "online" else "offline")
                                    if (batt in 0..100) {
                                        append(" · ").append(batt).append('%')
                                        if (charging) append(" · charging")
                                    }
                                }
                                Text(
                                    line,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // --- (2b) CLIPBOARD ----------------------------------------------
            item(key = "clipboard") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader("Clipboard")
                    SectionCard {
                        val clip = fleetClip
                        if (clip != null) {
                            Text(
                                "from ${clip.from}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                clip.text.take(500),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                            )
                            FilledTonalButton(onClick = {
                                buzz()
                                val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cb.setPrimaryClip(ClipData.newPlainText("mastermind", clip.text))
                                Toast.makeText(ctx, "copied ${clip.text.length} chars", Toast.LENGTH_SHORT).show()
                            }) { Text("Copy") }
                        } else {
                            EmptyRow("No fleet clipboard yet — push one from any device.")
                        }
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Button(
                            enabled = connected,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val text = cb.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                                if (text.isEmpty()) {
                                    Toast.makeText(ctx, "my clipboard is empty", Toast.LENGTH_SHORT).show()
                                } else if (MastermindService.instance?.sendClip(text) == true) {
                                    buzz()
                                    Toast.makeText(ctx, "pushed ${text.length} chars to the fleet", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                                }
                            }
                        ) {
                            Text("Push clipboard")
                        }
                        // Task 2.2 — Clipboard auto-sync: opt-in toggle driving
                        // the ClipboardMonitor accessibility service (2 s poll
                        // → push only while the WS is online). The manual Push
                        // button above stays unconditional.
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Clipboard auto-sync",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    if (a11yOn) "accessibility service: enabled"
                                    else "accessibility service: not enabled",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = autoSync,
                                onCheckedChange = { on ->
                                    ConfigStore.setClipboardAutoSync(ctx, on)
                                    autoSync = on
                                    if (on && !ClipboardMonitor.isEnabled(ctx)) {
                                        Toast.makeText(
                                            ctx,
                                            "Enable Mastermind in Accessibility",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            )
                        }
                        if (autoSync && !a11yOn) {
                            Text(
                                "Background clipboard reading needs the accessibility service — enable Mastermind in Settings → Accessibility.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                onClick = {
                                    try {
                                        ctx.startActivity(
                                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    } catch (_: Exception) {
                                        Toast.makeText(ctx, "no accessibility settings screen", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            ) { Text("Open accessibility settings") }
                        }
                    }
                }
            }

            // --- (2c) RIG COMMANDS -------------------------------------------
            item(key = "rig") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader("Rig commands")
                    SectionCard {
                        if (presets.isEmpty()) {
                            EmptyRow("No commands yet — the hub pushes the catalog after connect.")
                        }
                        // Task 2.1 — preset shell commands on other devices (hub
                        // pushes the catalog after hello; tapping sends cmd_up,
                        // result arrives as ack_up). v1.3 (Task 2.0a):
                        // DESTRUCTIVE presets (⚠) ask for the local PIN first —
                        // the typed PIN is checked against the locally stored
                        // hash and then rides inside the cmd_up payload for the
                        // hub's target-side check.
                        for (p in presets) {
                            OutlinedButton(
                                onClick = {
                                    if (p.destructive && ConfigStore.hasLocalPin(ctx)) {
                                        pinFor = p; pinEntry = ""; pinError = null
                                    } else if (MastermindService.instance?.sendCmdUp("rig", p.name) != true) {
                                        Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                                    } else {
                                        buzz()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                colors = if (p.destructive) ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ) else ButtonDefaults.outlinedButtonColors()
                            ) {
                                Text(if (p.destructive) "⚠ ${p.label}" else p.label)
                            }
                        }
                        upResult?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }

            // --- (2d) FILES ---------------------------------------------------
            item(key = "files") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader("Files")
                    SectionCard {
                        // Task 2.0b — hub-hosted folders drive. Rows are ≥48dp
                        // touch targets; file rows show name + humanized size.
                        val sh = shares
                        when {
                            sh == null -> LoadingRow("loading shares…")
                            filesShare == null && sh.isEmpty() -> EmptyRow(
                                "No shares yet — an enroller device can create one (POST /shares) and grant you access."
                            )
                            else -> {
                                filesBusy?.let { LoadingRow(it) }
                                filesMsg?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                // Share list (collapses when a share is opened).
                                AnimatedVisibility(
                                    visible = filesShare == null,
                                    enter = fadeIn(),
                                    exit = fadeOut()
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        for (share in sh) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 48.dp)
                                                    .clickable(enabled = share.rw != null) { openShare(share) },
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    "▸",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                Text(
                                                    share.name,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    modifier = Modifier.weight(1f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    share.rw ?: "no access",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                                // Folder navigation (expands when a share is opened).
                                val s = filesShare
                                AnimatedVisibility(
                                    visible = s != null,
                                    enter = expandVertically() + fadeIn(),
                                    exit = shrinkVertically() + fadeOut()
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        val share = s ?: return@Column
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            OutlinedButton(
                                                modifier = Modifier.heightIn(min = 48.dp),
                                                onClick = { filesShare = null; filesMsg = null }
                                            ) { Text("Back") }
                                            Text(
                                                "${share.name}/${filesPath}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            OutlinedButton(
                                                modifier = Modifier.heightIn(min = 48.dp),
                                                onClick = { filesMsg = null; loadFiles() }
                                            ) { Text("Refresh") }
                                            if (share.rw == "rw") {
                                                OutlinedButton(
                                                    modifier = Modifier.heightIn(min = 48.dp),
                                                    onClick = { pickUpload.launch(arrayOf("*/*")) }
                                                ) { Text("Upload") }
                                            }
                                        }
                                        val fl = filesList
                                        when {
                                            fl == null -> LoadingRow(
                                                "listing ${if (filesPath.isEmpty()) "/" else filesPath}…"
                                            )
                                            fl.isEmpty() -> EmptyRow("Empty folder.")
                                            else -> {
                                                if (filesPath.isNotEmpty()) {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                                            .clickable {
                                                                filesPath = filesPath.substringBeforeLast('/')
                                                                loadFiles()
                                                            },
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Text(
                                                            "◂",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.primary
                                                        )
                                                        Text("..", modifier = Modifier.weight(1f))
                                                    }
                                                }
                                                for (e in fl) {
                                                    if (e.isDir) {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                                                .clickable {
                                                                    filesPath = joinPath(filesPath, e.name)
                                                                    loadFiles()
                                                                },
                                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            Text(
                                                                "▸",
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = MaterialTheme.colorScheme.primary
                                                            )
                                                            Text(
                                                                e.name,
                                                                style = MaterialTheme.typography.bodyLarge,
                                                                modifier = Modifier.weight(1f),
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                            Text(
                                                                humanSize(e.size),
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                        }
                                                    } else {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            Text(
                                                                "•",
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                            Column(
                                                                Modifier.weight(1f),
                                                                verticalArrangement = Arrangement.spacedBy(0.dp)
                                                            ) {
                                                                Text(
                                                                    e.name,
                                                                    style = MaterialTheme.typography.bodyMedium,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis
                                                                )
                                                                Text(
                                                                    humanSize(e.size),
                                                                    style = MaterialTheme.typography.bodySmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                                )
                                                            }
                                                            TextButton(
                                                                modifier = Modifier.heightIn(min = 48.dp),
                                                                onClick = { downloadFile(e) }
                                                            ) { Text("Download") }
                                                            if (share.rw == "rw") {
                                                                // Destructive: error-toned, never
                                                                // next to the primary action.
                                                                TextButton(
                                                                    modifier = Modifier.heightIn(min = 48.dp),
                                                                    onClick = { deleteFile(e) },
                                                                    colors = ButtonDefaults.textButtonColors(
                                                                        contentColor = MaterialTheme.colorScheme.error
                                                                    )
                                                                ) { Text("Delete") }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // --- (3) ADMIN zone: separated power tools ------------------------
            item(key = "admin") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        HorizontalDivider(Modifier.weight(1f), thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            "ADMIN",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            letterSpacing = 2.sp
                        )
                        HorizontalDivider(Modifier.weight(1f), thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    SectionCard(admin = true) {
                        // Trust: visible ONLY for can_enroll=1 devices (GET
                        // /trust 403s for everyone else). Enrollment-authority
                        // toggles, the local device's per-target control
                        // matrix, and the local PIN.
                        Text(
                            "Device trust",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        when {
                            canEnroll == null -> LoadingRow("checking trust…")
                            canEnroll == false -> EmptyRow(
                                "This device has no enrollment authority — nothing to manage."
                            )
                        }
                        val t = trust
                        if (canEnroll == true && t != null) {
                            // Expandable: enrollment authority (who may mint certs).
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable { trustOpen = !trustOpen },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Enrollment authority",
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    if (trustOpen) "▾" else "▸",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            AnimatedVisibility(
                                visible = trustOpen,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut()
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (d in t.devices) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                d.id + (if (d.hasPin) "  🔒" else ""),
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Switch(
                                                checked = d.canEnroll,
                                                onCheckedChange = { allow ->
                                                    trustMsg = null
                                                    Thread {
                                                        trustMsg = Trust.setEnrollFlag(ctx, d.id, allow)
                                                        refreshTrust()
                                                    }.start()
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            // Expandable: this device's control matrix.
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable { matrixOpen = !matrixOpen },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "My control matrix (denied targets for $deviceId)",
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 2
                                )
                                Text(
                                    if (matrixOpen) "▾" else "▸",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            AnimatedVisibility(
                                visible = matrixOpen,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut()
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (other in t.devices.filter { it.id != deviceId }) {
                                        val denied = deviceId in t.denials.mapNotNull { p ->
                                            if (p.first == deviceId) p.second else null
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                other.id,
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Switch(
                                                checked = denied,
                                                onCheckedChange = { deny ->
                                                    trustMsg = null
                                                    Thread {
                                                        trustMsg = Trust.setDeny(ctx, deviceId, other.id, deny)
                                                        refreshTrust()
                                                    }.start()
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            trustMsg?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            // Local destructive PIN: stored hashed on-device AND
                            // on the hub (gates destructive presets aimed at
                            // THIS device too).
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedButton(
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    onClick = { showPinSet = true; pinSetEntry = "" }
                                ) { Text(if (hasLocalPin) "Change PIN" else "Set PIN") }
                                if (hasLocalPin) {
                                    OutlinedButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error
                                        ),
                                        onClick = {
                                            Thread {
                                                trustMsg = Trust.clearPin(ctx, deviceId)
                                                ConfigStore.clearLocalPin(ctx)
                                                hasLocalPin = false
                                                refreshTrust()
                                            }.start()
                                        }
                                    ) { Text("Clear PIN") }
                                }
                            }
                        }

                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        // Onboarding: authorize a new device (shows the QR) or
                        // join from a new device (paste the bundle). v0.7.0
                        // (Task 2.0a): the Enroll button is GATED on enrollment
                        // authority — hidden entirely when GET /trust answered
                        // 403 for this device (can_enroll=0), so a non-enroller
                        // phone never mints certs.
                        Text(
                            "Onboarding",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (canEnroll != false) {
                                OutlinedButton(
                                    enabled = ready && canEnroll != false,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    onClick = { showEnroll = true; enrollQr = null; enrollMsg = null }
                                ) { Text("Enroll new device") }
                            }
                            OutlinedButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                onClick = { showJoin = true; joinMsg = null }
                            ) { Text("Join via QR") }
                        }
                        enrollMsg?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
                        }
                        joinMsg?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
                        }

                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        // Connection setup: hub URL + device id + connect.
                        // Collapsed by default once configured; auto-opened for
                        // a fresh install (no config yet).
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { setupOpen = !setupOpen },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Connection setup",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    if (ready) "${ConfigStore.load(ctx).hubUrl}" else "not configured",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                if (setupOpen) "▾" else "▸",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        AnimatedVisibility(
                            visible = setupOpen,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedTextField(
                                    value = hubUrl,
                                    onValueChange = { hubUrl = it },
                                    label = { Text("Hub URL (ws://host:port/ws)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = deviceId,
                                    onValueChange = { deviceId = it },
                                    label = { Text("Device ID") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Button(
                                        enabled = ready,
                                        onClick = {
                                            ConfigStore.save(ctx, ClientConfig(hubUrl, deviceId))
                                            Toast.makeText(ctx, "config saved", Toast.LENGTH_SHORT).show()
                                            ctx.startForegroundService(Intent(ctx, MastermindService::class.java))
                                        }
                                    ) {
                                        Text("Save & connect")
                                    }
                                    // Destructive: error-toned, separated from
                                    // the primary connect action.
                                    OutlinedButton(
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error
                                        ),
                                        onClick = {
                                            ctx.stopService(Intent(ctx, MastermindService::class.java))
                                            status = "stopped"
                                        }
                                    ) {
                                        Text("Disconnect")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Footer: advertised caps (kept from v0.2.0 status area).
            item(key = "footer") {
                Text(
                    "caps: ${caps.joinToString(", ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // --- dialogs (outside the LazyColumn: they are windows, not content) ---

        // Task 1.5 — QR onboarding: authorize a new device (shows the QR) or
        // join from a new device (paste the bundle; camera scan is a TODO).
        if (showEnroll) {
            AlertDialog(
                onDismissRequest = { showEnroll = false; enrollBusy = false },
                title = { Text("Enroll new device") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = enrollId,
                            onValueChange = { enrollId = it },
                            label = { Text("New device ID (e.g. huawei)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (enrollBusy) LoadingRow("issuing…")
                        enrollQr?.let { qr ->
                            Image(
                                bitmap = Enroll.qrBitmap(qr, 640).asImageBitmap(),
                                contentDescription = "Enrollment QR",
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "Single-use, valid 15 min. Scan from the new device's 'Join via QR'.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            OutlinedButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                onClick = {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                                        as ClipboardManager
                                    cm.setPrimaryClip(
                                        ClipData.newPlainText("Mastermind enroll bundle", qr)
                                    )
                                    Enroll.toast(
                                        ctx,
                                        "Bundle copied - paste into a file on the desktop"
                                    )
                                }
                            ) { Text("Copy bundle") }
                        }
                        enrollMsg?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !enrollBusy && enrollId.isNotBlank(),
                        onClick = {
                            enrollBusy = true
                            enrollMsg = null
                            enrollQr = null
                            val id = enrollId.trim()
                            Thread {
                                try {
                                    enrollQr = Enroll.create(ctx, id)
                                    enrollMsg = null
                                } catch (e: Exception) {
                                    enrollMsg = "enroll failed: ${e.message}"
                                }
                                enrollBusy = false
                            }.start()
                        }
                    ) { Text("Create QR") }
                },
                dismissButton = {
                    TextButton(onClick = { showEnroll = false }) { Text("Close") }
                }
            )
        }

        if (showJoin) {
            AlertDialog(
                onDismissRequest = { if (!joinBusy) showJoin = false },
                title = { Text("Join via QR") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Paste the enrollment bundle shown on the authorizing device.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = joinText,
                            onValueChange = { joinText = it },
                            label = { Text("MM1.… bundle") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (joinBusy) LoadingRow("joining…")
                        joinMsg?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !joinBusy && joinText.isNotBlank(),
                        onClick = {
                            joinBusy = true
                            joinMsg = null
                            val raw = joinText
                            Thread {
                                try {
                                    val b = Enroll.decode(raw)
                                    Enroll.acceptBundle(ctx, b)
                                    val wgInfo = Enroll.installWg(ctx, b.device, Enroll.wgQuickConfig(b))
                                    joinMsg = "joined as ${b.device} — $wgInfo"
                                    // Refresh the config screen + connect with the
                                    // STORED identity (CertAuth picks filesDir/enroll).
                                    hubUrl = b.hub
                                    deviceId = b.device
                                    ctx.startForegroundService(Intent(ctx, MastermindService::class.java))
                                    showJoin = false
                                } catch (e: Exception) {
                                    joinMsg = "join failed: ${e.message}"
                                }
                                joinBusy = false
                            }.start()
                        }
                    ) { Text("Join") }
                },
                dismissButton = {
                    TextButton(onClick = { showJoin = false }) { Text("Cancel") }
                }
            )
        }

        // Task 2.0a — PIN prompt for a destructive preset tap. The PIN is
        // verified against the LOCAL stored hash first (wrong PIN never
        // leaves the device); a match rides the cmd_up payload to the hub.
        pinFor?.let { p ->
            AlertDialog(
                onDismissRequest = { pinFor = null },
                title = { Text("PIN required") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "⚠ \"${p.label}\" is a destructive action.",
                            color = MaterialTheme.colorScheme.error
                        )
                        OutlinedTextField(
                            value = pinEntry,
                            onValueChange = { pinEntry = it },
                            label = { Text("PIN (4-8 digits)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        pinError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = pinEntry.isNotBlank(),
                        onClick = {
                            if (!ConfigStore.verifyLocalPin(ctx, pinEntry)) {
                                pinError = "wrong PIN"
                            } else {
                                val sent = MastermindService.instance
                                    ?.sendCmdUp("rig", p.name, pinEntry) == true
                                pinFor = null
                                if (sent) buzz() else {
                                    Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    ) { Text("Run") }
                },
                dismissButton = {
                    TextButton(onClick = { pinFor = null }) { Text("Cancel") }
                }
            )
        }

        // Task 2.0a — set/change the LOCAL destructive PIN (Trust section).
        // Stored hashed on-device and pushed hashed to the hub for this
        // device, so destructive presets aimed at it are gated too.
        if (showPinSet) {
            AlertDialog(
                onDismissRequest = { showPinSet = false },
                title = { Text(if (hasLocalPin) "Change PIN" else "Set PIN") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Protects destructive actions on $deviceId. 4-8 digits.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = pinSetEntry,
                            onValueChange = { pinSetEntry = it },
                            label = { Text("PIN (4-8 digits)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = Regex("^[0-9]{4,8}$").matches(pinSetEntry),
                        onClick = {
                            val pin = pinSetEntry
                            showPinSet = false
                            Thread {
                                ConfigStore.setLocalPin(ctx, pin)
                                val err = Trust.setPin(ctx, deviceId, pin)
                                trustMsg = err ?: "PIN set for $deviceId"
                                hasLocalPin = true
                                refreshTrust()
                            }.start()
                        }
                    ) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { showPinSet = false }) { Text("Cancel") }
                }
            )
        }

        // Task 2.0b — share-sheet destination: an ACTION_SEND EXTRA_STREAM
        // lands here (manifest intent-filter) → pick one of THIS device's
        // rw shares → upload. Cancel clears the pending Uri.
        if (pendingUpload != null) {
            AlertDialog(
                onDismissRequest = { pendingUpload = null },
                title = { Text("Send file to…") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Pick a writable share for the incoming file.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        val rwShares = shares?.filter { it.rw == "rw" } ?: emptyList()
                        if (rwShares.isEmpty()) {
                            Text("No writable shares.", style = MaterialTheme.typography.bodySmall)
                        }
                        for (share in rwShares) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                onClick = {
                                    val uri = pendingUpload
                                    pendingUpload = null
                                    if (uri != null) {
                                        Thread {
                                            filesBusy = "uploading to ${share.name}…"
                                            try {
                                                val name = uri.lastPathSegment
                                                    ?.substringAfterLast('/') ?: "upload.bin"
                                                val tmp = Shares.copyStreamToCache(ctx, uri, "share-in.bin")
                                                    ?: throw Exception("cannot read the shared file")
                                                try {
                                                    Shares.upload(ctx, share.name, name, tmp)
                                                } finally { tmp.delete() }
                                                filesMsg = "uploaded $name to ${share.name}"
                                            } catch (err: Exception) {
                                                filesMsg = err.message
                                            }
                                            filesBusy = null
                                        }.start()
                                    }
                                }
                            ) { Text(share.name) }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { pendingUpload = null }) { Text("Cancel") }
                }
            )
        }
    }
}
