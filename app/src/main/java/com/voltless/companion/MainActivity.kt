package com.voltless.companion

import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import com.voltless.companion.core.Core
import com.voltless.companion.core.Perms
import com.voltless.companion.ui.HomeScreen
import com.voltless.companion.ui.SettingsScreen
import com.voltless.companion.ui.VoltlessTheme

class MainActivity : ComponentActivity() {
    private var showSettings by mutableStateOf(false)
    private var pending: (() -> Unit)? = null

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { afterPermissions() }
    private val btEnableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK || Core.bt.isEnabled) runPending() else { pending = null; toast("Bluetooth must be on to transfer files.") }
    }
    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            sendUri(uri)
        }
    }
    private val openTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            Core.prefs.setSaveTree(uri.toString())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VoltlessTheme {
                Box(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                        .windowInsetsPadding(WindowInsets.safeDrawing),
                ) {
                    BackHandler(enabled = showSettings) { showSettings = false }
                    if (showSettings) SettingsScreen(onBack = { showSettings = false }, onPickFolder = { openTree.launch(null) })
                    else HomeScreen(
                        onSendFile = { onSendClicked() },
                        onOpenSettings = { showSettings = true },
                        onRequestPermissions = { permLauncher.launch(Perms.required().toTypedArray()) },
                        onOpenFile = { openSaved(it) },
                    )
                }
            }
        }
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    override fun onStart() {
        super.onStart()
        if (Core.prefs.listening.value && Core.prefs.deviceAddress.value != null && Core.bt.hasPermission()) Core.startService(this)
    }

    private fun onSendClicked() {
        if (Core.prefs.deviceAddress.value == null) {
            toast("Choose your laptop first.")
            showSettings = true
            return
        }
        openDoc.launch(arrayOf("*/*"))
    }

    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val uri = IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
        i.action = Intent.ACTION_MAIN
        if (uri == null) { toast("Nothing to send."); return }
        if (Core.prefs.deviceAddress.value == null) {
            toast("Choose your laptop first.")
            showSettings = true
            return
        }
        sendUri(uri)
    }

    /** Permissions -> Bluetooth on -> start the transfer (and the foreground service that keeps it alive). */
    private fun sendUri(uri: Uri) {
        pending = {
            Core.engine.send(uri)      // marks the engine busy synchronously, so the service never stops itself
            Core.startService(this)
        }
        val missing = Perms.missing(this)
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray()) else afterPermissions()
    }

    private fun afterPermissions() {
        if (pending == null) {
            if (Core.prefs.listening.value && Core.prefs.deviceAddress.value != null && Core.bt.hasPermission()) Core.startService(this)
            return
        }
        if (!Perms.bluetoothGranted(this)) { pending = null; toast("Bluetooth (nearby devices) permission is required."); return }
        if (!Core.bt.isEnabled) {
            // Android requires user consent to turn Bluetooth on; it cannot be enabled silently.
            btEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        runPending()
    }

    private fun runPending() { val a = pending; pending = null; a?.invoke() }

    private fun openSaved(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) { toast("No app can open this file.") }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
