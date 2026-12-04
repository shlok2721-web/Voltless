package com.voltless.priv.ui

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
import androidx.compose.ui.unit.dp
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

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
            Text("Privilege setup", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(16.dp))
            Text("Current state: ${hostState.name}")
            Spacer(Modifier.height(16.dp))
            Button(onClick = ::runSetup, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                Text(if (running) "Setting up…" else "Setup privilege")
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
