package com.voltless.priv

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.security.MessageDigest

data class GrantedApp(val packageName: String, val signatureHash: String, val scope: PrivScope)

/**
 * Keyed by package name + a hash of its signing certificate, not uid: uids get reassigned across
 * reinstalls, but we want a revoke to survive the granting app being updated (same signature) and
 * not silently reapply to a different app that happens to get the same uid later (different
 * signature). Lives in Voltless's own SharedPreferences — ordinary app-private storage, not the
 * server's world outside the sandbox, since this decision belongs entirely to the app process.
 */
object AccessStore {
    private const val PREFS = "voltless_priv_grants"

    private fun Context.prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun signatureHash(context: Context, packageName: String): String? {
        val pm = context.packageManager
        val signatures: Array<Signature> = try {
            if (Build.VERSION.SDK_INT >= 28) {
                val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo ?: return null
                if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures ?: return null
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        if (signatures.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        signatures.forEach { digest.update(it.toByteArray()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun grant(context: Context, packageName: String, scope: PrivScope) {
        val hash = signatureHash(context, packageName) ?: return
        context.prefs().edit().putString(key(packageName), "$hash|${scope.id}").apply()
    }

    fun revoke(context: Context, packageName: String) {
        context.prefs().edit().remove(key(packageName)).apply()
    }

    /** Null means "not granted" — either never asked, denied, revoked, or the signature changed. */
    fun lookup(context: Context, packageName: String): GrantedApp? {
        val stored = context.prefs().getString(key(packageName), null) ?: return null
        val (hash, scopeId) = stored.split("|", limit = 2).let { it.getOrNull(0) to it.getOrNull(1) }
        if (hash == null) return null
        val currentHash = signatureHash(context, packageName) ?: return null
        if (hash != currentHash) return null // app was resigned since the grant; treat as ungranted
        return GrantedApp(packageName, hash, PrivScope.of(scopeId))
    }

    fun allGranted(context: Context): List<String> =
        context.prefs().all.keys.filter { it.startsWith(PREFIX) }.map { it.removePrefix(PREFIX) }

    private const val PREFIX = "grant:"
    private fun key(packageName: String) = "$PREFIX$packageName"
}
