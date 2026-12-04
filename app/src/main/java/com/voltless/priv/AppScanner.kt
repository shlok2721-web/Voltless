package com.voltless.priv

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

/**
 * Actively finds installed apps that need privileged access, instead of waiting for them to call.
 *
 * An app is detected if it declares the `com.voltless.priv.REQUIRES_ACCESS` meta-data (the :priv-api
 * library adds that automatically through manifest merging, so any app embedding it qualifies), or,
 * flagged separately, if it requests Shizuku's permission. Shizuku apps speak Shizuku's protocol,
 * which Voltless's provider does not, so those are shown as informational only.
 */
object AppScanner {
    const val META_REQUIRES_ACCESS = "com.voltless.priv.REQUIRES_ACCESS"
    private const val SHIZUKU_PERMISSION = "moe.shizuku.manager.permission.API_V23"

    data class Candidate(
        val packageName: String,
        val label: String,
        val voltlessCompatible: Boolean,
    )

    fun scan(context: Context): List<Candidate> {
        val pm = context.packageManager
        val flags = PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS
        val packages = try {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(flags)
            }
        } catch (_: Throwable) {
            return emptyList()
        }

        val granted = AccessStore.allGranted(context).toSet()
        return packages.asSequence()
            .filter { it.packageName != context.packageName && it.packageName !in granted }
            .mapNotNull { info ->
                val app = info.applicationInfo ?: return@mapNotNull null
                val declares = app.metaData?.getBoolean(META_REQUIRES_ACCESS, false) == true
                val shizuku = info.requestedPermissions?.contains(SHIZUKU_PERMISSION) == true
                if (!declares && !shizuku) return@mapNotNull null
                Candidate(
                    packageName = info.packageName,
                    label = pm.getApplicationLabel(app).toString(),
                    voltlessCompatible = declares,
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    @Suppress("unused")
    private fun ApplicationInfo.isSystem() = flags and ApplicationInfo.FLAG_SYSTEM != 0
}
