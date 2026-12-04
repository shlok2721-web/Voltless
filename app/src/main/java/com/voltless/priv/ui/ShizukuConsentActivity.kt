package com.voltless.priv.ui

import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voltless.priv.PrivHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * "App X wants to use Shizuku" — shown when a Shizuku client calls requestPermission().
 *
 * Exported (the shell-uid server has to be able to start it) but it carries only a random nonce.
 * Who is asking is looked up from the server by that nonce, never taken from the intent, so
 * another app launching this screen with made-up extras just sees nothing and it closes.
 */
class ShizukuConsentActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val nonce = intent.getStringExtra("nonce")
        if (nonce.isNullOrEmpty()) { finish(); return }

        setContent {
            MaterialTheme {
                var info by remember { mutableStateOf<JSONObject?>(null) }
                var failed by remember { mutableStateOf(false) }

                LaunchedEffect(nonce) {
                    // The server re-attaches to a freshly started app process within a moment.
                    var tries = 0
                    while (!PrivHost.isAlive() && tries++ < 40) delay(250)
                    val text = withContext(Dispatchers.IO) {
                        runCatching { PrivHost.service?.shizukuPendingInfo(nonce) }.getOrNull().orEmpty()
                    }
                    if (text.isEmpty()) failed = true else info = JSONObject(text)
                }

                fun answer(allowed: Boolean, onetime: Boolean) {
                    Thread {
                        runCatching { PrivHost.service?.shizukuResolve(nonce, allowed, onetime) }
                        runOnUiThread { finish() }
                    }.start()
                }

                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        val data = info
                        if (failed) {
                            Text("This request has expired.")
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { finish() }) { Text("Close") }
                        } else if (data == null) {
                            Text("Waiting for the privileged server…")
                        } else {
                            val pkg = data.optString("package")
                            val label = try {
                                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
                            } catch (_: PackageManager.NameNotFoundException) { pkg }
                            Text("Shizuku access request", style = MaterialTheme.typography.headlineSmall)
                            Spacer(Modifier.height(12.dp))
                            Text("$label ($pkg) wants to run commands and call system services with shell-level privileges through Voltless.")
                            Spacer(Modifier.height(8.dp))
                            Text("Only allow apps you trust. You can revoke this later in Privilege setup > Shizuku apps.")
                            Spacer(Modifier.height(24.dp))
                            Button(onClick = { answer(true, false) }, modifier = Modifier.fillMaxWidth()) { Text("Allow") }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(onClick = { answer(true, true) }, modifier = Modifier.fillMaxWidth()) { Text("Allow once") }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(onClick = { answer(false, true) }, modifier = Modifier.fillMaxWidth()) { Text("Deny") }
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { answer(false, false) }, modifier = Modifier.fillMaxWidth()) { Text("Deny and don't ask again") }
                        }
                    }
                }
            }
        }
    }
}
