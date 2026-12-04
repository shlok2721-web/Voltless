package com.voltless.priv

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import java.util.UUID

/**
 * Exported so other apps can reach it (this is the whole point — see the handoff doc's "giving
 * other apps access" section), but it only ever gives out a RestrictedPrivService wrapper, never
 * PrivHost's real binder, and every call is re-checked against AccessStore, not just at grant
 * time. Modelled loosely on Shizuku's own provider contract (a single `call()` method returning
 * the binder in a Bundle) so the shape is familiar, but this is Voltless's own protocol, not a
 * byte-for-byte reimplementation of Shizuku's internal one — a third-party app needs to use the
 * `priv-api` module (or speak this same small `call()` contract) to talk to it, it will not work
 * with an unmodified Shizuku client library.
 */
class PrivProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle()
        if (method != METHOD_REQUEST_ACCESS) {
            result.putString(KEY_STATUS, STATUS_UNKNOWN_METHOD)
            return result
        }

        val ctx = context ?: return result.apply { putString(KEY_STATUS, STATUS_NOT_READY) }
        val packageName = callingPackage
        if (packageName == null) {
            result.putString(KEY_STATUS, STATUS_DENIED)
            return result
        }
        val callingUid = Binder.getCallingUid()

        if (!waitForHost()) {
            result.putString(KEY_STATUS, STATUS_NOT_READY)
            return result
        }

        var grant = AccessStore.lookup(ctx, packageName)
        if (grant == null) {
            grant = askUser(ctx, packageName, callingUid)
        }
        if (grant == null) {
            result.putString(KEY_STATUS, STATUS_DENIED)
            return result
        }

        val wrapper = RestrictedPrivService(ctx, packageName, callingUid)
        result.putBinder(KEY_BINDER, wrapper)
        result.putString(KEY_STATUS, STATUS_GRANTED)
        result.putString(KEY_SCOPE, grant.scope.id)
        return result
    }

    /** Gives a just-launched wireless-adb or root server a moment to attach after setup. */
    private fun waitForHost(): Boolean {
        if (PrivHost.isAlive()) return true
        val deadline = System.currentTimeMillis() + PrivPolicy.ATTACH_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (PrivHost.isAlive()) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun askUser(ctx: android.content.Context, packageName: String, callingUid: Int): GrantedApp? {
        val requestId = UUID.randomUUID().toString()
        val intent = Intent(ctx, com.voltless.priv.ui.ConsentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(com.voltless.priv.ui.ConsentActivity.EXTRA_REQUEST_ID, requestId)
            .putExtra(com.voltless.priv.ui.ConsentActivity.EXTRA_PACKAGE_NAME, packageName)
        ctx.startActivity(intent)

        val decision = ConsentCoordinator.await(requestId, PrivPolicy.CONSENT_TIMEOUT_MS) ?: return null
        if (!decision.approved) return null
        AccessStore.grant(ctx, packageName, decision.scope)
        return AccessStore.lookup(ctx, packageName)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_REQUEST_ACCESS = "requestAccess"
        const val KEY_STATUS = "status"
        const val KEY_BINDER = "binder"
        const val KEY_SCOPE = "scope"
        const val STATUS_GRANTED = "granted"
        const val STATUS_DENIED = "denied"
        const val STATUS_NOT_READY = "not_ready" // Voltless hasn't completed "Setup privilege" yet
        const val STATUS_UNKNOWN_METHOD = "unknown_method"
    }
}
