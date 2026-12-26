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
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Task 2.0b helpers — humanized file size + share-relative path joins.
private fun humanSize(b: Long): String = when {
    b >= 1_000_000_000 -> "%.1f GB".format(b / 1.0e9)
    b >= 1_000_000 -> "%.1f MB".format(b / 1.0e6)
    b >= 1_000 -> "%.1f KB".format(b / 1.0e3)
    else -> "$b B"
}

private fun joinPath(base: String, name: String): String =
    if (base.isEmpty()) name else "$base/$name"

// Task 2.3 — humanized relative age for ISO timestamps (WG handshakes, clip
// history). Parse failure → the raw string (never crash over cosmetics).
private val ISO_PARSE = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

private fun relativeAge(iso: String?): String {
    if (iso.isNullOrBlank()) return "never"
    val ms = try { ISO_PARSE.parse(iso)?.time } catch (_: Exception) { null } ?: return iso
    val secs = (System.currentTimeMillis() - ms) / 1000
    return when {
        secs < 90 -> "just now"
        secs < 3600 -> "${secs / 60} min ago"
        secs < 86400 -> "${secs / 3600} h ago"
        else -> "${secs / 86400} d ago"
    }
}

// --- Task 2.1/2.3 UI ----------------------------------------------------------
// v0.9.0 redesigned the console into a single scroll; v0.12.0 (Task 2.3)
// restructures it into a bottom pill navigation with five pages — HOME
// (connection + status + Actions), PEERS (fleet + WG peer management), FILES,
// CLIPBOARD (latest entry + history with copy/pin/delete, no Push button —
// auto-sync covers pushing), SETTINGS (Trust, Onboarding, Connection setup,
// auto-sync toggle, caps). LOGIC IS UNCHANGED: every state variable, worker
// thread, dialog and protocol call is the existing code path, reorganized.
// All state lives in ConfigScreen (never leaves composition), so tab switches
// preserve it (toggles, expanded sections, file navigation).

private enum class ConnState { ONLINE, CONNECTING, RECONNECTING, STOPPED }

private fun connStateOf(status: String): ConnState = when {
    status.startsWith("online") -> ConnState.ONLINE
    status.startsWith("connecting") -> ConnState.CONNECTING
    status.startsWith("reconnecting") -> ConnState.RECONNECTING
    else -> ConnState.STOPPED
}

// State colors: restrained, readable on both light and dark fallback schemes.
private val StateOnline = Color(0xFF6EE7A0)
private val StateReconnecting = Color(0xFFFFB454)
private val StateStopped = Color(0xFF8B938F)

// --- Task 3.7 (v0.20.0): PhoneBox-look design tokens -------------------------
// Applied app-wide: near-black green-tinted bg, #161C19 cards with a hairline
// #232B26 border, muted #8B938F secondary text, hot pink as the single neon
// accent, plus per-metric accents for the progress bars.
private object Pb {
    val Bg = Color(0xFF0B100E)
    val Card = Color(0xFF161C19)
    val Border = Color(0xFF232B26)
    val Track = Color(0xFF1F2723)
    val Muted = Color(0xFF8B938F)
    val Text = Color(0xFFFFFFFF)
    val Pink = Color(0xFFFF4D8F)
    val Teal = Color(0xFF3DD6C6)
    val Green = Color(0xFF6EE7A0)
    val Lavender = Color(0xFFB79CFF)
    val Amber = Color(0xFFFFB454)
    val Blue = Color(0xFFA9C7FF)
}

private val MastermindDark = darkColorScheme(
    primary = Pb.Pink,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF3A1F2C),
    onPrimaryContainer = Color(0xFFFFD9E6),
    secondary = Pb.Teal,
    onSecondary = Color(0xFF062B27),
    secondaryContainer = Pb.Track,
    onSecondaryContainer = Pb.Text,
    tertiary = Pb.Lavender,
    onTertiary = Color(0xFF20123B),
    error = Color(0xFFFF6B7A),
    onError = Color(0xFF2B0006),
    errorContainer = Color(0xFF4A1219),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Pb.Bg,
    onBackground = Pb.Text,
    surface = Pb.Card,
    onSurface = Pb.Text,
    surfaceVariant = Pb.Card,
    onSurfaceVariant = Pb.Muted,
    outline = Pb.Border,
    outlineVariant = Pb.Border
)

@Composable
fun MastermindTheme(content: @Composable () -> Unit) {
    // v0.20.0: the app-wide PhoneBox look always wins over dynamic color /
    // system light mode — the tokens above are the design.
    MaterialTheme(colorScheme = MastermindDark, content = content)
}

// --- Task 3.7 (v0.20.0): PhoneBox primitives ---------------------------------
// Eyebrow: uppercase bold italic, 11sp, 0.1em tracking, pink by default.
@Composable
private fun Eyebrow(text: String, color: Color = Pb.Pink, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(Locale.US),
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.Bold,
            fontStyle = FontStyle.Italic,
            letterSpacing = 1.1.sp,
            fontSize = 11.sp
        ),
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

// Thin 4dp pill progress bar on a #1F2723 track.
@Composable
private fun PillBar(frac: Float, color: Color, modifier: Modifier = Modifier, height: Dp = 4.dp) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(999.dp))
            .background(Pb.Track)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(frac.coerceIn(0f, 1f))
                .fillMaxHeight()
                .clip(RoundedCornerShape(999.dp))
                .background(color)
        )
    }
}

// 32dp letter-avatar circle with a pastel color hashed from the name.
private val AvatarPalette = listOf(
    Color(0xFFA8E6CF), Color(0xFFFFD3B6), Color(0xFFB5D6FF), Color(0xFFE0C3FC),
    Color(0xFFFFF3B0), Color(0xFFB2F7EF), Color(0xFFFFC9DE), Color(0xFFC7F0BD)
)
private fun avatarColor(name: String): Color {
    var h = 0
    for (c in name) h = (h * 31 + c.code) and 0x7FFFFFFF
    return AvatarPalette[h % AvatarPalette.size]
}
@Composable
private fun LetterAvatar(name: String, size: Dp = 32.dp) {
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(avatarColor(name)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            name.trim().take(1).uppercase(Locale.US).ifBlank { "?" },
            color = Color(0xFF0B100E),
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.45f).sp
        )
    }
}

// Segmented pill toggle (CPU | RAM): light active pill on a dark track.
@Composable
private fun SegmentedToggle(
    left: String,
    right: String,
    leftSelected: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Pb.Track)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for ((label, sel) in listOf(left to leftSelected, right to !leftSelected)) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (sel) Color(0xFFEDF3EF) else Color.Transparent)
                    .clickable { onSelect(label == left) }
                    .padding(horizontal = 14.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    label.uppercase(Locale.US),
                    color = if (sel) Pb.Bg else Pb.Muted,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    letterSpacing = 1.sp
                )
            }
        }
    }
}

// Label + right-aligned bold value + thin colored bar (MEMORY rows).
@Composable
private fun MetricRow(label: String, value: String, frac: Float, color: Color) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label.uppercase(Locale.US),
                fontSize = 11.sp,
                letterSpacing = 1.sp,
                color = Pb.Muted,
                modifier = Modifier.weight(1f)
            )
            Text(value, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Pb.Text)
        }
        PillBar(frac, color)
    }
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

// --- Task 2.3 — bottom pill navigation ----------------------------------------
// Material3 NavigationBar styled as a floating pill (32dp rounded clip,
// surfaceVariant tint). Pages: PANEL / PEERS / FILES / CLIPS / SETTINGS.
// v0.19.0 (Task 3.6): PANEL replaces HOME as the first/default tab.
private enum class NavTab(val label: String, val glyph: String) {
    PANEL("Panel", "▦"),
    PEERS("Peers", "⇉"),
    FILES("Files", "▤"),
    CLIPS("Clips", "⧉"),
    SETTINGS("Settings", "⚙")
}

