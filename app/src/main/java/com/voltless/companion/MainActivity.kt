package com.voltless.companion

import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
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
        if (Core.prefs.listening.value) Core.startService(this)
    }

    /** While Voltless is open, anything you copy is picked up (Android only allows reading the clipboard when focused). */
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { Core.clip.onAppFocused(this) }

    override fun onResume() {
        super.onResume()
        getSystemService(ClipboardManager::class.java)?.addPrimaryClipChangedListener(clipListener)
    }

    override fun onPause() {
        Core.clip.appFocused = false
        getSystemService(ClipboardManager::class.java)?.removePrimaryClipChangedListener(clipListener)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        Core.clip.appFocused = hasFocus
        if (hasFocus) Core.clip.onAppFocused(this)
    }

    private fun onSendClicked() {
        if (!Core.prefs.hasPeer() && Core.bt.bondedDevices().isEmpty()) {
            toast("Pair this phone with your laptop (Bluetooth) or join the same Wi-Fi first.")
            showSettings = true
            return
        }
        openDoc.launch(arrayOf("*/*"))
    }

    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val uri = IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
        val sharedText = i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        i.action = Intent.ACTION_MAIN
        if (uri == null) {
            // Shared text (Share > Voltless on selected text) goes to the laptop's clipboard, not as a file.
            if (!sharedText.isNullOrEmpty()) { shareTextToClipboard(sharedText); return }
            toast("Nothing to send."); return
        }
        if (!Core.prefs.hasPeer() && Core.bt.bondedDevices().isEmpty()) {
            toast("Pair this phone with your laptop (Bluetooth) or join the same Wi-Fi first.")
            showSettings = true
            return
        }
        sendUri(uri)
    }

    private fun shareTextToClipboard(text: String) {
        if (!Core.prefs.hasPeer() && Core.bt.bondedDevices().isEmpty()) {
            toast("Pair this phone with your laptop first.")
            showSettings = true
            return
        }
        pending = {
            Core.clip.sendText(text, auto = false, toast = true)
            if (Core.prefs.listening.value) Core.startService(this)
        }
        val missing = Perms.missing(this)
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray()) else afterPermissions()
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
            if (Core.prefs.listening.value) Core.startService(this)
            return
        }
        // Wi-Fi is tried first, so Bluetooth being off (or its permission missing) must not block a send. If Wi-Fi
        // turns out not to reach the laptop, the engine reports the Bluetooth problem itself (see BtManager.connect).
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
