package me.kranium.mastermind

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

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
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ConfigScreen()
                }
            }
        }
    }
}

@Composable
fun ConfigScreen() {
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

    // Follow the service status + live caps while the screen is open.
    LaunchedEffect(Unit) {
        while (true) {
            status = MastermindService.status
            caps = MastermindService.caps
            presets = MastermindService.presets
            upResult = MastermindService.lastUpResult
            fleetClip = MastermindService.latestClip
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
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                enabled = ready,
                onClick = { showEnroll = true; enrollQr = null; enrollMsg = null }
            ) {
                Text("Enroll new device")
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
        if (presets.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("Rig commands", style = MaterialTheme.typography.titleMedium)
            for ((name, label) in presets) {
                OutlinedButton(
                    onClick = {
                        if (MastermindService.instance?.sendCmdUp("rig", name) != true) {
                            Toast.makeText(ctx, "not connected", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) {
                    Text(label)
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
    }
}
