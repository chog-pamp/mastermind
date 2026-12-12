package me.kranium.mastermind

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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

    // Follow the service status + live caps while the screen is open.
    LaunchedEffect(Unit) {
        while (true) {
            status = MastermindService.status
            caps = MastermindService.caps
            presets = MastermindService.presets
            upResult = MastermindService.lastUpResult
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

        Spacer(Modifier.height(16.dp))
        Text("Status: $status", style = MaterialTheme.typography.bodyMedium)
        Text(
            "Actions: ${caps.joinToString(", ")}",
            style = MaterialTheme.typography.bodySmall
        )
    }
}
