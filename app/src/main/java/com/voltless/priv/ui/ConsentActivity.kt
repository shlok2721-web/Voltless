package com.voltless.priv.ui

import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voltless.priv.AccessStore
import com.voltless.priv.ConsentCoordinator
import com.voltless.priv.ConsentDecision
import com.voltless.priv.PendingRequests
import com.voltless.priv.PrivScope

/**
 * Shown over whatever the user is doing when another app's first privileged call comes in.
 * Deliberately plain and unambiguous: which app, what it would be able to do, allow or deny.
 */
class ConsentActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)
        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
        if (requestId == null || packageName == null) { finish(); return }

        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }

        setContent {
            MaterialTheme {
                ConsentScreen(
                    appLabel = label,
                    packageName = packageName,
                    onDecision = { decision ->
                        if (decision.approved) AccessStore.grant(this, packageName, decision.scope)
                        PendingRequests.remove(this, packageName)
                        ConsentCoordinator.resolve(requestId, decision)
                        finish()
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        // If the user dismisses this (back button, task switch) without tapping a button, don't
        // leave PrivProvider's caller blocked for the full timeout for no reason.
        // Dismissing without a choice leaves the request pending in Privilege setup > Access
        // requests, where the user can still allow or deny it.
        super.onDestroy()
    }

    companion object {
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_PACKAGE_NAME = "package_name"
    }
}

@Composable
private fun ConsentScreen(appLabel: String, packageName: String, onDecision: (ConsentDecision) -> Unit) {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text("Privileged access request", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            Text("$appLabel ($packageName) is asking to use Voltless's privileged server.")
            Spacer(Modifier.height(8.dp))
            Text("Read-only lets it check hotspot status. Full control also lets it turn the hotspot and Bluetooth on or off. You can revoke this later in Settings.")
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = { onDecision(ConsentDecision(approved = true, scope = PrivScope.FULL)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Allow full control") }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { onDecision(ConsentDecision(approved = true, scope = PrivScope.READ_ONLY)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Allow read-only") }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = { onDecision(ConsentDecision(approved = false, scope = PrivScope.READ_ONLY)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Deny") }
        }
    }
}
