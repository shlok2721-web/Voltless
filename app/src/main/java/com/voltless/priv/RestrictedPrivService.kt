package com.voltless.priv

import android.content.Context
import android.os.Binder

/**
 * The binder a granted third-party app actually receives — never PrivHost's real binder directly.
 * Runs in Voltless's own process, so Binder.getCallingUid() inside each override below is the
 * calling app's real uid (unlike inside PrivServiceImpl, where the caller is always Voltless).
 * Re-checks AccessStore on every single call, not just at grant time, so a revoke from Settings
 * takes effect on this app's very next call — no need to kill it or wait for the binder to die.
 */
class RestrictedPrivService(
    private val context: Context,
    private val packageName: String,
    private val expectedCallingUid: Int,
) : IPrivService.Stub() {

    private fun authorise(requireFull: Boolean): String? {
        if (Binder.getCallingUid() != expectedCallingUid) return "FAILED: caller identity changed"
        val grant = AccessStore.lookup(context, packageName) ?: return "FAILED: access was revoked"
        if (requireFull && grant.scope != PrivScope.FULL) return "FAILED: this app only has read-only access"
        return null
    }

    private fun upstream(): IPrivService? = PrivHost.service

    private fun <T> guarded(requireFull: Boolean, deniedValue: T, block: (IPrivService) -> T): T {
        val denial = authorise(requireFull)
        CallLog.record(context, packageName, calleeDenied = denial)
        if (denial != null) return deniedValue
        val svc = upstream() ?: return deniedValue
        return try { block(svc) } catch (e: Throwable) { deniedValue }
    }

    override fun getVersion(): String = guarded(requireFull = false, deniedValue = "FAILED: unavailable") { it.getVersion() }

    override fun getUid(): Int = guarded(requireFull = false, deniedValue = -1) { it.getUid() }

    override fun getLastError(): String = guarded(requireFull = false, deniedValue = "") { it.getLastError() }

    override fun getHotspotState(): Int = guarded(requireFull = false, deniedValue = -1) { it.getHotspotState() }

    override fun getHotspotConfig(): String = guarded(requireFull = false, deniedValue = "FAILED: access denied") { it.getHotspotConfig() }

    override fun setHotspot(enabled: Boolean): String = guarded(requireFull = true, deniedValue = "FAILED: access denied") { it.setHotspot(enabled) }

    override fun exec(command: String): String = guarded(requireFull = true, deniedValue = "FAILED: access denied") { it.exec(command) }

    override fun transactRemote(serviceName: String, code: Int, data: ByteArray, flags: Int): ByteArray? =
        guarded(requireFull = true, deniedValue = null) { it.transactRemote(serviceName, code, data, flags) }

    // The Shizuku admin calls are for Voltless's own UI only; a wrapped third party gets nothing.
    override fun shizukuPendingInfo(nonce: String): String = ""
    override fun shizukuResolve(nonce: String, allowed: Boolean, onetime: Boolean) {}
    override fun shizukuListClients(): String = "[]"
    override fun shizukuSetAllowed(uid: Int, allowed: Boolean) {}
    override fun shizukuForget(uid: Int) {}
    override fun shizukuResendBinders() {}

    // Clipboard access is for Voltless's own clipboard sync only -- never handed to a granted
    // third-party app, whatever scope it holds, since that would let any app with a grant read
    // every other app's clipboard in the background.
    override fun getClipboardText(): String = "FAILED: access denied"
    override fun setClipboardText(text: String): String = "FAILED: access denied"
}
