package com.voltless.companion.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voltless.companion.core.Core
import com.voltless.companion.core.HotspotMethod
import com.voltless.companion.hotspot.ShizukuBridge
import com.voltless.companion.hotspot.ShizukuStatus
import com.voltless.companion.protocol.Wire
import kotlinx.coroutines.launch

@SuppressLint("MissingPermission")
@Composable
fun SettingsScreen(onBack: () -> Unit, onPickFolder: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val devName by Core.prefs.deviceName.collectAsStateWithLifecycle()
    val devAddr by Core.prefs.deviceAddress.collectAsStateWithLifecycle()
    val peerId by Core.prefs.peerId.collectAsStateWithLifecycle()
    val listening by Core.prefs.listening.collectAsStateWithLifecycle()
    val autoAccept by Core.prefs.autoAccept.collectAsStateWithLifecycle()
    val tree by Core.prefs.saveTree.collectAsStateWithLifecycle()
    val method by Core.prefs.hotspotMethod.collectAsStateWithLifecycle()
    val reuse by Core.prefs.reuseWifi.collectAsStateWithLifecycle()
    val shizuku by ShizukuBridge.status.collectAsStateWithLifecycle()
    var showPicker by remember { mutableStateOf(false) }
    var ssid by remember { mutableStateOf(Core.prefs.manualSsid.value) }
    var pass by remember { mutableStateOf(Core.prefs.manualPass.value) }
    var hotspotMsg by remember { mutableStateOf<String?>(null) }
    var macText by remember { mutableStateOf(Core.prefs.deviceAddress.value ?: "") }
    var macError by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {

            SectionTitle("Laptop")
            VCard {
                SettingRow(devName ?: "No laptop registered", devAddr ?: if (peerId != null) "Linked over Wi-Fi" else "Open Voltless on your laptop (same Wi-Fi), or pair it in Bluetooth settings and choose it here.")
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showPicker = true }) { Text(if (devAddr == null) "Choose laptop" else "Change") }
                    OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) { Text("Bluetooth settings") }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    macText, { macText = it.uppercase(); macError = null },
                    label = { Text("Laptop Bluetooth address") }, placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                    singleLine = true, isError = macError != null,
                    supportingText = { Text(macError ?: "Enter it manually if the laptop isn't listed above (it must still be paired).") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = {
                    val a = macText.trim().uppercase()
                    if (!Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}").matches(a)) macError = "Expected format AA:BB:CC:DD:EE:FF"
                    else {
                        Core.prefs.registerDevice(a, Core.bt.nameOfBonded(a) ?: "Laptop")
                        Core.startService(ctx)
                        macError = null
                    }
                }) { Text("Use this address") }
                if (devAddr != null || peerId != null) {
                    TextButton(onClick = { Core.prefs.forgetDevice() }) { Text("Forget this laptop", color = MaterialTheme.colorScheme.error) }
                }
            }

            SectionTitle("Receiving")
            VCard {
                SettingRow("Listen for the laptop", "Keeps a small notification so your laptop can send files at any time.") {
                    Switch(checked = listening, onCheckedChange = {
                        Core.prefs.setListening(it)
                        if (it) Core.startService(ctx)
                    })
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow("Auto-accept from my laptop", "Skip the confirmation prompt for incoming files.") {
                    Switch(checked = autoAccept, onCheckedChange = { Core.prefs.setAutoAccept(it) })
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    "Save location",
                    tree?.let { Uri.parse(it).lastPathSegment?.substringAfterLast(':')?.ifEmpty { null } } ?: if (tree == null) "Downloads/Voltless" else "Custom folder",
                ) {
                    Row {
                        TextButton(onClick = onPickFolder) { Text("Choose") }
                        if (tree != null) TextButton(onClick = { Core.prefs.setSaveTree(null) }) { Text("Reset") }
                    }
                }
            }

            SectionTitle("Hotspot")
            VCard {
                Text("Method", style = MaterialTheme.typography.bodyLarge)
                listOf(
                    Triple(HotspotMethod.AUTO, "Automatic", "Privileged access when available, otherwise local-only"),
                    Triple(HotspotMethod.SHIZUKU, "Full hotspot", "Same method as ConnectTimer; uses your normal hotspot settings"),
                    Triple(HotspotMethod.LOCAL_ONLY, "Local-only hotspot", "No privileged access needed; temporary private network, no internet sharing"),
                ).forEach { (m, title, sub) ->
                    Row(Modifier.fillMaxWidth().clickable { Core.prefs.setHotspotMethod(m) }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = method == m, onClick = { Core.prefs.setHotspotMethod(m) })
                        Column { Text(title, style = MaterialTheme.typography.bodyMedium); Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    "Privileged access",
                    when (shizuku) {
                        ShizukuStatus.READY -> "Running and authorised"
                        ShizukuStatus.NEEDS_PERMISSION -> "Set up before — not attached right now"
                        ShizukuStatus.NOT_RUNNING -> "Not set up yet"
                    },
                ) {
                    if (shizuku != ShizukuStatus.READY) Button(onClick = { ShizukuBridge.requestPermission() }) { Text("Setup") }
                    else TextButton(onClick = { ShizukuBridge.refresh() }) { Text("Check") }
                }
                val ctxForPriv = androidx.compose.ui.platform.LocalContext.current
                TextButton(onClick = {
                    ctxForPriv.startActivity(android.content.Intent(ctxForPriv, com.voltless.priv.ui.PrivSetupActivity::class.java))
                }) { Text("Manage privileged access & granted apps") }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow("Reuse existing Wi-Fi", "If both devices are already on the same network, skip the hotspot.") {
                    Switch(checked = reuse, onCheckedChange = { Core.prefs.setReuseWifi(it) })
                }
                HorizontalDivider(Modifier.padding(bottom = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Text("Hotspot name and password (optional)", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Normally read from the phone automatically. Fill these in only if a hotspot is already on and Voltless can't read its details.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp),
                )
                OutlinedTextField(ssid, { ssid = it }, label = { Text("Name (SSID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { Core.prefs.setManualCredentials(ssid.trim(), pass) }) { Text("Save") }
                    OutlinedButton(onClick = { ssid = ""; pass = ""; Core.prefs.setManualCredentials("", "") }) { Text("Clear") }
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow("Turn hotspot off now", hotspotMsg ?: "Use this if a hotspot was left on after a failed transfer.") {
                    OutlinedButton(onClick = { scope.launch { hotspotMsg = Core.hotspot.forceOff().removePrefix("OK: ").take(120) } }) { Text("Turn off") }
                }
            }

            SectionTitle("About")
            VCard {
                SettingRow("Protocol", "RFCOMM ${Wire.SERVICE_UUID.take(8)}… (control) + clipboard RFCOMM · TCP ${Wire.TRANSFER_PORT} · ChaCha20-Poly1305 · SHA-256")
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (showPicker) {
        val devices = remember {
            Core.bt.bondedDevices().sortedByDescending { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER }
        }
        AlertDialog(
            onDismissRequest = { showPicker = false },
            title = { Text("Choose your laptop") },
            text = {
                if (devices.isEmpty()) Text("No paired Bluetooth devices found. Pair your laptop in Bluetooth settings first (and allow Voltless nearby-devices access).")
                else Column(Modifier.verticalScroll(rememberScrollState())) {
                    devices.forEach { d ->
                        Column(Modifier.fillMaxWidth().clickable {
                            Core.prefs.registerDevice(d.address, d.name ?: d.address)
                            Core.startService(ctx)
                            showPicker = false
                        }.padding(vertical = 10.dp)) {
                            Text(d.name ?: "Unnamed device", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                d.address + if (d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER) " · Computer" else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showPicker = false }) { Text("Close") } },
        )
    }
}