@Composable
private fun BottomPillNav(selected: NavTab, onSelect: (NavTab) -> Unit) {
    // v0.20.0: PhoneBox-style pill bar — dark pill, pink-tinted active pill
    // with a page-dot under the label.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(Pb.Card)
            .border(1.dp, Pb.Border, RoundedCornerShape(999.dp))
            .padding(6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (t in NavTab.entries) {
            val sel = t == selected
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (sel) Pb.Pink.copy(alpha = 0.16f) else Color.Transparent)
                    .clickable { onSelect(t) }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    t.glyph,
                    fontSize = 16.sp,
                    color = if (sel) Pb.Pink else Pb.Muted
                )
                Text(
                    t.label,
                    fontSize = 10.sp,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    color = if (sel) Pb.Pink else Pb.Muted
                )
                Box(
                    Modifier
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(if (sel) Pb.Pink else Color.Transparent)
                )
            }
        }
    }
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
        // Task 2.3 — auto-connect on app start: a saved config starts the
        // foreground WS service immediately (no "Save & connect" tap needed).
        // Respects existing config only — a fresh install (nothing saved)
        // waits for Connection setup, exactly as before.
        if (ConfigStore.hasConfig(this)) {
            startForegroundService(Intent(this, MastermindService::class.java))
        }
        // Task 2.0b share-sheet target: ACTION_SEND with EXTRA_STREAM (the
        // manifest advertises application/*) → hand the Uri to the Files page
        // dialog, which picks a destination share and uploads it.
        val incoming: Uri? = if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        } else null
        setContent {
            MastermindTheme {
                // Task 2.2 insets fix: safeDrawing padding at the root so
                // content no longer draws under the status bar or the
                // gesture/nav bars (the pill nav sits inside it too).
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
    // Task 3.0 — the v1.7 action catalog (shell + phone) + editor dialog state.
    var actions by remember { mutableStateOf(MastermindService.actions) }
    var actionDraft by remember { mutableStateOf<ActionDraft?>(null) }
    var actionsMsg by remember { mutableStateOf<String?>(null) }
    var upResult by remember { mutableStateOf(MastermindService.lastUpResult) }
    // Task 3.6 (v0.19.0) — PANEL widget grid: layout rows + type catalog from
    // GET /widgets, payloads from GET /widgets/data (5s hub cache, polled 15s
    // while PANEL is visible). The editor is can_enroll-gated (server enforces).
    var widgets by remember { mutableStateOf<List<Widgets.Widget>?>(null) }
    var widgetTypes by remember { mutableStateOf<List<Widgets.Type>>(emptyList()) }
    var widgetData by remember { mutableStateOf<JSONObject?>(null) }
    var widgetsMsg by remember { mutableStateOf<String?>(null) }
    var widgetsRefreshing by remember { mutableStateOf(false) }
    var showPanelEdit by remember { mutableStateOf(false) }
    // Task 3.2 (v1.9): the PEERS Control screen target (null = PEERS list).
    var controlTarget by rememberSaveable { mutableStateOf<String?>(null) }
    // Task 3.3 (v1.10): the PEERS View screen target (fullscreen viewer).
    var screenTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var fleetClip by remember { mutableStateOf(MastermindService.latestClip) }

    // Task 2.2 — Clipboard auto-sync: the toggle lives in ConfigStore; the
    // accessibility-service enable state is polled live alongside status.
    // v0.12.0: the toggle moved to the SETTINGS page.
    var autoSync by remember { mutableStateOf(ConfigStore.clipboardAutoSync(ctx)) }
    var a11yOn by remember { mutableStateOf(ClipboardMonitor.isEnabled(ctx)) }
    // Task 3.5 (v0.18.0): MediaProjection screen source for phone→phone viewing.
    var screenActive by remember { mutableStateOf(ScreenSourceService.isActive) }
    val captureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == android.app.Activity.RESULT_OK && data != null) {
            ScreenSourceService.start(ctx, res.resultCode, data)
            screenActive = true
        } else {
            Toast.makeText(ctx, "screen capture not granted", Toast.LENGTH_SHORT).show()
        }
    }

    // Task 3.1 — notification mirror: SETTINGS toggle + listener-grant state,
    // HOME bell sheet (REST list merged with live pushes from the service).
    var mirrorOn by remember { mutableStateOf(ConfigStore.notificationsMirror(ctx)) }
    var notifAccessOn by remember { mutableStateOf(NotifListener.isEnabled(ctx)) }
    var notifs by remember { mutableStateOf<List<Notifs.Notif>?>(null) }
    var notifPush by remember { mutableStateOf(MastermindService.recentNotifications) }
    var approvals by remember { mutableStateOf(MastermindService.pendingApprovals) }
    var showNotifs by remember { mutableStateOf(false) }
    var notifMsg by remember { mutableStateOf<String?>(null) }
    fun refreshNotifs() {
        Thread {
            notifs = try { Notifs.list(ctx) } catch (e: Exception) { null }
        }.start()
    }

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
    // Destructive-action PIN prompt (Actions section). Holds either a catalog
    // action (v0.13) or a legacy preset (old hub fallback).
    var pinFor by remember { mutableStateOf<PinRequest?>(null) }
    var pinEntry by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    // Local PIN set/clear dialog (Trust section).
    var showPinSet by remember { mutableStateOf(false) }
    var pinSetEntry by remember { mutableStateOf("") }
    // Task 1.4c-preview — Fleet card: the shared /devices snapshot (live
    // online flag + heartbeat battery/charging + wg_reachable) rendered on
    // THIS interface; desktop/other UIs render the same endpoint.
    var fleet by remember { mutableStateOf<List<JSONObject>>(emptyList()) }

    // Task 2.0b — Files page state: shares list (null = loading), open share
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

    // Task 2.3 — WG peer management state (can_enroll gated: only fetched for
    // enroller devices). Removable = orphan/legacy peers (the hub refuses
    // inventory-mapped + reserved addresses anyway; the flag drives the UI).
    var wgPeers by remember { mutableStateOf<List<Wg.Peer>?>(null) }
    var wgMsg by remember { mutableStateOf<String?>(null) }
    var wgConfirm by remember { mutableStateOf<Wg.Peer?>(null) }
    fun refreshWgPeers() {
        Thread {
            wgPeers = try { Wg.list(ctx) } catch (e: Exception) { null }
        }.start()
    }

    fun removeWgPeer(p: Wg.Peer) {
        wgConfirm = null
        wgMsg = "removing ${p.name}…"
        Thread {
            wgMsg = Wg.delete(ctx, p.id) ?: "removed ${p.name}"
            refreshWgPeers()
        }.start()
    }

    // Task 2.3 — clip history state: the 50-row window with per-entry
    // Copy/Pin/Delete. `showClipHistory` opens the full-screen history view.
    var clips by remember { mutableStateOf<List<Clips.Clip>?>(null) }
    var clipsMsg by remember { mutableStateOf<String?>(null) }
    var showClipHistory by remember { mutableStateOf(false) }
    fun refreshClips() {
        Thread {
            clips = try { Clips.list(ctx) } catch (e: Exception) { null }
        }.start()
    }

    fun setClipPinned(c: Clips.Clip, pin: Boolean) {
        clipsMsg = if (pin) "pinning…" else "unpinning…"
        Thread {
            clipsMsg = Clips.setPinned(ctx, c.id, pin)
                ?: (if (pin) "pinned" else "unpinned")
            refreshClips()
        }.start()
    }

    fun deleteClip(c: Clips.Clip) {
        clipsMsg = "deleting…"
        Thread {
            clipsMsg = Clips.delete(ctx, c.id) ?: "deleted"
            refreshClips()
        }.start()
    }

    fun copyClip(text: String) {
        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText("mastermind", text))
        Toast.makeText(ctx, "copied ${text.length} chars", Toast.LENGTH_SHORT).show()
    }

    // v0.17.0 (Task 3.4): copy an image clip to the system clipboard as a
    // content URI (FileProvider over cacheDir/clip-images). Sets lastClipHash
    // so the ClipboardMonitor's image poll does not push it back.
    fun copyImage(b64: String, mime: String) {
        try {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            val ext = if (mime.contains("jpeg")) "jpg" else "png"
            val dir = java.io.File(ctx.cacheDir, "clip-images").apply { mkdirs() }
            val f = java.io.File(dir, "clip-${System.currentTimeMillis()}.$ext")
            f.writeBytes(bytes)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx, ctx.packageName + ".fileprovider", f
            )
            val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newUri(ctx.contentResolver, "mastermind", uri))
            MastermindService.lastClipHash = MastermindService.clipHash(b64)
            Toast.makeText(ctx, "copied image (${bytes.size / 1024} KB)", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "copy image failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun refreshTrust() {
        Thread {
            try {
                val s = Trust.get(ctx)
                canEnroll = s != null
                trust = s
                // Task 2.3: enroller devices get the WG peer list too.
                if (s != null && wgPeers == null) refreshWgPeers()
            } catch (e: Exception) {
                trustMsg = "trust fetch failed: ${e.message}"
            }
        }.start()
    }

    // Task 3.0 — action catalog: REST refresh (fallback/after writes) and the
    // run path. Destructive actions go through the same local-PIN dialog as
    // destructive presets; the typed PIN then rides cmd_up for the hub gate.
    fun refreshActions() {
        Thread {
            Actions.list(ctx)?.let { actions = it }
        }.start()
    }

    // Task 3.6 — panel layout + data. refreshWidgets re-reads the rows and the
    // type catalog; refreshWidgetData pulls the computed payload map. A failed
    // list leaves the last good rows on screen (null only means "never loaded").
    fun refreshWidgets() {
        Thread {
            val r = Widgets.list(ctx)
            if (r != null) {
                widgetTypes = r.first
                widgets = r.second
            } else if (widgets == null) {
                widgets = emptyList()
            }
        }.start()
    }

    fun refreshWidgetData() {
        Thread {
            Widgets.data(ctx)?.let { widgetData = it }
        }.start()
    }

    // Pull-to-refresh: layout + payload together, spinner cleared when done.
    fun refreshPanel() {
        widgetsRefreshing = true
        Thread {
            Widgets.list(ctx)?.let { widgetTypes = it.first; widgets = it.second }
            Widgets.data(ctx)?.let { widgetData = it }
            widgetsRefreshing = false
        }.start()
    }

    // Widget manager mutations (server-persisted; errors land in widgetsMsg).
    fun widgetAdd(type: String) {
        Thread {
            val err = Widgets.create(ctx, type, null)
            widgetsMsg = err
            refreshWidgets()
        }.start()
    }

    fun widgetMove(w: Widgets.Widget, delta: Int) {
        val cur = widgets ?: return
        val list = cur.toMutableList()
        val i = list.indexOfFirst { it.id == w.id }
        val j = i + delta
        if (i < 0 || j < 0 || j >= list.size) return
        val tmp = list[i]; list[i] = list[j]; list[j] = tmp
        widgets = list
        Thread {
            val err = Widgets.reorder(ctx, list.map { it.id })
            if (err != null) widgetsMsg = err
            refreshWidgets()
        }.start()
    }

    fun widgetToggle(w: Widgets.Widget) {
        Thread {
            val err = Widgets.update(ctx, w.id, JSONObject().put("enabled", !w.enabled))
            widgetsMsg = err
            refreshWidgets()
        }.start()
    }

    fun widgetRemove(w: Widgets.Widget) {
        Thread {
            val err = Widgets.remove(ctx, w.id)
            widgetsMsg = err
            refreshWidgets()
        }.start()
    }

    fun runAction(a: ActionInfo) {
        if (a.destructive && ConfigStore.hasLocalPin(ctx)) {
            pinFor = PinRequest(a.label, a, null)
            pinEntry = ""
            pinError = null
            return
        }
        val sent = MastermindService.instance?.sendAction(a.id) == true
        if (!sent) Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
    }

    // Fetch the trust state once on open: a 403 (this device is not an
    // enroller) is itself the signal that hides the Trust section + Enroll.
    LaunchedEffect(Unit) { refreshTrust(); refreshShares(); refreshClips(); refreshActions(); refreshWidgets(); refreshWidgetData() }

    // Follow the service status + live caps while the screen is open; every
    // ~15s also refresh the Fleet card's /devices snapshot (cheap: one REST
    // GET, no new protocol frames).
    LaunchedEffect(Unit) {
        var tick = 0
        while (true) {
            status = MastermindService.status
            caps = MastermindService.caps
            if (MastermindService.actions.isNotEmpty()) actions = MastermindService.actions
            upResult = MastermindService.lastUpResult
            fleetClip = MastermindService.latestClip
            a11yOn = ClipboardMonitor.isEnabled(ctx)
            notifAccessOn = NotifListener.isEnabled(ctx)
            screenActive = ScreenSourceService.isActive
            // v0.18.0: keep the advertised caps live (input_sink / screen_src)
            // without waiting for a service event.
            MastermindService.refreshCaps(ctx)
            notifPush = MastermindService.recentNotifications
            approvals = MastermindService.pendingApprovals
            if (tick % 15 == 0) refreshFleet()
            tick++
            delay(1000)
        }
    }

    // Task 1.4b3 / Task 2.3 — release check on open, then a 30 s foreground
    // poll while the app is OPEN. The poll uses an ETag/If-None-Match
    // conditional request (304s do not count against GitHub rate limits);
    // 403/429 backs off exponentially up to 15 min. The 6 h background check
    // in MastermindService keeps running as before. The receiver turns
    // "download finished" into the system install prompt.
    LaunchedEffect(Unit) {
        UpdateChecker.registerReceiver(ctx)
        val info = UpdateChecker.checkLatest()
        if (info != null && UpdateChecker.isNewer(info.version, UpdateChecker.installedVersion(ctx))) {
            update = info
        }
        while (true) {
            delay(UpdateChecker.pollIntervalMs())
            val r = UpdateChecker.checkLatestConditional()
            if (r.info != null &&
                UpdateChecker.isNewer(r.info.version, UpdateChecker.installedVersion(ctx))
            ) {
                update = r.info
            }
        }
    }

    val ready = hubUrl.isNotBlank() && deviceId.isNotBlank()
    val connected = status.startsWith("online")
    val conn = connStateOf(status)
    val haptics = LocalHapticFeedback.current
    val buzz = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }

    // Presentation-only UI state (expand/collapse + selected tab). All of it
    // lives HERE (never leaves composition) so tab switches preserve it.
    var selectedTab by rememberSaveable { mutableStateOf(NavTab.PANEL) }

    // Task 3.6 — poll the widget payloads every 15 s while PANEL is visible
    // (the hub caches ~5 s, so this is one cheap GET per 15 s).
    LaunchedEffect(selectedTab) {
        while (selectedTab == NavTab.PANEL) {
            refreshWidgetData()
            delay(15_000)
        }
    }
    var setupOpen by remember { mutableStateOf(hubUrl.isBlank() || deviceId.isBlank()) }
    var trustOpen by remember { mutableStateOf(true) }
    var matrixOpen by remember { mutableStateOf(true) }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // --- page content (selected tab; state preserved across switches)
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                when (selectedTab) {
                    NavTab.PANEL -> PanelPage(
                        ctx = ctx,
                        deviceId = deviceId,
                        status = status,
                        conn = conn,
                        battery = fleet.firstOrNull { it.optString("id") == deviceId }
                            ?.optInt("battery", -1)?.takeIf { it >= 0 },
                        update = update,
                        actions = actions,
                        upResult = upResult,
                        actionsMsg = actionsMsg,
                        canEnroll = canEnroll == true,
                        widgets = widgets,
                        widgetData = widgetData,
                        widgetsMsg = widgetsMsg,
                        refreshing = widgetsRefreshing,
                        onRefresh = { refreshPanel() },
                        onOpenNotifs = {
                            showNotifs = true
                            notifMsg = null
                            refreshNotifs()
                        },
                        onEditPanel = { showPanelEdit = true; widgetsMsg = null },
                        onRunAction = { a -> runAction(a) },
                        onNewAction = {
                            actionsMsg = null
                            actionDraft = ActionDraft(
                                target = fleet.firstOrNull()?.optString("id")?.ifBlank { "rig" } ?: "rig"
                            )
                        },
                        onEditAction = { a ->
                            actionsMsg = null
                            actionDraft = ActionDraft(
                                id = a.id,
                                label = a.label,
                                kind = a.kind,
                                target = a.target,
                                command = a.spec.optString("command"),
                                runMode = a.spec.optString("run_mode", "supervised").ifBlank { "supervised" },
                                phoneType = a.spec.optString("type", "ping").ifBlank { "ping" },
                                params = (a.spec.optJSONObject("params") ?: JSONObject()).toString(),
                                destructive = a.destructive,
                            )
                        },
                        onOpenPeers = { selectedTab = NavTab.PEERS },
                        onOpenClips = { selectedTab = NavTab.CLIPS },
                        onMediaCmd = { target, action ->
                            val sent = MastermindService.instance?.sendMediaCmd(target, action) == true
                            if (!sent) Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                        }
                    )
                    NavTab.PEERS -> {
                        val ct = controlTarget
                        val st = screenTarget
                        if (st != null) {
                            val row = fleet.firstOrNull { it.optString("id") == st }
                            ScreenViewerPage(
                                target = st,
                                online = row != null && row.optInt("online") == 1,
                                hasInput = row != null && (deviceHasCap(row, "input") ||
                                    deviceHasCap(row, "input_sink")),
                                absolute = row != null && deviceHasCap(row, "screen_src"),
                                send = { fields ->
                                    MastermindService.instance?.sendInput(st, fields) == true
                                },
                                onBack = { screenTarget = null }
                            )
                        } else if (ct != null) {
                            val row = fleet.firstOrNull { it.optString("id") == ct }
                            ControlPage(
                                target = ct,
                                online = row != null && row.optInt("online") == 1,
                                send = { fields ->
                                    MastermindService.instance?.sendInput(ct, fields) == true
                                },
                                onBack = { controlTarget = null }
                            )
                        } else {
                            PeersPage(
                                fleet = fleet,
                                connected = connected,
                                canEnroll = canEnroll,
                                wgPeers = wgPeers,
                                wgMsg = wgMsg,
                                onRefreshWg = { refreshWgPeers() },
                                onConfirmRemove = { p -> wgConfirm = p },
                                onControl = { id -> controlTarget = id },
                                onView = { id -> screenTarget = id }
                            )
                        }
                    }
                    NavTab.FILES -> FilesPage(
                        shares = shares,
                        filesShare = filesShare,
                        filesPath = filesPath,
                        filesList = filesList,
                        filesBusy = filesBusy,
                        filesMsg = filesMsg,
                        onBack = { filesShare = null; filesMsg = null },
                        onOpen = { openShare(it) },
                        onUp = { filesPath = filesPath.substringBeforeLast('/'); loadFiles() },
                        onInto = { filesPath = joinPath(filesPath, it); loadFiles() },
                        onRefresh = { filesMsg = null; loadFiles() },
                        onUpload = { pickUpload.launch(arrayOf("*/*")) },
                        onDownload = { downloadFile(it) },
                        onDeleteFile = { deleteFile(it) }
                    )
                    NavTab.CLIPS -> ClipboardPage(
                        clip = fleetClip,
                        onCopy = { copyClip(it); buzz() },
                        onCopyImage = { b64, mime -> copyImage(b64, mime); buzz() },
                        onOpenHistory = {
                            showClipHistory = true
                            clipsMsg = null
                            refreshClips()
                        }
                    )
                    NavTab.SETTINGS -> SettingsPage(
                        ctx = ctx,
                        hubUrl = hubUrl,
                        deviceId = deviceId,
                        ready = ready,
                        canEnroll = canEnroll,
                        trust = trust,
                        trustMsg = trustMsg,
                        trustOpen = trustOpen,
                        matrixOpen = matrixOpen,
                        hasLocalPin = hasLocalPin,
                        autoSync = autoSync,
                        a11yOn = a11yOn,
                        mirrorOn = mirrorOn,
                        notifAccessOn = notifAccessOn,
                        screenActive = screenActive,
                        caps = caps,
                        setupOpen = setupOpen,
                        onToggleSetup = { setupOpen = !setupOpen },
                        onHubUrl = { hubUrl = it },
                        onDeviceId = { deviceId = it },
                        onSaveConnect = {
                            ConfigStore.save(ctx, ClientConfig(hubUrl, deviceId))
                            Toast.makeText(ctx, "config saved", Toast.LENGTH_SHORT).show()
                            ctx.startForegroundService(Intent(ctx, MastermindService::class.java))
                        },
                        onDisconnect = {
                            ctx.stopService(Intent(ctx, MastermindService::class.java))
                            status = "stopped"
                        },
                        onTrustOpen = { trustOpen = !trustOpen },
                        onMatrixOpen = { matrixOpen = !matrixOpen },
                        onEnrollFlag = { dev, allow ->
                            trustMsg = null
                            Thread {
                                trustMsg = Trust.setEnrollFlag(ctx, dev, allow)
                                refreshTrust()
                            }.start()
                        },
                        onDeny = { source, target, deny ->
                            trustMsg = null
                            Thread {
                                trustMsg = Trust.setDeny(ctx, source, target, deny)
                                refreshTrust()
                            }.start()
                        },
                        onClearPin = {
                            Thread {
                                trustMsg = Trust.clearPin(ctx, deviceId)
                                ConfigStore.clearLocalPin(ctx)
                                hasLocalPin = false
                                refreshTrust()
                            }.start()
                        },
                        onSetPin = { showPinSet = true; pinSetEntry = "" },
                        onShowEnroll = { showEnroll = true; enrollQr = null; enrollMsg = null },
                        onShowJoin = { showJoin = true; joinMsg = null },
                        onAutoSync = { on ->
                            ConfigStore.setClipboardAutoSync(ctx, on)
                            autoSync = on
                            if (on && !ClipboardMonitor.isEnabled(ctx)) {
                                Toast.makeText(
                                    ctx,
                                    "Enable Mastermind in Accessibility",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        onOpenA11y = {
                            try {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            } catch (_: Exception) {
                                Toast.makeText(ctx, "no accessibility settings screen", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onMirror = { on ->
                            ConfigStore.setNotificationsMirror(ctx, on)
                            mirrorOn = on
                            if (on && !NotifListener.isEnabled(ctx)) {
                                Toast.makeText(
                                    ctx,
                                    "Enable Mastermind in notification access",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        onOpenNotifAccess = {
                            try {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            } catch (_: Exception) {
                                Toast.makeText(ctx, "no notification access screen", Toast.LENGTH_SHORT).show()
                            }
                        },
                        // Task 3.5 (v0.18.0): start/stop the MediaProjection
                        // screen source (phone→phone viewing).
                        onShareScreen = {
                            try {
                                val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                                    as android.media.projection.MediaProjectionManager
                                captureLauncher.launch(mpm.createScreenCaptureIntent())
                            } catch (_: Exception) {
                                Toast.makeText(ctx, "screen capture unavailable", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onStopScreen = {
                            ScreenSourceService.stop(ctx)
                            screenActive = false
                        },
                        onRefreshTrust = { refreshTrust() }
                    )
                }

                // --- clip history overlay (full-screen, above the page) ----
                if (showClipHistory) {
                    ClipHistoryOverlay(
                        clips = clips,
                        msg = clipsMsg,
                        onBack = { showClipHistory = false },
                        onCopy = { copyClip(it) },
                        onCopyImage = { b64, mime -> copyImage(b64, mime) },
                        onPin = { setClipPinned(it, true) },
                        onUnpin = { setClipPinned(it, false) },
                        onDelete = { deleteClip(it) },
                        onRefresh = { clipsMsg = null; refreshClips() }
                    )
                }

                // --- Task 3.6 panel editor (admin only, can_enroll) --------
                if (showPanelEdit) {
                    PanelEditorOverlay(
                        widgets = widgets,
                        types = widgetTypes,
                        msg = widgetsMsg,
                        onBack = { showPanelEdit = false; widgetsMsg = null },
                        onMove = { w, d -> widgetMove(w, d) },
                        onToggle = { w -> widgetToggle(w) },
                        onRemove = { w -> widgetRemove(w) },
                        onAdd = { t -> widgetAdd(t) }
                    )
                }

                // --- Task 3.1 notification sheet (bell): REST history merged
                // with live notify_evt pushes, newest first -----------------
                if (showNotifs) {
                    val live = notifPush.map {
                        Notifs.Notif(it.id, it.from, it.app, it.title, it.text, it.ts)
                    }
                    val merged = (live + (notifs ?: emptyList()))
                        .distinctBy { "${it.ts}|${it.app}|${it.title}" }
                        .sortedByDescending { it.ts }
                    AlertDialog(
                        onDismissRequest = { showNotifs = false },
                        title = { Text("Notifications") },
                        text = {
                            Column(
                                modifier = Modifier.heightIn(max = 440.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (notifs == null) LoadingRow("loading…")
                                if (merged.isEmpty() && notifs != null) {
                                    Text(
                                        "No mirrored notifications yet.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                for (n in merged) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            n.title.ifBlank { n.app },
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (n.text.isNotBlank()) {
                                            Text(
                                                n.text,
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Text(
                                            "${n.app} · ${n.from}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    HorizontalDivider(
                                        thickness = 1.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { notifMsg = null; refreshNotifs() }) {
                                Text("Refresh")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showNotifs = false }) { Text("Close") }
                        }
                    )
                }
            }

            // --- bottom pill nav (Task 2.3) --------------------------------
            BottomPillNav(selected = selectedTab, onSelect = { selectedTab = it })
        }

        // --- dialogs (outside the pages: they are windows, not content) -------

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
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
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
                                OutlinedButton(
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    onClick = {
                                        try {
                                            val send = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_SUBJECT, "Mastermind enrollment bundle")
                                                putExtra(Intent.EXTRA_TEXT, qr)
                                            }
                                            ctx.startActivity(
                                                Intent.createChooser(send, "Share enrollment bundle")
                                            )
                                        } catch (e: Exception) {
                                            Enroll.toast(ctx, "share failed: ${e.message}")
                                        }
                                    }
                                ) { Text("Share bundle") }
                            }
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
                        OutlinedButton(
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                try {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                                        as ClipboardManager
                                    val clip = cm.primaryClip
                                    val pasted = if (clip != null && clip.itemCount > 0)
                                        clip.getItemAt(0).coerceToText(ctx).toString() else ""
                                    if (pasted.isNotBlank()) {
                                        joinText = pasted.trim()
                                        joinMsg = null
                                    } else {
                                        joinMsg = "clipboard is empty"
                                    }
                                } catch (e: Exception) {
                                    joinMsg = "paste failed: ${e.message}"
                                }
                            }
                        ) { Text("Paste from clipboard") }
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

        // Task 3.8 — AI-agent approval overlay on PANEL. The service queues
        // requests; the oldest is shown here. High risk: 60 s countdown with
        // auto-deny and a second tap to confirm Allow.
        if (selectedTab == NavTab.PANEL) {
            approvals.firstOrNull()?.let { req ->
                ApprovalOverlay(req = req, queued = approvals.size) { decision ->
                    val sent = MastermindService.instance
                        ?.sendApprovalDecision(req.id, decision) == true
                    if (!sent) Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Task 2.0a — PIN prompt for a destructive preset tap. The PIN is
        // verified against the LOCAL stored hash first (wrong PIN never
        // leaves the device); a match rides the cmd_up payload to the hub.
        pinFor?.let { req ->
            AlertDialog(
                onDismissRequest = { pinFor = null },
                title = { Text("PIN required") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "⚠ \"${req.label}\" is a destructive action.",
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
                                val svc = MastermindService.instance
                                val sent = if (req.action != null) {
                                    svc?.sendAction(req.action.id, pinEntry) == true
                                } else {
                                    svc?.sendCmdUp("rig", req.preset?.name ?: "", pinEntry) == true
                                }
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

        // Task 3.0 — action editor (admin only: the ＋ New action button and
        // Edit links are hidden for non-enrollers; the hub enforces the 403).
        actionDraft?.let { draft ->
            val targets = fleet.map { it.optString("id") }
                .filter { it.isNotEmpty() }
                .ifEmpty { listOf("rig", "pixel") }
            ActionEditorDialog(
                draft = draft,
                targets = targets,
                onDismiss = { actionDraft = null },
                onSaved = { actionDraft = null; actionsMsg = null; refreshActions() },
                onSave = { d, done ->
                    Thread {
                        val spec: JSONObject
                        if (d.kind == "shell") {
                            spec = JSONObject()
                                .put("command", d.command)
                                .put("run_mode", d.runMode)
                        } else {
                            val params = try {
                                JSONObject(d.params.ifBlank { "{}" })
                            } catch (e: Exception) {
                                done("params must be valid JSON: ${e.message}")
                                return@Thread
                            }
                            spec = JSONObject().put("type", d.phoneType).put("params", params)
                        }
                        val err = if (d.id == null) {
                            Actions.create(ctx, d.label.trim(), d.kind, d.target, spec, d.destructive)
                        } else {
                            Actions.update(
                                ctx, d.id,
                                JSONObject()
                                    .put("label", d.label.trim())
                                    .put("kind", d.kind)
                                    .put("target", d.target)
                                    .put("spec", spec)
                                    .put("destructive", d.destructive)
                            )
                        }
                        done(err)
                    }.start()
                },
                onDelete = { id, done ->
                    Thread { done(Actions.delete(ctx, id)) }.start()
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

        // Task 2.3 — WG peer removal confirm (danger action, Peers page).
        wgConfirm?.let { p ->
            AlertDialog(
                onDismissRequest = { wgConfirm = null },
                title = { Text("Remove WG peer") },
                text = {
                    Text(
                        "Remove ${p.name} (${p.address ?: "?"}) from WireGuard? " +
                            "The peer stops authenticating; this cannot be undone.",
                        color = MaterialTheme.colorScheme.error
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = { removeWgPeer(p) },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) { Text("Remove") }
                },
                dismissButton = {
                    TextButton(onClick = { wgConfirm = null }) { Text("Cancel") }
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

// --- HOME: connection header + status chip + update banner + Actions -----------

// Task 3.0 — editor draft (null id = new action) and the PIN prompt payload.
private data class ActionDraft(
    val id: String? = null,
    val label: String = "",
    val kind: String = "shell",
    val target: String = "",
    val command: String = "",
    val runMode: String = "supervised",
    val phoneType: String = "ping",
    val params: String = "{}",
    val destructive: Boolean = false,
)

private data class PinRequest(
    val label: String,
    val action: ActionInfo?,
    val preset: PresetInfo?,
)

private val PHONE_CAPS = listOf(
    "ping", "notify", "open_url", "flashlight", "volume", "dnd",
    "clipboard_write", "shizuku",
)

// Admin-only (can_enroll) action editor: label, kind, target picker, shell
// command + run_mode, phone capability + params JSON, destructive toggle,
// plus Delete when editing an existing action.
@Composable
private fun ActionEditorDialog(
    draft: ActionDraft,
    targets: List<String>,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onSave: (ActionDraft, (String?) -> Unit) -> Unit,
    onDelete: (String, (String?) -> Unit) -> Unit,
) {
    var label by remember { mutableStateOf(draft.label) }
    var kind by remember { mutableStateOf(if (draft.kind == "phone") "phone" else "shell") }
    var target by remember {
        mutableStateOf(draft.target.ifBlank { targets.firstOrNull() ?: "rig" })
    }
    var command by remember { mutableStateOf(draft.command) }
    var runMode by remember { mutableStateOf(draft.runMode.ifBlank { "supervised" }) }
    var phoneType by remember { mutableStateOf(draft.phoneType.ifBlank { "ping" }) }
    var params by remember { mutableStateOf(draft.params.ifBlank { "{}" }) }
    var destructive by remember { mutableStateOf(draft.destructive) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val current = {
        ActionDraft(
            id = draft.id, label = label, kind = kind, target = target,
            command = command, runMode = runMode, phoneType = phoneType,
            params = params, destructive = destructive,
        )
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (draft.id == null) "New action" else "Edit action") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = label, onValueChange = { label = it },
                    label = { Text("Label") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Kind", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (k in listOf("shell", "phone")) {
                        FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(k) })
                    }
                }
                Text("Target", style = MaterialTheme.typography.labelMedium)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (t in targets) {
                        FilterChip(selected = target == t, onClick = { target = t }, label = { Text(t) })
                    }
                }
                if (kind == "shell") {
                    OutlinedTextField(
                        value = command, onValueChange = { command = it },
                        label = { Text("Shell command") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Run mode", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (m in listOf("supervised", "detached")) {
                            FilterChip(selected = runMode == m, onClick = { runMode = m }, label = { Text(m) })
                        }
                    }
                } else {
                    Text("Phone capability", style = MaterialTheme.typography.labelMedium)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (c in PHONE_CAPS) {
                            FilterChip(selected = phoneType == c, onClick = { phoneType = c }, label = { Text(c) })
                        }
                    }
                    OutlinedTextField(
                        value = params, onValueChange = { params = it },
                        label = { Text("Params (JSON)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Destructive (PIN required)",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = destructive, onCheckedChange = { destructive = it })
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && label.isNotBlank() && (kind != "shell" || command.isNotBlank()),
                onClick = {
                    busy = true
                    error = null
                    onSave(current()) { err ->
                        busy = false
                        if (err == null) onSaved() else error = err
                    }
                }
            ) { Text("Save") }
        },
        dismissButton = {
            Row {
                if (draft.id != null) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            error = null
                            onDelete(draft.id) { err ->
                                busy = false
                                if (err == null) onSaved() else error = err
                            }
                        },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) { Text("Delete") }
                }
                TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

// --- PANEL: PhoneBox-style widget grid (Task 3.6, v0.19.0) --------------------
// Replaces the old HOME tab. The hub owns the layout (GET /widgets) and every
// payload (GET /widgets/data, 5s cache); this page renders rounded cards in a
// 2-column grid. `wide` cards span both columns; sm/md are half width. Tap
// targets: fleet→PEERS, clip→CLIPS, notifications→sheet, media→transport.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PanelPage(
    ctx: Context,
    deviceId: String,
    status: String,
    conn: ConnState,
    battery: Int?,
    update: UpdateChecker.UpdateInfo?,
    actions: List<ActionInfo>,
    upResult: String?,
    actionsMsg: String?,
    canEnroll: Boolean,
    widgets: List<Widgets.Widget>?,
    widgetData: JSONObject?,
    widgetsMsg: String?,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onOpenNotifs: () -> Unit,
    onEditPanel: () -> Unit,
    onRunAction: (ActionInfo) -> Unit,
    onNewAction: () -> Unit,
    onEditAction: (ActionInfo) -> Unit,
    onOpenPeers: () -> Unit,
    onOpenClips: () -> Unit,
    onMediaCmd: (String, String) -> Unit,
) {
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize()
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                PanelHero(deviceId, conn, battery, canEnroll, onOpenNotifs, onEditPanel)
            }
            update?.let { info ->
                item(key = "update", span = { GridItemSpan(maxLineSpan) }) {
                    UpdateBanner(info)
                }
            }
            widgetsMsg?.let { msg ->
                item(key = "wmsg", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            val list = widgets
            when {
                list == null -> item(key = "loading", span = { GridItemSpan(maxLineSpan) }) {
                    LoadingRow("loading panel…")
                }
                list.none { it.enabled } -> item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    EmptyRow("No widgets — ⋮ → Edit panel to add some.")
                }
                else -> items(
                    items = list.filter { it.enabled },
                    key = { it.id },
                    span = { w -> GridItemSpan(if (w.size == "wide") maxLineSpan else 1) }
                ) { w ->
                    WidgetBody(
                        w = w,
                        payload = widgetData?.opt(w.id),
                        deviceId = deviceId,
                        conn = conn,
                        status = status,
                        actions = actions,
                        upResult = upResult,
                        actionsMsg = actionsMsg,
                        canEnroll = canEnroll,
                        onRunAction = onRunAction,
                        onNewAction = onNewAction,
                        onEditAction = onEditAction,
                        onOpenPeers = onOpenPeers,
                        onOpenClips = onOpenClips,
                        onOpenNotifs = onOpenNotifs,
                        onMediaCmd = onMediaCmd
                    )
                }
            }
        }
    }
}

@Composable
private fun PanelHero(
    deviceId: String,
    conn: ConnState,
    battery: Int?,
    canEnroll: Boolean,
    onOpenNotifs: () -> Unit,
    onEditPanel: () -> Unit,
) {
    // v0.20.0 PhoneBox hero: status line (green dot · device · battery %),
    // giant thin clock with small superscript seconds, date under it.
    var now by remember { mutableStateOf(java.time.LocalDateTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = java.time.LocalDateTime.now()
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusDot(
                color = when (conn) {
                    ConnState.ONLINE -> Pb.Green
                    ConnState.CONNECTING -> Pb.Pink
                    ConnState.RECONNECTING -> Pb.Amber
                    ConnState.STOPPED -> Pb.Muted
                },
                pulsing = conn == ConnState.CONNECTING || conn == ConnState.RECONNECTING
            )
            Text(
                deviceId.ifBlank { "not set" },
                style = MaterialTheme.typography.bodySmall,
                color = Pb.Text,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (battery != null) {
                Text(
                    "▭ ${battery}%",
                    fontSize = 12.sp,
                    color = Pb.Muted
                )
            }
            Text(
                "🔔",
                fontSize = 15.sp,
                modifier = Modifier.clickable(onClick = onOpenNotifs).padding(2.dp)
            )
            if (canEnroll) {
                Text(
                    "⋮",
                    fontSize = 18.sp,
                    color = Pb.Muted,
                    modifier = Modifier.clickable(onClick = onEditPanel).padding(2.dp)
                )
            }
        }
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                String.format(Locale.US, "%02d:%02d", now.hour, now.minute),
                fontSize = 64.sp,
                fontWeight = FontWeight.Thin,
                color = Pb.Text,
                letterSpacing = (-2).sp,
                lineHeight = 64.sp
            )
            Text(
                String.format(Locale.US, "%02d", now.second),
                fontSize = 18.sp,
                fontWeight = FontWeight.Light,
                color = Pb.Pink,
                modifier = Modifier.padding(bottom = 12.dp)
            )
        }
        Text(
            now.format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.US)),
            style = MaterialTheme.typography.bodySmall,
            color = Pb.Muted
        )
    }
}

@Composable
private fun UpdateBanner(info: UpdateChecker.UpdateInfo) {
    val ctx = LocalContext.current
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

// One widget card: rounded, compact, uppercase muted title + big value + sub.
@Composable
private fun WidgetCard(
    w: Widgets.Widget,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val base = Modifier.fillMaxWidth().heightIn(min = 104.dp)
    Card(
        modifier = if (onClick != null) base.clickable(onClick = onClick) else base,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, Pb.Border),
        colors = CardDefaults.cardColors(
            containerColor = Pb.Card,
            contentColor = Pb.Text
        )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Eyebrow(w.title)
            content()
        }
    }
}

private fun widgetObj(p: Any?): JSONObject? = p as? JSONObject
private fun widgetArr(p: Any?): JSONArray? = p as? JSONArray
private fun widgetStr(o: JSONObject?, key: String, fallback: String = "—"): String {
    val s = o?.optString(key) ?: ""
    return if (s.isBlank() || s == "null") fallback else s
}
private fun fmtUptime(s: Int): String {
    val d = s / 86400
    val h = (s % 86400) / 3600
    val m = (s % 3600) / 60
    return when {
        d > 0 -> "${d}d ${h}h"
        h > 0 -> "${h}h ${m}m"
        else -> "${m}m"
    }
}
private fun fmtPct(v: Double): String =
    if (v == Math.floor(v)) "${v.toInt()}%" else String.format(Locale.US, "%.1f%%", v)

@Composable
private fun WidgetBody(
    w: Widgets.Widget,
    payload: Any?,
    deviceId: String,
    conn: ConnState,
    status: String,
    actions: List<ActionInfo>,
    upResult: String?,
    actionsMsg: String?,
    canEnroll: Boolean,
    onRunAction: (ActionInfo) -> Unit,
    onNewAction: () -> Unit,
    onEditAction: (ActionInfo) -> Unit,
    onOpenPeers: () -> Unit,
    onOpenClips: () -> Unit,
    onOpenNotifs: () -> Unit,
    onMediaCmd: (String, String) -> Unit,
) {
    when (w.type) {
        "connection" -> {
            val o = widgetObj(payload)
            val online = o?.optBoolean("online", false) ?: (conn == ConnState.ONLINE)
            WidgetCard(w) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusDot(color = if (online) Pb.Green else Pb.Muted, pulsing = false)
                    Text(
                        if (online) "ONLINE" else "OFFLINE",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (online) Pb.Text else Pb.Muted
                    )
                }
                val dev = widgetStr(o, "device", deviceId.ifBlank { "not set" })
                val app = widgetStr(o, "app_version", "—")
                Text(
                    "$dev · v$app",
                    style = MaterialTheme.typography.bodySmall,
                    color = Pb.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    widgetStr(o, "hub", "mind.kranium.me"),
                    style = MaterialTheme.typography.labelSmall,
                    color = Pb.Muted
                )
            }
        }

        "actions" -> WidgetCard(w) {
            if (actions.isEmpty()) {
                Text(
                    "No actions yet",
                    style = MaterialTheme.typography.bodySmall,
                    color = Pb.Muted
                )
            }
            for (a in actions) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // v0.20.0: pill buttons — dark track, white label; destructive
                    // gets a pink tint instead of the old outline.
                    Button(
                        onClick = { onRunAction(a) },
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = if (a.destructive) ButtonDefaults.buttonColors(
                            containerColor = Pb.Pink.copy(alpha = 0.18f),
                            contentColor = Pb.Pink
                        ) else ButtonDefaults.buttonColors(
                            containerColor = Pb.Track,
                            contentColor = Pb.Text
                        )
                    ) {
                        Text(
                            (if (a.destructive) "⚠ " else "") + a.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (canEnroll) {
                        TextButton(
                            onClick = { onEditAction(a) },
                            contentPadding = PaddingValues(4.dp),
                            modifier = Modifier.heightIn(min = 40.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = Pb.Muted)
                        ) { Text("✎") }
                    }
                }
            }
            if (canEnroll) {
                TextButton(
                    onClick = onNewAction,
                    modifier = Modifier.heightIn(min = 40.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = Pb.Pink)
                ) { Text("＋ New action") }
            }
            actionsMsg?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            upResult?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = Pb.Muted,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        "fleet" -> {
            val arr = widgetArr(payload)
            WidgetCard(w, onClick = onOpenPeers) {
                if (arr == null) {
                    Text("—", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "fleet unavailable",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    var online = 0
                    for (i in 0 until arr.length()) {
                        if (arr.optJSONObject(i)?.optBoolean("online") == true) online++
                    }
                    Text(
                        "$online/${arr.length()} ONLINE",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Pb.Text
                    )
                    for (i in 0 until minOf(arr.length(), 3)) {
                        val d = arr.optJSONObject(i) ?: continue
                        val on = d.optBoolean("online")
                        val id = d.optString("id")
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            LetterAvatar(id)
                            Column(Modifier.weight(1f)) {
                                Text(
                                    id,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Pb.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    if (on) "online" else "offline",
                                    fontSize = 10.sp,
                                    color = if (on) Pb.Green else Pb.Muted
                                )
                            }
                            val bat = if (d.has("battery")) "${d.optInt("battery")}%" else ""
                            if (bat.isNotBlank()) {
                                Text(
                                    bat,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Pb.Text
                                )
                            }
                        }
                    }
                    if (arr.length() > 3) {
                        Text(
                            "+${arr.length() - 3} more",
                            style = MaterialTheme.typography.labelSmall,
                            color = Pb.Muted
                        )
                    }
                }
            }
        }

        "system" -> {
            // v0.20.0: the system card becomes PhoneBox's MEMORY card — uptime
            // centered in the header, then RAM / SWAP? / DISK rows with
            // right-aligned values and thin colored bars.
            val o = widgetObj(payload)
            val mem = o?.optDouble("mem_used_pct", -1.0)?.takeIf { it >= 0 }
            val disk = o?.optDouble("disk_used_pct", -1.0)?.takeIf { it >= 0 }
            val swap = o?.optDouble("swap_used_pct", -1.0)?.takeIf { it >= 0 }
            val up = o?.optInt("uptime_s", -1)?.takeIf { it >= 0 }
            WidgetCard(w) {
                if (o == null) {
                    Text("—", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "rig telemetry unavailable",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Eyebrow("MEMORY")
                        Text(
                            up?.let { "up ${fmtUptime(it)}" } ?: "",
                            fontSize = 11.sp,
                            color = Pb.Muted,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f)
                        )
                        // keeps the uptime visually centered against the eyebrow
                        Box(Modifier.size(width = 44.dp, height = 1.dp))
                    }
                    if (mem != null) {
                        MetricRow("RAM", fmtPct(mem), (mem / 100.0).toFloat(), Pb.Lavender)
                    }
                    if (swap != null) {
                        MetricRow("SWAP", fmtPct(swap), (swap / 100.0).toFloat(), Pb.Pink)
                    }
                    if (disk != null) {
                        MetricRow("DISK", fmtPct(disk), (disk / 100.0).toFloat(), Pb.Blue)
                    }
                }
            }
        }

        "pm2" -> {
            val o = widgetObj(payload)
            WidgetCard(w) {
                if (o == null) {
                    Text("—", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "pm2 unavailable",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    Text(
                        "${o.optInt("online")}/${o.optInt("total")} UP",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Pb.Text
                    )
                    val names = o.optJSONArray("names")
                    val preview = ArrayList<String>()
                    if (names != null) {
                        for (i in 0 until minOf(names.length(), 3)) preview.add(names.optString(i))
                    }
                    val more = if (names != null && names.length() > 3) " +${names.length() - 3}" else ""
                    Text(
                        preview.joinToString(", ") + more,
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    PillBar(
                        if (o.optInt("total") > 0) o.optInt("online") / o.optInt("total").toFloat() else 0f,
                        Pb.Green
                    )
                }
            }
        }

        "docker" -> {
            val o = widgetObj(payload)
            WidgetCard(w) {
                if (o == null) {
                    Text("—", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "docker unavailable",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    Text(
                        "${o.optInt("running")}/${o.optInt("total")}",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Pb.Text
                    )
                    Text(
                        "containers running",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                    PillBar(
                        if (o.optInt("total") > 0) o.optInt("running") / o.optInt("total").toFloat() else 0f,
                        Pb.Teal
                    )
                }
            }
        }

        "media" -> {
            val arr = widgetArr(payload)
            WidgetCard(w) {
                if (arr == null || arr.length() == 0) {
                    Text(
                        "Nothing playing",
                        style = MaterialTheme.typography.titleMedium,
                        color = Pb.Text
                    )
                    Text(
                        "no device reports media",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    val m = arr.optJSONObject(0)
                    val playing = m?.optBoolean("playing") == true
                    val dev = m?.optString("device") ?: ""
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // rounded-square album-art placeholder with a music note
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Pb.Track),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("♪", fontSize = 26.sp, color = Pb.Pink)
                        }
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                widgetStr(m, "title", "—"),
                                style = MaterialTheme.typography.titleMedium,
                                color = Pb.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                listOfNotNull(
                                    widgetStr(m, "artist", "").takeIf { it.isNotBlank() },
                                    widgetStr(m, "app", "").takeIf { it.isNotBlank() },
                                    dev.takeIf { it.isNotBlank() }
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = Pb.Muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        // big white circular play/pause button
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                                .clickable { onMediaCmd(dev, if (playing) "pause" else "play") },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (playing) "⏸" else "▶",
                                fontSize = 20.sp,
                                color = Pb.Bg
                            )
                        }
                    }
                    // seek bar (no position from the hub — a static thin track)
                    PillBar(0.0f, Pb.Pink)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "⏮",
                            fontSize = 20.sp,
                            color = Pb.Text,
                            modifier = Modifier.clickable { onMediaCmd(dev, "prev") }.padding(8.dp)
                        )
                        Text(
                            "⏭",
                            fontSize = 20.sp,
                            color = Pb.Text,
                            modifier = Modifier.clickable { onMediaCmd(dev, "next") }.padding(8.dp)
                        )
                    }
                    if (arr.length() > 1) {
                        Text(
                            "+${arr.length() - 1} more devices",
                            style = MaterialTheme.typography.labelSmall,
                            color = Pb.Muted
                        )
                    }
                }
            }
        }

        "clip" -> {
            val o = widgetObj(payload)
            WidgetCard(w, onClick = onOpenClips) {
                if (o == null) {
                    Text(
                        "No clips yet",
                        style = MaterialTheme.typography.titleMedium,
                        color = Pb.Text
                    )
                    Text(
                        "the fleet pushes them as devices copy",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    val hasImage = o.optBoolean("has_image")
                    val text = o.optString("text")
                    Text(
                        text.ifBlank { if (hasImage) "🖼 image" else "—" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = Pb.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        (if (o.optBoolean("pinned")) "📌 " else "") +
                            "${widgetStr(o, "from", "?")} · ${relativeAge(widgetStr(o, "ts", ""))}" +
                            (if (hasImage) " · image" else ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = Pb.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        "notifications" -> {
            val arr = widgetArr(payload)
            WidgetCard(w, onClick = onOpenNotifs) {
                if (arr == null || arr.length() == 0) {
                    Text(
                        "No notifications",
                        style = MaterialTheme.typography.titleMedium,
                        color = Pb.Text
                    )
                    Text(
                        "mirrored notifications land here",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    for (i in 0 until minOf(arr.length(), 3)) {
                        val n = arr.optJSONObject(i) ?: continue
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            LetterAvatar(widgetStr(n, "app", "?"), 24.dp)
                            Column(Modifier.weight(1f)) {
                                Text(
                                    widgetStr(n, "title", widgetStr(n, "app", "notification")),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Pb.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${widgetStr(n, "app", "?")} · ${widgetStr(n, "from", "?")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Pb.Muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    if (arr.length() > 3) {
                        Text(
                            "+${arr.length() - 3} more",
                            style = MaterialTheme.typography.labelSmall,
                            color = Pb.Muted
                        )
                    }
                }
            }
        }

        "processes" -> {
            // v0.20.0: 2-column process tiles with a client-side CPU | RAM
            // segmented toggle that re-sorts the list.
            val o = widgetObj(payload)
            val arr = o?.optJSONArray("items")
            var sortMem by rememberSaveable(w.id) { mutableStateOf(false) }
            WidgetCard(w) {
                if (arr == null || arr.length() == 0) {
                    Text("—", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "ps unavailable",
                        style = MaterialTheme.typography.bodySmall,
                        color = Pb.Muted
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "${arr.length()} PROCS",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Pb.Text,
                            modifier = Modifier.weight(1f)
                        )
                        SegmentedToggle("CPU", "RAM", !sortMem) { left -> sortMem = !left }
                    }
                    val list = ArrayList<JSONObject>()
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
                    val sorted = if (sortMem) list.sortedByDescending { it.optDouble("mem_mb", 0.0) }
                    else list.sortedByDescending { it.optDouble("cpu", 0.0) }
                    val maxCpu = (list.maxOfOrNull { it.optDouble("cpu", 0.0) } ?: 1.0).coerceAtLeast(0.01)
                    val maxMem = (list.maxOfOrNull { it.optDouble("mem_mb", 0.0) } ?: 1.0).coerceAtLeast(0.01)
                    for (pair in sorted.chunked(2)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            for (p in pair) {
                                val cpu = p.optDouble("cpu", 0.0)
                                val mem = p.optDouble("mem_mb", 0.0)
                                val cnt = p.optInt("count", 1)
                                val name = p.optString("name", "?")
                                val frac = (if (sortMem) mem / maxMem else cpu / maxCpu).toFloat()
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Pb.Bg)
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        LetterAvatar(name, 24.dp)
                                        Text(
                                            name,
                                            fontSize = 12.sp,
                                            color = Pb.Text,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.Bottom) {
                                        Text(
                                            if (cnt > 1) "×$cnt" else "",
                                            fontSize = 11.sp,
                                            color = Pb.Muted,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Column(horizontalAlignment = Alignment.End) {
                                            Text(
                                                if (sortMem) String.format(Locale.US, "%.0fM", mem)
                                                else String.format(Locale.US, "%.1f%%", cpu),
                                                fontSize = 16.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Pb.Text
                                            )
                                            Text(
                                                String.format(Locale.US, "%.0f MB", mem),
                                                fontSize = 10.sp,
                                                color = Pb.Muted
                                            )
                                        }
                                    }
                                    PillBar(frac, Pb.Pink)
                                }
                            }
                            if (pair.size == 1) Box(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        "clock" -> WidgetCard(w) {
            // v0.20.0: client-rendered local clock (no hub data), ticked 30s.
            var now by remember { mutableStateOf(java.time.LocalDateTime.now()) }
            LaunchedEffect(Unit) {
                while (true) {
                    delay(30_000)
                    now = java.time.LocalDateTime.now()
                }
            }
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    String.format(Locale.US, "%02d:%02d", now.hour, now.minute),
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Thin,
                    color = Pb.Text,
                    letterSpacing = (-1).sp,
                    lineHeight = 40.sp
                )
                Text(
                    String.format(Locale.US, "%02d", now.second),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Light,
                    color = Pb.Pink,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
            Text(
                now.format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.US)),
                style = MaterialTheme.typography.bodySmall,
                color = Pb.Muted
            )
        }

        else -> WidgetCard(w) {
            Text("Unknown widget", style = MaterialTheme.typography.bodySmall, color = Pb.Muted)
        }
    }
}

// --- widget manager (admin only): reorder, toggle, remove, add from catalog ---
// --- Task 3.8: AI-agent approval overlay -------------------------------------
// Shown over PANEL while an agent request is pending. Low risk: Allow / Deny /
// Always allow. High risk: red banner + 60 s countdown (auto-deny at 0) and
// Allow needs a second tap ("Confirm"). Multiple requests queue in the service.
@Composable
private fun ApprovalOverlay(
    req: ApprovalReq,
    queued: Int,
    onDecide: (String) -> Unit,
) {
    val high = req.risk == "high"
    var armed by remember(req.id) { mutableStateOf(false) }
    var remaining by remember(req.id) { mutableStateOf(60) }
    LaunchedEffect(req.id) {
        if (!high) return@LaunchedEffect
        while (remaining > 0) {
            delay(1000)
            remaining -= 1
        }
        onDecide("deny") // countdown expired — fail closed
    }
    Box(
        modifier = Modifier.fillMaxSize().background(Color(0xCC000000)).padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    if (queued > 1) "AI APPROVAL · ${queued - 1} QUEUED" else "AI APPROVAL",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    fontStyle = FontStyle.Italic
                )
                if (high) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "HIGH RISK — auto-deny in ${remaining}s",
                            modifier = Modifier.padding(10.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Text(req.project, style = MaterialTheme.typography.titleMedium)
                Text(req.tool, style = MaterialTheme.typography.titleSmall)
                if (req.detail.isNotBlank()) {
                    Text(
                        req.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())
                    )
                }
                Text(
                    "${req.source} · awaiting your decision",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { onDecide("deny") },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text("Deny") }
                    Button(
                        onClick = {
                            if (high && !armed) armed = true else onDecide("allow")
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text(if (high && armed) "Confirm" else "Allow") }
                }
                if (high) {
                    Text(
                        if (armed) "Tap Confirm to allow this high-risk action."
                        else "High-risk Allow requires a second tap.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = { onDecide("always") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text("Always allow") }
            }
        }
    }
}

@Composable
private fun PanelEditorOverlay(
    widgets: List<Widgets.Widget>?,
    types: List<Widgets.Type>,
    msg: String?,
    onBack: () -> Unit,
    onMove: (Widgets.Widget, Int) -> Unit,
    onToggle: (Widgets.Widget) -> Unit,
    onRemove: (Widgets.Widget) -> Unit,
    onAdd: (String) -> Unit,
) {
    // Task 3.8: filter the add-widget catalog by name/description/requires.
    var filter by remember { mutableStateOf("") }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onBack) { Text("◂ Back") }
                Text(
                    "Edit panel",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
            }
            msg?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item(key = "hdr-widgets") { SectionHeader("Widgets") }
                val list = widgets
                when {
                    list == null -> item(key = "w-loading") { LoadingRow("loading…") }
                    list.isEmpty() -> item(key = "w-empty") { EmptyRow("No widgets yet.") }
                    else -> for (w in list) {
                        item(key = "w-${w.id}") {
                            SectionCard {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            w.title,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${w.type} · ${w.size} · ${if (w.enabled) "on" else "off"}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(
                                        onClick = { onMove(w, -1) },
                                        contentPadding = PaddingValues(4.dp),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) { Text("↑") }
                                    TextButton(
                                        onClick = { onMove(w, 1) },
                                        contentPadding = PaddingValues(4.dp),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) { Text("↓") }
                                    TextButton(
                                        onClick = { onToggle(w) },
                                        contentPadding = PaddingValues(4.dp),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) { Text(if (w.enabled) "Off" else "On") }
                                    TextButton(
                                        onClick = { onRemove(w) },
                                        contentPadding = PaddingValues(4.dp),
                                        modifier = Modifier.heightIn(min = 40.dp),
                                        colors = ButtonDefaults.textButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error
                                        )
                                    ) { Text("✕") }
                                }
                            }
                        }
                    }
                }
                item(key = "hdr-add") { SectionHeader("Add widget") }
                item(key = "add-filter") {
                    OutlinedTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        label = { Text("Filter widgets") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val q = filter.trim().lowercase()
                val shown = if (q.isEmpty()) types else types.filter { t ->
                    t.name.lowercase().contains(q) || t.type.lowercase().contains(q) ||
                        t.description.lowercase().contains(q) ||
                        t.requires.lowercase().contains(q)
                }
                if (shown.isEmpty()) {
                    item(key = "t-none") { EmptyRow("No widget matches \"${filter.trim()}\".") }
                }
                for (t in shown) {
                    item(key = "t-${t.type}") {
                        SectionCard {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(t.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        t.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (t.requires.isNotBlank()) {
                                        Text(
                                            t.requires,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { onAdd(t.type) },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("＋ Add") }
                            }
                        }
                    }
                }
            }
        }
    }
}

// --- PEERS: fleet device list + WG peer management ------------------------------
@Composable
private fun PeersPage(
    fleet: List<JSONObject>,
    connected: Boolean,
    canEnroll: Boolean?,
    wgPeers: List<Wg.Peer>?,
    wgMsg: String?,
    onRefreshWg: () -> Unit,
    onConfirmRemove: (Wg.Peer) -> Unit,
    onControl: (String) -> Unit,
    onView: (String) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Fleet — the /devices snapshot.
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
                        val ver = if (d.has("app_version") && !d.isNull("app_version"))
                            d.optString("app_version") else null
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusDot(
                                color = if (online) StateOnline else StateStopped,
                                pulsing = false
                            )
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(0.dp)
                            ) {
                                Text(
                                    d.optString("id"),
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                // Task 2.3: app_version is first-class now.
                                if (ver != null) {
                                    Text(
                                        "v$ver",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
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
                            // Task 3.3 (v1.10): devices advertising `screen`
                            // offer a live view (viewing works even without an
                            // input backend — touch control then stays off).
                            // v0.18.0 (Task 3.5): Android MediaProjection
                            // sources advertise `screen_src` — same View entry.
                            if (online && (deviceHasCap(d, "screen") || deviceHasCap(d, "screen_src"))) {
                                TextButton(
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    onClick = { onView(d.optString("id")) }
                                ) { Text("View") }
                            }
                            // Task 3.2 (v1.9): only devices advertising `input`
                            // (desktop touchpad) offer the relative Control
                            // screen; must be online. Phone sinks (input_sink)
                            // are driven from the viewer's absolute touch.
                            if (online && deviceHasCap(d, "input")) {
                                TextButton(
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    onClick = { onControl(d.optString("id")) }
                                ) { Text("Control") }
                            }
                        }
                    }
                }
            }
        }

        // WG peer management (can_enroll gated, Task 2.3).
        item(key = "wg") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("WireGuard peers")
                SectionCard {
                    when {
                        canEnroll == null -> LoadingRow("checking trust…")
                        canEnroll == false -> EmptyRow(
                            "No enrollment authority — peer management needs can_enroll."
                        )
                        else -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "wg-easy peers (tunnel only)",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = onRefreshWg) { Text("Refresh") }
                            }
                            wgMsg?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            val peers = wgPeers
                            when {
                                peers == null -> LoadingRow("loading peers…")
                                peers.isEmpty() -> EmptyRow("No WireGuard peers.")
                                else -> for (p in peers) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                                            Text(
                                                p.name,
                                                style = MaterialTheme.typography.bodyLarge,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                "${p.address ?: "?"} · handshake ${relativeAge(p.lastHandshake)}" +
                                                    if (p.enabled) "" else " · disabled",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        if (p.removable) {
                                            // Danger-styled, confirm dialog gates it.
                                            TextButton(
                                                modifier = Modifier.heightIn(min = 48.dp),
                                                onClick = { onConfirmRemove(p) },
                                                colors = ButtonDefaults.textButtonColors(
                                                    contentColor = MaterialTheme.colorScheme.error
                                                )
                                            ) { Text("Remove") }
                                        } else {
                                            Text(
                                                "in use",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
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

// Task 3.2 (v1.9): capabilities arrive as a JSON array on each /devices row.
private fun deviceHasCap(d: JSONObject, cap: String): Boolean {
    val arr = d.optJSONArray("capabilities") ?: return false
    for (i in 0 until arr.length()) if (arr.optString(i) == cap) return true
    return false
}

// --- Task 3.2 (v1.9): remote input — phone as touchpad + keyboard -------------
// Drag = relative move, tap = left click, two-finger tap = right click,
// two-finger vertical drag = scroll. Buttons/text/keys map to the v1.9
// `input` frame kinds; the hub relays them to the target desktop.
@Composable
private fun ControlPage(
    target: String,
    online: Boolean,
    send: (JSONObject) -> Unit,
    onBack: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var ctrl by remember { mutableStateOf(false) }
    var alt by remember { mutableStateOf(false) }
    var shift by remember { mutableStateOf(false) }
    val mods: List<String> = buildList {
        if (ctrl) add("ctrl")
        if (alt) add("alt")
        if (shift) add("shift")
    }
    val modsKey = mods.joinToString(",")
    val haptics = LocalHapticFeedback.current
    val buzz = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }

    fun sendKind(kind: String, build: JSONObject.() -> Unit) {
        if (!online) return
        val f = JSONObject().put("kind", kind)
        f.build()
        send(f)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "ctrl-head") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = onBack
                ) { Text("← Back") }
                Column(Modifier.weight(1f)) {
                    Text(target, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (online) "online · remote input" else "target offline",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (online) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        if (!online) {
            item(key = "ctrl-offline") {
                SectionCard {
                    EmptyRow("Target offline — controls are disabled until the desktop reconnects.")
                }
            }
        }

        item(key = "ctrl-touchpad") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("Touchpad")
                SectionCard {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(280.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (online) 0.55f else 0.2f)
                            )
                            .pointerInput(online, modsKey) {
                                if (!online) return@pointerInput
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val downAt = android.os.SystemClock.uptimeMillis()
                                    var lastCentroid = down.position
                                    var moved = 0f
                                    var maxPointers = 1
                                    var twoFinger = false
                                    var scrollAcc = 0f
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pressed = event.changes.filter { it.pressed }
                                        if (pressed.isEmpty()) break
                                        if (pressed.size > maxPointers) maxPointers = pressed.size
                                        var sum = Offset.Zero
                                        for (p in pressed) sum += p.position
                                        val centroid = sum / pressed.size.toFloat()
                                        val d = centroid - lastCentroid
                                        lastCentroid = centroid
                                        moved += abs(d.x) + abs(d.y)
                                        if (maxPointers >= 2) {
                                            twoFinger = true
                                            scrollAcc += d.y
                                            val step = 28f
                                            while (abs(scrollAcc) >= step) {
                                                val dir = if (scrollAcc > 0) 1 else -1
                                                send(JSONObject().put("kind", "scroll").put("dy", dir))
                                                scrollAcc -= dir * step
                                            }
                                        } else if (!twoFinger) {
                                            val dx = d.x.roundToInt()
                                            val dy = d.y.roundToInt()
                                            if (dx != 0 || dy != 0) {
                                                send(JSONObject().put("kind", "move").put("dx", dx).put("dy", dy))
                                            }
                                        }
                                        pressed.forEach { it.consume() }
                                    }
                                    val dur = android.os.SystemClock.uptimeMillis() - downAt
                                    if (moved < 24f && dur < 400) {
                                        send(
                                            JSONObject().put("kind", "click")
                                                .put("button", if (twoFinger) 2 else 1)
                                        )
                                        buzz()
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "drag = move · tap = left click\ntwo-finger tap = right click · two-finger drag = scroll",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        item(key = "ctrl-buttons") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("Mouse buttons")
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            enabled = online,
                            onClick = { sendKind("click") { put("button", 1) } }
                        ) { Text("Left") }
                        OutlinedButton(
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            enabled = online,
                            onClick = { sendKind("click") { put("button", 3) } }
                        ) { Text("Middle") }
                        OutlinedButton(
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            enabled = online,
                            onClick = { sendKind("click") { put("button", 2) } }
                        ) { Text("Right") }
                    }
                }
            }
        }

        item(key = "ctrl-text") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("Text")
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            modifier = Modifier.weight(1f),
                            value = text,
                            onValueChange = { text = it },
                            singleLine = true,
                            enabled = online,
                            placeholder = { Text("type on the desktop…") }
                        )
                        Button(
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = online && text.isNotEmpty(),
                            onClick = {
                                val t = text
                                text = ""
                                sendKind("text") { put("text", t.take(1024)) }
                            }
                        ) { Text("Send") }
                    }
                }
            }
        }

        item(key = "ctrl-keys") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("Keys")
                SectionCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                selected = ctrl, enabled = online,
                                onClick = { ctrl = !ctrl }, label = { Text("Ctrl") }
                            )
                            FilterChip(
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                selected = alt, enabled = online,
                                onClick = { alt = !alt }, label = { Text("Alt") }
                            )
                            FilterChip(
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                selected = shift, enabled = online,
                                onClick = { shift = !shift }, label = { Text("Shift") }
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for ((label, key) in listOf(
                                "Esc" to "Escape", "Tab" to "Tab", "Enter" to "Return", "Bksp" to "BackSpace"
                            )) {
                                OutlinedButton(
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    enabled = online,
                                    onClick = {
                                        sendKind("key") {
                                            put("key", key)
                                            if (mods.isNotEmpty()) put("mods", org.json.JSONArray(mods))
                                        }
                                    }
                                ) { Text(label, maxLines = 1) }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for ((label, key) in listOf(
                                "←" to "Left", "↑" to "Up", "↓" to "Down", "→" to "Right"
                            )) {
                                OutlinedButton(
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    enabled = online,
                                    onClick = {
                                        sendKind("key") {
                                            put("key", key)
                                            if (mods.isNotEmpty()) put("mods", org.json.JSONArray(mods))
                                        }
                                    }
                                ) { Text(label, maxLines = 1) }
                            }
                        }
                    }
                }
            }
        }
    }
}

// --- Task 3.3 (v1.10): fullscreen screen viewer (view + touch control) ---------
// Subscribes on open (screen_sub) and renders the newest screen_frame in a
// fullscreen, black, aspect-fitted surface; leaving sends screen_unsub and the
// hub turns the target's capture off (when the last subscriber leaves).
// Touch is translated through sendInput — only when the target advertises a
// control backend; without it the viewer is view-only. v0.18.0 (Task 3.5):
// desktop `screen` targets keep the RELATIVE frames (drag = move, tap = left
// click, two-finger vertical drag = scroll); `screen_src` phone targets get
// ABSOLUTE tap/longpress/swipe mapped to the frame + a Back/Home/Recents row.
@Composable
private fun ScreenViewerPage(
    target: String,
    online: Boolean,
    hasInput: Boolean,
    absolute: Boolean,
    send: (JSONObject) -> Unit,
    onBack: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val buzz = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    var lastSeq by remember { mutableStateOf(-1L) }
    var status by remember { mutableStateOf("waiting for frames…") }
    // v0.18.0 (Task 3.5): absolute touch needs the frame's real pixel size and
    // the on-screen size of the fitted image box.
    var frameW by remember { mutableStateOf(0) }
    var frameH by remember { mutableStateOf(0) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val control = online && hasInput

    // Subscribe while this page is composed; leaving (button, system Back or
    // tab switch) unsubscribes.
    DisposableEffect(target) {
        MastermindService.instance?.sendScreenSub(target)
        onDispose { MastermindService.instance?.sendScreenUnsub(target) }
    }
    // System Back exits the viewer (and the DisposableEffect sends screen_unsub).
    BackHandler(enabled = true) { onBack() }

    // Poll the service's newest frame; decode JPEG off the main thread.
    LaunchedEffect(target) {
        while (true) {
            val f = MastermindService.lastScreenFrame
            if (f != null && f.seq != lastSeq && f.from == target) {
                lastSeq = f.seq
                val bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    decodeJpeg(f.jpeg)
                }
                if (bmp != null) {
                    frame = bmp
                    frameW = f.w
                    frameH = f.h
                    status = "${f.w}×${f.h}"
                } else {
                    status = "undecodable frame"
                }
            }
            delay(80)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { viewSize = it }
            .pointerInput(target, control, absolute) {
                if (!control) return@pointerInput
                if (absolute) {
                    // v0.18.0 (Task 3.5): ABSOLUTE mapping for phone sources —
                    // view point → frame w/h coords (ContentScale.Fit box).
                    // short press = tap, ≥450 ms = longpress, drag = swipe.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downAt = android.os.SystemClock.uptimeMillis()
                        var last = down.position
                        var moved = 0f
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            val p = pressed.first().position
                            moved += abs(p.x - last.x) + abs(p.y - last.y)
                            last = p
                            pressed.forEach { it.consume() }
                        }
                        val dur = android.os.SystemClock.uptimeMillis() - downAt
                        val fw = frameW
                        val fh = frameH
                        val vw = viewSize.width
                        val vh = viewSize.height
                        if (fw <= 0 || fh <= 0 || vw <= 0 || vh <= 0) return@awaitEachGesture
                        val scale = minOf(vw.toFloat() / fw, vh.toFloat() / fh)
                        val offX = (vw - fw * scale) / 2f
                        val offY = (vh - fh * scale) / 2f
                        fun mapX(x: Float) = ((x - offX) / scale).roundToInt().coerceIn(0, fw - 1)
                        fun mapY(y: Float) = ((y - offY) / scale).roundToInt().coerceIn(0, fh - 1)
                        if (moved < 24f) {
                            val x = mapX(down.position.x)
                            val y = mapY(down.position.y)
                            val kind = if (dur >= 450) "longpress" else "tap"
                            send(JSONObject().put("kind", kind).put("x", x).put("y", y))
                            buzz()
                        } else {
                            val x1 = mapX(down.position.x)
                            val y1 = mapY(down.position.y)
                            val x2 = mapX(last.x)
                            val y2 = mapY(last.y)
                            val ms = dur.coerceIn(80L, 5000L).toInt()
                            send(
                                JSONObject().put("kind", "swipe")
                                    .put("x1", x1).put("y1", y1)
                                    .put("x2", x2).put("y2", y2).put("ms", ms)
                            )
                        }
                    }
                } else {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downAt = android.os.SystemClock.uptimeMillis()
                    var lastCentroid = down.position
                    var moved = 0f
                    var maxPointers = 1
                    var twoFinger = false
                    var scrollAcc = 0f
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size > maxPointers) maxPointers = pressed.size
                        var sum = Offset.Zero
                        for (p in pressed) sum += p.position
                        val centroid = sum / pressed.size.toFloat()
                        val d = centroid - lastCentroid
                        lastCentroid = centroid
                        moved += abs(d.x) + abs(d.y)
                        if (maxPointers >= 2) {
                            twoFinger = true
                            scrollAcc += d.y
                            val step = 28f
                            while (abs(scrollAcc) >= step) {
                                val dir = if (scrollAcc > 0) 1 else -1
                                send(JSONObject().put("kind", "scroll").put("dy", dir))
                                scrollAcc -= dir * step
                            }
                        } else if (!twoFinger) {
                            val dx = d.x.roundToInt()
                            val dy = d.y.roundToInt()
                            if (dx != 0 || dy != 0) {
                                send(JSONObject().put("kind", "move").put("dx", dx).put("dy", dy))
                            }
                        }
                        pressed.forEach { it.consume() }
                    }
                    val dur = android.os.SystemClock.uptimeMillis() - downAt
                    if (moved < 24f && dur < 400) {
                        send(JSONObject().put("kind", "click").put("button", 1))
                        buzz()
                    }
                }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val bmp = frame
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "screen of $target",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
                alignment = Alignment.Center
            )
        } else {
            Text(
                if (online) "Waiting for the first frame…" else "Target offline",
                color = Color(0xFFB0B0B0),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        // Overlay: Back + live status (frame size / input state).
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = onBack
            ) { Text(if (absolute) "✕ Exit" else "← Back") }
            Text(
                "$target · $status" + (if (control) "" else " · view only"),
                color = Color(0xFFD0D0D0),
                style = MaterialTheme.typography.bodySmall
            )
        }
        // v0.18.0 (Task 3.5): phone nav keys → `global` input events.
        if (absolute && control) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for ((label, action) in listOf(
                    "◀ Back" to "back", "● Home" to "home", "▢ Recents" to "recents"
                )) {
                    OutlinedButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            send(JSONObject().put("kind", "global").put("action", action))
                            buzz()
                        }
                    ) { Text(label) }
                }
            }
        }
    }
}

