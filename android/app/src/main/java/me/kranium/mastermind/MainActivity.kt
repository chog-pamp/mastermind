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
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Mastermind", style = MaterialTheme.typography.headlineMedium)
        Text("device control plane client (protocol v1)", style = MaterialTheme.typography.bodySmall)

        Spacer(Modifier.height(8.dp))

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
            OutlinedButton(
                onClick = {
                    ctx.stopService(Intent(ctx, MastermindService::class.java))
                    status = "stopped"
                }
            ) {
                Text("Disconnect")
            }
        }

        // Task 1.5 — QR onboarding: authorize a new device (shows the QR) or
        // join from a new device (paste the bundle; camera scan is a TODO).
        // v0.7.0 (Task 2.0a): the Enroll button is GATED on enrollment
        // authority — hidden entirely when GET /trust answered 403 for this
        // device (can_enroll=0), so a non-enroller phone never mints certs.
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (canEnroll != false) {
                OutlinedButton(
                    enabled = ready && canEnroll != false,
                    onClick = { showEnroll = true; enrollQr = null; enrollMsg = null }
                ) {
                    Text("Enroll new device")
                }
            }
            OutlinedButton(
                onClick = { showJoin = true; joinMsg = null }
            ) {
                Text("Join via QR")
            }
        }
        enrollMsg?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
        }
        joinMsg?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
        }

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
                        if (enrollBusy) Text("issuing…", style = MaterialTheme.typography.bodySmall)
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
                        if (joinBusy) Text("joining…", style = MaterialTheme.typography.bodySmall)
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

        update?.let { info ->
            Spacer(Modifier.height(8.dp))
            Text(
                "Update available: v${info.version}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            OutlinedButton(
                onClick = {
                    UpdateChecker.latest = info
                    UpdateChecker.startDownload(ctx, info.apkUrl)
                    Toast.makeText(ctx, "downloading update…", Toast.LENGTH_SHORT).show()
                }
            ) {
                Text("Download & install")
            }
        }

        // Task 2.1 — preset shell commands on other devices (hub pushes the
        // catalog after hello; tapping sends cmd_up, result arrives as ack_up).
        // v1.3 (Task 2.0a): DESTRUCTIVE presets (⚠) ask for the local PIN
        // first — the typed PIN is checked against the locally stored hash and
        // then rides inside the cmd_up payload for the hub's target-side check.
        if (presets.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("Rig commands", style = MaterialTheme.typography.titleMedium)
            for (p in presets) {
                OutlinedButton(
                    onClick = {
                        if (p.destructive && ConfigStore.hasLocalPin(ctx)) {
                            pinFor = p; pinEntry = ""; pinError = null
                        } else if (MastermindService.instance?.sendCmdUp("rig", p.name) != true) {
                            Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                        }
                    }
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

        // Task 2.0a — Trust section: visible ONLY for can_enroll=1 devices
        // (GET /trust 403s for everyone else). Enrollment-authority toggles,
        // the local device's per-target control matrix, and the local PIN.
        val t = trust
        if (canEnroll == true && t != null) {
            Spacer(Modifier.height(16.dp))
            Text("Trust", style = MaterialTheme.typography.titleMedium)
            Text(
                "Enrollment authority (who may mint certs)",
                style = MaterialTheme.typography.bodySmall
            )
            for (d in t.devices) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Text(
                        d.id + (if (d.hasPin) "  🔒" else ""),
                        modifier = Modifier.weight(1f)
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
            Text(
                "My control matrix (denied targets for $deviceId)",
                style = MaterialTheme.typography.bodySmall
            )
            for (other in t.devices.filter { it.id != deviceId }) {
                val denied = deviceId in t.denials.mapNotNull { p ->
                    if (p.first == deviceId) p.second else null
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Text(other.id, modifier = Modifier.weight(1f))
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
            trustMsg?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
            }
            // Local destructive PIN: stored hashed on-device AND on the hub
            // (gates destructive presets aimed at THIS device too).
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { showPinSet = true; pinSetEntry = "" }) {
                    Text(if (hasLocalPin) "Change PIN" else "Set PIN")
                }
                if (hasLocalPin) {
                    OutlinedButton(onClick = {
                        Thread {
                            trustMsg = Trust.clearPin(ctx, deviceId)
                            ConfigStore.clearLocalPin(ctx)
                            hasLocalPin = false
                            refreshTrust()
                        }.start()
                    }) { Text("Clear PIN") }
                }
            }
        }

        // Task 2.0a-adjacent — Fleet card: EVERY device with live status from
        // the shared /devices snapshot (hub overlays heartbeat battery/charging
        // + last-seen state). Compact: id + dot + battery, taps do nothing.
        if (fleet.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("Fleet", style = MaterialTheme.typography.titleMedium)
            for (d in fleet) {
                val online = d.optInt("online") == 1
                val batt = d.optInt("battery", -1)
                val charging = d.optBoolean("charging", false)
                val wg = if (d.has("wg_reachable") && !d.isNull("wg_reachable"))
                    d.optInt("wg_reachable") else null
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Text(
                        "●",
                        color = if (online) Color(0xFF2E7D32) else Color(0xFF9E9E9E)
                    )
                    Text(d.optString("id"), modifier = Modifier.weight(1f))
                    if (wg != null) {
                        Text(
                            "wg ${if (wg == 1) "●" else "✕"}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (batt in 0..100) {
                        Text(
                            "${if (charging) "⚡" else "🔋"}$batt%",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        // Task 2.0b — Files card: hub-hosted folders drive. Same card pattern
        // as the other sections (titleMedium header, 12dp rhythm,
        // OutlinedButton actions, MaterialTheme tokens only). Rows are ≥48dp
        // touch targets; file rows show name + humanized size + actions.
        Spacer(Modifier.height(16.dp))
        Text("Files", style = MaterialTheme.typography.titleMedium)
        val sh = shares
        when {
            sh == null -> Row( // loading state — never a frozen blank
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("loading shares…", style = MaterialTheme.typography.bodySmall)
            }
            filesShare == null && sh.isEmpty() -> Text( // empty state
                "No shares yet — an enroller device can create one (POST /shares) and grant you access.",
                style = MaterialTheme.typography.bodySmall
            )
            else -> {
                filesBusy?.let {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                }
                filesMsg?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
                }
                val s = filesShare
                if (s == null) {
                    // Share list: tap to browse (needs a grant; rw shown).
                    for (share in sh) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(enabled = share.rw != null) { openShare(share) },
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                        ) {
                            Text("▸", style = MaterialTheme.typography.bodySmall)
                            Text(share.name, modifier = Modifier.weight(1f))
                            Text(share.rw ?: "no access", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { filesShare = null; filesMsg = null }) { Text("← Shares") }
                        OutlinedButton(onClick = { filesMsg = null; loadFiles() }) { Text("↻ Refresh") }
                        if (s.rw == "rw") {
                            OutlinedButton(onClick = { pickUpload.launch(arrayOf("*/*")) }) { Text("Upload here") }
                        }
                    }
                    val fl = filesList
                    if (fl == null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Text("listing ${if (filesPath.isEmpty()) "/" else filesPath}…",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        if (filesPath.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .clickable { filesPath = filesPath.substringBeforeLast('/'); loadFiles() },
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                            ) {
                                Text("◂", style = MaterialTheme.typography.bodySmall)
                                Text("..", modifier = Modifier.weight(1f))
                            }
                        }
                        for (e in fl) {
                            if (e.isDir) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .clickable { filesPath = joinPath(filesPath, e.name); loadFiles() },
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                ) {
                                    Text("▸", style = MaterialTheme.typography.bodySmall)
                                    Text(e.name, modifier = Modifier.weight(1f))
                                    Text(humanSize(e.size), style = MaterialTheme.typography.bodySmall)
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                ) {
                                    Text("•", style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        "${e.name} · ${humanSize(e.size)}",
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    OutlinedButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        onClick = { downloadFile(e) }
                                    ) { Text("⬇") }
                                    if (s.rw == "rw") {
                                        OutlinedButton(
                                            modifier = Modifier.heightIn(min = 48.dp),
                                            onClick = { deleteFile(e) }
                                        ) { Text("🗑") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Task 1.8 — global clipboard sync (protocol v1.2). Read-side: the
        // latest clip pushed by any OTHER fleet device (or the reconnect
        // catch-up). Push-side: reads THIS app's clipboard — the app is
        // foregrounded when the button is tapped, so the Android 10+
        // focused-window limit does not apply to the read.
        Spacer(Modifier.height(16.dp))
        Text("Fleet clipboard", style = MaterialTheme.typography.titleMedium)
        val connected = status.startsWith("online")
        val clip = fleetClip
        if (clip != null) {
            Text(
                "from ${clip.from}:",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                clip.text.take(500),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = {
                    val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("mastermind", clip.text))
                    Toast.makeText(ctx, "copied ${clip.text.length} chars", Toast.LENGTH_SHORT).show()
                }
            ) {
                Text("Copy to my clipboard")
            }
        } else {
            Text(
                "No fleet clipboard yet — push one from any device.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        OutlinedButton(
            enabled = connected,
            onClick = {
                val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = cb.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                if (text.isEmpty()) {
                    Toast.makeText(ctx, "my clipboard is empty", Toast.LENGTH_SHORT).show()
                } else if (MastermindService.instance?.sendClip(text) == true) {
                    Toast.makeText(ctx, "pushed ${text.length} chars to the fleet", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                }
            }
        ) {
            Text("Push my clipboard to the fleet")
        }

        Spacer(Modifier.height(16.dp))
        Text("Status: $status", style = MaterialTheme.typography.bodyMedium)
        Text(
            "Actions: ${caps.joinToString(", ")}",
            style = MaterialTheme.typography.bodySmall
        )

        // Task 2.0a — PIN prompt for a destructive preset tap. The PIN is
        // verified against the LOCAL stored hash first (wrong PIN never
        // leaves the device); a match rides the cmd_up payload to the hub.
        pinFor?.let { p ->
            AlertDialog(
                onDismissRequest = { pinFor = null },
                title = { Text("PIN required") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("⚠ \"${p.label}\" is a destructive action.")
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
                                if (!sent) {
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
                                modifier = Modifier.heightIn(min = 48.dp),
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
