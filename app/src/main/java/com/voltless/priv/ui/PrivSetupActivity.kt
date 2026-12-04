package com.voltless.priv.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.selection.SelectionContainer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voltless.priv.AccessStore
import com.voltless.priv.CallLog
import com.voltless.priv.PrivHost
import com.voltless.priv.starter.PrivStarter
import com.voltless.priv.starter.SetupResult
import kotlinx.coroutines.launch

class PrivSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { PrivSetupScreen() } }
    }
}

@Composable
private fun PrivSetupScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var running by remember { mutableStateOf(false) }
    val hostState by PrivHost.state.collectAsStateWithLifecycle()
    val grants = remember { mutableStateOf(AccessStore.allGranted(context)) }
    val log by CallLog.entries.collectAsStateWithLifecycle()

    fun runSetup() {
        running = true
        status = null
        scope.launch {
            val wifi = context.getSystemService(WifiManager::class.java)
            val onWifi = wifi?.connectionInfo != null && wifi.isWifiEnabled
            when (val result = PrivStarter.setup(context, wirelessDebuggingReady = onWifi)) {
                is SetupResult.Success -> status = "Privileged (${result.method})."
                is SetupResult.Failure -> status = result.message
                SetupResult.NeedsWirelessDebugging -> {
                    status = "Turn on Wi-Fi and Developer options > Wireless debugging, then try again."
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                }
            }
            running = false
        }
    }

    var usbCommand by remember { mutableStateOf<String?>(null) }

    // USB-adb path: arm a one-time token, show the command, wait for the server to check in.
    fun prepareUsb() {
        val token = UUID.randomUUID().toString()
        PrivHost.currentToken = token
        val pkg = context.packageName
        usbCommand = "adb shell 'app_process " +
            "-Djava.class.path=$(pm path $pkg | cut -d: -f2) /system/bin " +
            "--nice-name=voltless_priv com.voltless.priv.server.PrivServerMain $pkg $token'"
        status = "Run the command below on your computer (phone connected via USB, USB debugging on). Waiting up to 10 minutes…"
        scope.launch {
            val attached = withTimeoutOrNull(600_000L) {
                while (!PrivHost.isAlive()) delay(500)
                true
            }
            status = if (attached == true) "Privileged (USB adb)." else "Timed out waiting for the server."
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
            Text("Privilege setup", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(16.dp))
            Text("Current state: ${hostState.name}")
            Spacer(Modifier.height(16.dp))
            Button(onClick = ::runSetup, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                Text(if (running) "Setting up…" else "Setup privilege")
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = ::prepareUsb, modifier = Modifier.fillMaxWidth()) {
                Text("Start via USB adb")
            }
            usbCommand?.let { cmd ->
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(cmd, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("voltless-usb-command", cmd))
                }) { Text("Copy command") }
            }
            status?.let {
                Spacer(Modifier.height(12.dp))
                Text(it)
            }

            Spacer(Modifier.height(24.dp))
            Text("Apps granted access", style = MaterialTheme.typography.titleMedium)
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(grants.value) { pkg ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(pkg, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            AccessStore.revoke(context, pkg)
                            grants.value = AccessStore.allGranted(context)
                        }) { Text("Revoke") }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Text("Recent activity", style = MaterialTheme.typography.titleMedium)
            LazyColumn(modifier = Modifier.heightIn(max = 160.dp)) {
                items(log) { entry -> Text(CallLog.format(entry), style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