// base64 JPEG → ImageBitmap (null on bad data — the viewer just keeps waiting).
private fun decodeJpeg(b64: String): ImageBitmap? = try {
    val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
} catch (_: Exception) {
    null
}

// v0.17.0 (Task 3.4): base64 PNG/JPEG clipboard image → sampled ImageBitmap
// for previews/thumbnails (never decodes the full 2 MB image at full res).
private fun decodeClipImage(b64: String, maxPx: Int = 900): ImageBitmap? = try {
    val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / sample > maxPx || bounds.outHeight / sample > maxPx) sample *= 2
    android.graphics.BitmapFactory.decodeByteArray(
        bytes, 0, bytes.size,
        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
    )?.asImageBitmap()
} catch (_: Exception) {
    null
}

// --- FILES: hub-hosted folders drive ---------------------------------------------
@Composable
private fun FilesPage(
    shares: List<Shares.ShareInfo>?,
    filesShare: Shares.ShareInfo?,
    filesPath: String,
    filesList: List<Shares.Entry>?,
    filesBusy: String?,
    filesMsg: String?,
    onBack: () -> Unit,
    onOpen: (Shares.ShareInfo) -> Unit,
    onUp: () -> Unit,
    onInto: (String) -> Unit,
    onRefresh: () -> Unit,
    onUpload: () -> Unit,
    onDownload: (Shares.Entry) -> Unit,
    onDeleteFile: (Shares.Entry) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "files") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("Files")
                SectionCard {
                    // Hub-hosted folders drive. Rows are ≥48dp touch targets;
                    // file rows show name + humanized size.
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
                                                .clickable(enabled = share.rw != null) { onOpen(share) },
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
                                            onClick = onBack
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
                                            onClick = onRefresh
                                        ) { Text("Refresh") }
                                        if (share.rw == "rw") {
                                            OutlinedButton(
                                                modifier = Modifier.heightIn(min = 48.dp),
                                                onClick = onUpload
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
                                                        .clickable(onClick = onUp),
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
                                                            .clickable { onInto(e.name) },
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
                                                            onClick = { onDownload(e) }
                                                        ) { Text("Download") }
                                                        if (share.rw == "rw") {
                                                            // Destructive: error-toned, never
                                                            // next to the primary action.
                                                            TextButton(
                                                                modifier = Modifier.heightIn(min = 48.dp),
                                                                onClick = { onDeleteFile(e) },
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
    }
}

// --- CLIPBOARD: latest fleet entry + history (NO Push button — auto-sync or
// the fleet devices push; the manual button was removed in v0.12.0) ---------------
@Composable
private fun ClipboardPage(
    clip: MastermindService.FleetClip?,
    onCopy: (String) -> Unit,
    onCopyImage: (String, String) -> Unit,
    onOpenHistory: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "clipboard") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader("Clipboard")
                SectionCard {
                    if (clip != null) {
                        Text(
                            "from ${clip.from}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // v0.17.0 (Task 3.4): image clip preview (sampled decode).
                        val img = remember(clip.imageB64) {
                            clip.imageB64?.let { decodeClipImage(it, 900) }
                        }
                        if (img != null) {
                            Image(
                                bitmap = img,
                                contentDescription = "clipboard image",
                                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                                contentScale = ContentScale.Fit
                            )
                        }
                        if (clip.text.isNotEmpty()) {
                            Text(
                                clip.text.take(500),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (clip.imageB64 != null && clip.imageMime != null) {
                            FilledTonalButton(onClick = { onCopyImage(clip.imageB64, clip.imageMime) }) {
                                Text("Copy image")
                            }
                        } else {
                            FilledTonalButton(onClick = { onCopy(clip.text) }) { Text("Copy") }
                        }
                    } else {
                        EmptyRow("No fleet clipboard yet — copy from any device (auto-sync pushes it).")
                    }
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    // History: the shared 50-row clip window with per-entry
                    // Copy / Pin / Delete (pinned rows survive the prune).
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        onClick = onOpenHistory
                    ) { Text("History (50)") }
                }
            }
        }
    }
}

