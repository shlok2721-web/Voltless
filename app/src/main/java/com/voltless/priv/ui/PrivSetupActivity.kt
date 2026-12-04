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
import android.content.BroadcastReceiver
import android.content.IntentFilter
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voltless.priv.AccessStore
import com.voltless.priv.CallLog
import com.voltless.priv.AppScanner
import com.voltless.priv.PendingRequests
import com.voltless.priv.PrivHost
import com.voltless.priv.PrivScope
import com.voltless.priv.starter.PrivStarter
import com.voltless.priv.starter.SetupResult
import kotlinx.coroutines.launch

private data class ShizukuApp(
    val uid: Int,
    val packages: List<String>,
    val allowed: Boolean,
    val denied: Boolean,
    val connected: Boolean,
)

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
    val pending by PendingRequests.requests.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { PendingRequests.refresh(context) }

    // Actively look for apps that declare they need privileged access.
    var detected by remember { mutableStateOf<List<AppScanner.Candidate>>(emptyList()) }
    var scanning by remember { mutableStateOf(false) }
    fun scanApps() {
        scanning = true
        scope.launch {
            detected = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { AppScanner.scan(context) }
            scanning = false
        }
    }
    LaunchedEffect(Unit) { scanApps() }
    // Re-scan when an app is installed or updated while this screen is open.
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { scanApps() }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        androidx.core.content.ContextCompat.registerReceiver(context, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    // Shizuku clients known to the server (those with a stored decision or attached right now).
    var shizukuApps by remember { mutableStateOf<List<ShizukuApp>>(emptyList()) }
    fun refreshShizuku() {
        scope.launch {
            shizukuApps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val arr = org.json.JSONArray(PrivHost.service?.shizukuListClients() ?: "[]")
                    (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        val pk = o.getJSONArray("packages")
                        ShizukuApp(
                            uid = o.getInt("uid"),
                            packages = (0 until pk.length()).map { pk.getString(it) },
                            allowed = o.getBoolean("allowed"),
                            denied = o.getBoolean("denied"),
                            connected = o.getBoolean("connected"),
                        )
                    }
                }.getOrDefault(emptyList())
            }
        }
    }
    LaunchedEffect(hostState) { if (hostState == PrivHost.State.CONNECTED) refreshShizuku() }
    fun shizukuAction(block: (com.voltless.priv.IPrivService) -> Unit) {
        scope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { PrivHost.service?.let(block) }
            }
            refreshShizuku()
        }
    }

    fun labelFor(pkg: String): String = runCatching {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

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
        // Detached (setsid + nohup + &, stdin closed) so the server keeps running after the USB
        // cable is removed or the adb session ends. Output goes to a log for troubleshooting.
        usbCommand = "adb shell 'setsid nohup app_process " +
            "-Djava.class.path=$(pm path $pkg | cut -d: -f2) /system/bin " +
            "--nice-name=voltless_priv com.voltless.priv.server.PrivServerMain $pkg $token " +
            "> /data/local/tmp/voltless_priv.log 2>&1 < /dev/null &'"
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
            Text("Access requests", style = MaterialTheme.typography.titleMedium)
            if (pending.isEmpty()) {
                Text("No apps are waiting for access.", style = MaterialTheme.typography.bodySmall)
            }
            pending.forEach { req ->
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(labelFor(req.packageName))
                    Text(req.packageName, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            AccessStore.grant(context, req.packageName, PrivScope.FULL)
                            PendingRequests.remove(context, req.packageName)
                            grants.value = AccessStore.allGranted(context)
                        }) { Text("Allow full") }
                        OutlinedButton(onClick = {
                            AccessStore.grant(context, req.packageName, PrivScope.READ_ONLY)
                            PendingRequests.remove(context, req.packageName)
                            grants.value = AccessStore.allGranted(context)
                        }) { Text("Read-only") }
                        TextButton(onClick = { PendingRequests.remove(context, req.packageName) }) { Text("Deny") }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Detected apps needing access", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = ::scanApps, enabled = !scanning) { Text(if (scanning) "Scanning…" else "Scan") }
            }
            val pendingPkgs = pending.map { it.packageName }.toSet()
            val shown = detected.filter { it.packageName !in pendingPkgs }
            if (shown.isEmpty()) {
                Text("No other apps found that declare they need access.", style = MaterialTheme.typography.bodySmall)
            }
            shown.forEach { app ->
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(app.label)
                    Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                    if (app.voltlessCompatible) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                AccessStore.grant(context, app.packageName, PrivScope.FULL)
                                grants.value = AccessStore.allGranted(context)
                                scanApps()
                            }) { Text("Allow full") }
                            OutlinedButton(onClick = {
                                AccessStore.grant(context, app.packageName, PrivScope.READ_ONLY)
                                grants.value = AccessStore.allGranted(context)
                                scanApps()
                            }) { Text("Read-only") }
                        }
                    } else {
                        Text(
                            "Uses the Shizuku API. Voltless serves it directly; see Shizuku apps below.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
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

            Spacer(Modifier.height(24.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Shizuku apps", style = MaterialTheme.typography.titleMedium)
                Row {
                    TextButton(onClick = ::refreshShizuku) { Text("Refresh") }
                    TextButton(onClick = { shizukuAction { it.shizukuResendBinders() } }) { Text("Resend to apps") }
                }
            }
            Text(
                "Apps that use the Shizuku API are served by Voltless. If an app still says Shizuku isn't running, open it once, or tap Resend.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (shizukuApps.isEmpty()) {
                Text("No Shizuku apps have asked for access yet.", style = MaterialTheme.typography.bodySmall)
            }
            shizukuApps.forEach { app ->
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(app.packages.firstOrNull()?.let { labelFor(it) } ?: "uid ${app.uid}")
                    Text(
                        app.packages.joinToString() + " · " +
                            (if (app.allowed) "allowed" else if (app.denied) "blocked" else "not decided") +
                            (if (app.connected) " · connected" else ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (app.allowed) {
                            OutlinedButton(onClick = { shizukuAction { it.shizukuForget(app.uid) } }) { Text("Revoke") }
                        } else {
                            Button(onClick = { shizukuAction { it.shizukuSetAllowed(app.uid, true) } }) { Text("Allow") }
                        }
                        if (!app.denied) {
                            TextButton(onClick = { shizukuAction { it.shizukuSetAllowed(app.uid, false) } }) { Text("Block") }
                        } else {
                            TextButton(onClick = { shizukuAction { it.shizukuForget(app.uid) } }) { Text("Unblock") }
                        }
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
