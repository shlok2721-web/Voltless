package com.voltless.companion.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voltless.companion.R
import com.voltless.companion.core.Core
import com.voltless.companion.core.Perms
import com.voltless.companion.core.Phase
import com.voltless.companion.hotspot.ShizukuBridge
import com.voltless.companion.hotspot.ShizukuStatus
import com.voltless.companion.core.humanSize
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

@Composable
fun HomeScreen(
    onSendFile: () -> Unit,
    onOpenSettings: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenFile: (android.net.Uri) -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val ui by Core.engine.ui.collectAsStateWithLifecycle()
    val offer by Core.engine.pendingOffer.collectAsStateWithLifecycle()
    val devName by Core.prefs.deviceName.collectAsStateWithLifecycle()
    val devAddr by Core.prefs.deviceAddress.collectAsStateWithLifecycle()
    val peerId by Core.prefs.peerId.collectAsStateWithLifecycle()
    val btOn by Core.bt.enabled.collectAsStateWithLifecycle()
    val acl by Core.bt.aclConnected.collectAsStateWithLifecycle()
    val btListening by Core.bt.listening.collectAsStateWithLifecycle()
    val hs by Core.hotspot.state.collectAsStateWithLifecycle()
    val history by Core.prefs.history.collectAsStateWithLifecycle()
    val wantListen by Core.prefs.listening.collectAsStateWithLifecycle()

    var missing by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(Perms.missing(ctx)) }
    LaunchedEffect(Unit) {
        while (true) { Core.hotspot.refresh(); Core.bt.refresh(); missing = Perms.missing(ctx); delay(3000) }
    }

    offer?.let { o ->
        AlertDialog(
            onDismissRequest = { Core.engine.respondToOffer(false) },
            title = { Text("Incoming file") },
            text = { Text("${o.from} wants to send\n${o.name} (${humanSize(o.size)})") },
            confirmButton = { Button(onClick = { Core.engine.respondToOffer(true) }) { Text("Accept") } },
            dismissButton = { TextButton(onClick = { Core.engine.respondToOffer(false) }) { Text("Decline") } },
        )
    }

    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Voltless", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text("Bluetooth-coordinated Wi-Fi transfer", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, "Settings") }
            }
        }

        if (missing.isNotEmpty()) item {
            VCard(container = MaterialTheme.colorScheme.errorContainer) {
                Text("Permissions needed", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onErrorContainer)
                Text(
                    "Voltless needs Bluetooth (nearby devices) and notification access to find your laptop and show incoming files.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                )
                Button(onClick = onRequestPermissions) { Text("Grant access") }
            }
        }

        item {
            VCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(R.drawable.ic_laptop)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(devName ?: "No laptop selected", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            devAddr ?: if (peerId != null) "Linked over Wi-Fi" else "Join the same Wi-Fi as your laptop, or pair it in Bluetooth settings",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (devAddr == null && peerId == null) TextButton(onClick = onOpenSettings) { Text("Choose") }
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusPill(R.drawable.ic_bluetooth, if (!btOn) "Bluetooth off" else if (acl) "Connected" else "Bluetooth ready", btOn && acl)
                    StatusPill(R.drawable.ic_hotspot, if (hs.active) "Hotspot on" else "Hotspot off", hs.active)
                }
                Spacer(Modifier.height(8.dp))
                StatusPill(
                    R.drawable.ic_download,
                    when {
                        !wantListen -> "Receiving paused"
                        btListening -> "Ready to receive"
                        else -> "Starting receiver…"
                    },
                    wantListen && btListening,
                )
            }
        }

        item {
            Button(
                onClick = onSendFile,
                enabled = !ui.active,
                modifier = Modifier.fillMaxWidth().height(64.dp),
                shape = MaterialTheme.shapes.large,
                colors = ButtonDefaults.buttonColors(),
            ) {
                Icon(painterResource(R.drawable.ic_upload), null, Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text("Send file", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
        }

        item {
            val clipOn by Core.prefs.clipSync.collectAsStateWithLifecycle()
            val clipStatus by Core.clip.status.collectAsStateWithLifecycle()
            val clipLink by Core.clip.linkedTo.collectAsStateWithLifecycle()
            val clipPriv by ShizukuBridge.status.collectAsStateWithLifecycle()
            VCard(Modifier.animateContentSize()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(R.drawable.ic_clipboard)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Clipboard sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (clipLink != null) "Linked to $clipLink over Bluetooth"
                            else "Bluetooth only. Text up to 200 KB, images up to 3 MB.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = clipOn, onCheckedChange = { Core.prefs.setClipSync(it) })
                }
                if (clipStatus.text.isNotEmpty()) {
                    Text(
                        clipStatus.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (clipStatus.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = { Core.clip.sendCurrentClipboard(ctx, toast = false) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(painterResource(R.drawable.ic_clipboard), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Send clipboard now")
                }
                val overlayOk by androidx.compose.runtime.produceState(android.provider.Settings.canDrawOverlays(ctx)) {
                    while (true) { value = android.provider.Settings.canDrawOverlays(ctx); delay(1500) }
                }
                if (clipPriv != ShizukuStatus.READY && !overlayOk) {
                    OutlinedButton(
                        onClick = {
                            ctx.startActivity(
                                android.content.Intent(
                                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:${ctx.packageName}"),
                                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    ) { Text("Allow background clipboard sync") }
                }
                Text(
                    if (clipPriv == ShizukuStatus.READY) {
                        "Privileged access is on, so copies made anywhere on the phone are sent right away, not just while " +
                            "Voltless is on screen. From other apps you can still use the notification's Send clipboard " +
                            "button, or Share > Voltless on selected text. Anything the laptop copies is applied to this " +
                            "phone at any time."
                    } else {
                        if (overlayOk) {
                            "Copies in other apps are picked up automatically: Voltless flashes an invisible window for a " +
                                "moment to read them (Android only lets the focused app read the clipboard). The notification's " +
                                "Send clipboard button and Share > Voltless also work. Anything the laptop copies is applied to " +
                                "this phone at any time."
                        } else {
                            "Android only lets an app read the clipboard while it is open. Tap “Allow background clipboard sync” " +
                                "and enable “Display over other apps” so copies in other apps are sent automatically. Until " +
                                "then use the notification's Send clipboard button, or Share > Voltless on selected text. " +
                                "Anything the laptop copies is applied to this phone at any time."
                        }
                    },
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }

        if (ui.phase != Phase.IDLE) item {
            VCard(Modifier.animateContentSize()) {
                val finished = !ui.active
                val ok = ui.phase == Phase.DONE
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(
                        when {
                            ui.phase == Phase.DONE -> R.drawable.ic_check
                            ui.phase == Phase.FAILED || ui.phase == Phase.CANCELLED -> R.drawable.ic_error
                            ui.sending -> R.drawable.ic_upload
                            else -> R.drawable.ic_download
                        },
                        tint = when (ui.phase) {
                            Phase.DONE -> MaterialTheme.colorScheme.secondary
                            Phase.FAILED -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.primary
                        },
                        bg = MaterialTheme.colorScheme.surfaceVariant,
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(ui.name.ifEmpty { "Transfer" }, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            (if (ui.sending) "To laptop" else "From laptop") + if (ui.size > 0) " · ${humanSize(ui.size)}" else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                if (!finished) {
                    if (ui.phase == Phase.TRANSFERRING || (ui.phase == Phase.PREPARING && ui.size > 0 && ui.done > 0)) {
                        LinearProgressIndicator(progress = { ui.fraction }, modifier = Modifier.fillMaxWidth().height(8.dp), strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(8.dp), strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row {
                        Text(ui.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        if (ui.phase == Phase.TRANSFERRING) Text(
                            "${(ui.fraction * 100).toInt()}%" + if (ui.bytesPerSec > 0) " · ${humanSize(ui.bytesPerSec)}/s" else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = { Core.engine.cancel() }) { Text("Cancel") }
                } else {
                    Text(
                        ui.detail.ifEmpty { if (ok) "Done" else "Stopped" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (ui.phase == Phase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row {
                        if (ok && ui.savedUri != null) TextButton(onClick = { onOpenFile(ui.savedUri!!) }) { Text("Open") }
                        TextButton(onClick = { Core.engine.dismissResult() }) { Text("Dismiss") }
                    }
                }
            }
        }

        if (history.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("RECENT", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                    TextButton(onClick = { Core.prefs.clearHistory() }) { Text("Clear") }
                }
            }
            items(history.take(6)) { h ->
                VCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge(if (h.ok) R.drawable.ic_check else R.drawable.ic_error,
                            tint = if (h.ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                            bg = MaterialTheme.colorScheme.surfaceVariant, size = 36)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(h.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                (if (h.send) "Sent" else "Received") + " · ${humanSize(h.size)} · " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(h.time)) +
                                    if (!h.ok) " · ${h.message}" else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}