// Clip history overlay — full-screen list over the current page. Per-entry
// Copy / Pin (📌 toggle) / Delete (danger).
@Composable
private fun ClipHistoryOverlay(
    clips: List<Clips.Clip>?,
    msg: String?,
    onBack: () -> Unit,
    onCopy: (String) -> Unit,
    onCopyImage: (String, String) -> Unit,
    onPin: (Clips.Clip) -> Unit,
    onUnpin: (Clips.Clip) -> Unit,
    onDelete: (Clips.Clip) -> Unit,
    onRefresh: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onBack) { Text("◂ Back") }
                Text(
                    "Clipboard history",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onRefresh) { Text("Refresh") }
            }
            SectionHeader("History (50) — pinned first")
            msg?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val list = clips
            when {
                list == null -> LoadingRow("loading history…")
                list.isEmpty() -> EmptyRow("No clips yet — the fleet pushes them as devices copy.")
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    for (c in list) {
                        item(key = c.id) {
                            SectionCard {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        (if (c.pinned) "📌 " else "") + "from ${c.from} · ${relativeAge(c.createdAt)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    TextButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        onClick = {
                                            if (c.imageB64 != null && c.imageMime != null) {
                                                onCopyImage(c.imageB64, c.imageMime)
                                            } else {
                                                onCopy(c.text)
                                            }
                                        }
                                    ) { Text(if (c.imageB64 != null) "Copy image" else "Copy") }
                                    if (c.pinned) {
                                        TextButton(
                                            modifier = Modifier.heightIn(min = 48.dp),
                                            onClick = { onUnpin(c) }
                                        ) { Text("Unpin") }
                                    } else {
                                        TextButton(
                                            modifier = Modifier.heightIn(min = 48.dp),
                                            onClick = { onPin(c) }
                                        ) { Text("Pin") }
                                    }
                                    TextButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        onClick = { onDelete(c) },
                                        colors = ButtonDefaults.textButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error
                                        )
                                    ) { Text("Delete") }
                                }
                                // v0.17.0 (Task 3.4): thumbnail preview for image clips.
                                val thumb = remember(c.id) {
                                    c.imageB64?.let { decodeClipImage(it, 320) }
                                }
                                if (thumb != null) {
                                    Image(
                                        bitmap = thumb,
                                        contentDescription = "clip image",
                                        modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp),
                                        contentScale = ContentScale.Fit
                                    )
                                }
                                if (c.text.isNotEmpty()) {
                                    Text(
                                        c.text.take(500),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// --- SETTINGS: Trust + Onboarding + Connection setup + auto-sync + caps ----------
@Composable
private fun SettingsPage(
    ctx: Context,
    hubUrl: String,
    deviceId: String,
    ready: Boolean,
    canEnroll: Boolean?,
    trust: Trust.State?,
    trustMsg: String?,
    trustOpen: Boolean,
    matrixOpen: Boolean,
    hasLocalPin: Boolean,
    autoSync: Boolean,
    a11yOn: Boolean,
    mirrorOn: Boolean,
    notifAccessOn: Boolean,
    screenActive: Boolean,
    caps: List<String>,
    setupOpen: Boolean,
    onToggleSetup: () -> Unit,
    onHubUrl: (String) -> Unit,
    onDeviceId: (String) -> Unit,
    onSaveConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onTrustOpen: () -> Unit,
    onMatrixOpen: () -> Unit,
    onEnrollFlag: (String, Boolean) -> Unit,
    onDeny: (String, String, Boolean) -> Unit,
    onClearPin: () -> Unit,
    onSetPin: () -> Unit,
    onShowEnroll: () -> Unit,
    onShowJoin: () -> Unit,
    onAutoSync: (Boolean) -> Unit,
    onOpenA11y: () -> Unit,
    onMirror: (Boolean) -> Unit,
    onOpenNotifAccess: () -> Unit,
    onShareScreen: () -> Unit,
    onStopScreen: () -> Unit,
    onRefreshTrust: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ADMIN divider (same vocabulary as the old admin zone).
        item(key = "admin-divider") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                HorizontalDivider(Modifier.weight(1f), thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    "SETTINGS",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    letterSpacing = 2.sp
                )
                HorizontalDivider(Modifier.weight(1f), thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            }
        }

        item(key = "admin") {
            SectionCard(admin = true) {
                // Trust: visible ONLY for can_enroll=1 devices (GET /trust
                // 403s for everyone else). Enrollment-authority toggles, the
                // local device's per-target control matrix, and the local PIN.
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
                            .clickable(onClick = onTrustOpen),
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
                                        onCheckedChange = { allow -> onEnrollFlag(d.id, allow) }
                                    )
                                }
                            }
                        }
                    }
                    // Expandable: this device's control matrix.
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(onClick = onMatrixOpen),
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
                                        onCheckedChange = { deny -> onDeny(deviceId, other.id, deny) }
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
                            onClick = onSetPin
                        ) { Text(if (hasLocalPin) "Change PIN" else "Set PIN") }
                        if (hasLocalPin) {
                            OutlinedButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                onClick = onClearPin
                            ) { Text("Clear PIN") }
                        }
                    }
                }

                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Onboarding: authorize a new device (shows the QR) or
                // join from a new device (paste the bundle). The Enroll
                // button is GATED on enrollment authority.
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
                            onClick = onShowEnroll
                        ) { Text("Enroll new device") }
                    }
                    OutlinedButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = onShowJoin
                    ) { Text("Join via QR") }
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
                        .clickable(onClick = onToggleSetup),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Connection setup",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            if (ready) hubUrl else "not configured",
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
                            onValueChange = onHubUrl,
                            label = { Text("Hub URL (ws://host:port/ws)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = deviceId,
                            onValueChange = onDeviceId,
                            label = { Text("Device ID") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(
                                enabled = ready,
                                onClick = onSaveConnect
                            ) {
                                Text("Save & connect")
                            }
                            // Destructive: error-toned, separated from
                            // the primary connect action.
                            OutlinedButton(
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                onClick = onDisconnect
                            ) {
                                Text("Disconnect")
                            }
                        }
                    }
                }

                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Task 2.3 — clipboard auto-sync toggle (moved here from the
                // old Clipboard card; SETTINGS owns preferences).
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
                        onCheckedChange = { on -> onAutoSync(on) }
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
                        onClick = onOpenA11y
                    ) { Text("Open accessibility settings") }
                }

                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Task 3.1 — notification mirror: toggle + the listener grant
                // deep-link (Settings → Notifications → Device & app
                // notifications on GOS; ACTION_NOTIFICATION_LISTENER_SETTINGS).
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Mirror notifications",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            if (notifAccessOn) "notification access: granted"
                            else "notification access: not granted",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = mirrorOn,
                        onCheckedChange = { on -> onMirror(on) }
                    )
                }
                if (mirrorOn && !notifAccessOn) {
                    Text(
                        "Mirroring needs notification access — enable Mastermind under Settings → Notifications → Device & app notifications.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        onClick = onOpenNotifAccess
                    ) { Text("Open notification access") }
                }

                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Task 3.5 (v0.18.0) — screen source for phone→phone viewing:
                // system consent dialog once per session, then a persistent
                // capture notification. The `screen_src` cap is advertised
                // while the session is active.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Share this screen",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            if (screenActive) "screen source: active — other devices can view and control"
                            else "screen source: off",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (screenActive) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        onClick = onStopScreen
                    ) { Text("Stop screen sharing") }
                } else {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        onClick = onShareScreen
                    ) { Text("Share screen (system prompt)") }
                }
                Text(
                    "Remote control needs the accessibility service (above). Screen sharing needs the system capture dialog; on EMUI also allow background activity + battery unrestricted for Mastermind.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Footer: advertised caps (kept from v0.2.0 status area).
                Text(
                    "caps: ${caps.joinToString(", ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
