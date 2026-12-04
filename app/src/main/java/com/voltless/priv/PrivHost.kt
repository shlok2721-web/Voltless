package com.voltless.priv

import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Holds the one live connection to PrivServer that this app process currently has, however it
 * got here (root starter spawned it just now, or PrivServerReceiver caught the handoff broadcast
 * after a wireless-adb-started server called home). Both ShizukuBridge (first-party calls) and
 * PrivProvider (building wrappers for granted third-party apps) read from here; neither binds to
 * the server directly themselves.
 */
object PrivHost {
    enum class State { NONE, CONNECTED, STALE }

    @Volatile var service: IPrivService? = null
        private set

    val state = MutableStateFlow(State.NONE)

    /** Set once per "Setup privilege" run so a stray broadcast from an old run is ignored. */
    @Volatile var currentToken: String? = null

    private val deathRecipient = IBinder.DeathRecipient { clear() }

    @Synchronized
    fun attach(binder: IBinder) {
        runCatching { service?.asBinder()?.unlinkToDeath(deathRecipient, 0) }
        val svc = IPrivService.Stub.asInterface(binder)
        service = svc
        runCatching { binder.linkToDeath(deathRecipient, 0) }
        state.value = State.CONNECTED
    }

    @Synchronized
    fun clear() {
        service = null
        state.value = State.NONE
    }

    fun isAlive(): Boolean = service?.asBinder()?.isBinderAlive == true
}
