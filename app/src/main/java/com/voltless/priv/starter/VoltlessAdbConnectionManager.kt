package com.voltless.priv.starter

import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.PrivateKey
import java.security.cert.Certificate

/**
 * libadb-android asks you to subclass AbsAdbConnectionManager and supply the key/certificate
 * yourself (see its README) rather than generating one internally, so this is that subclass,
 * backed by whatever PrivKeyStore currently holds. A fresh identity (and therefore a fresh
 * pairing) is only minted the first time AdbPairingStarter calls PrivKeyStore.generateAndStore;
 * after that this always loads the same one.
 *
 * CHECK: `io.github.muntashirakon.adb.AbsAdbConnectionManager` is the package this class lives in
 * per the library's GitHub source tree at the time of writing — confirm against the pinned
 * version if the import doesn't resolve.
 */
class VoltlessAdbConnectionManager private constructor(
    private val identity: AdbIdentity,
) : AbsAdbConnectionManager() {

    init {
        setApi(Build.VERSION.SDK_INT)
    }

    override fun getPrivateKey(): PrivateKey = identity.keyPair.private
    override fun getCertificate(): Certificate = identity.certificate
    override fun getDeviceName(): String = "Voltless"

    companion object {
        @Volatile private var instance: VoltlessAdbConnectionManager? = null

        /** [identity] should come from PrivKeyStore — generated once, loaded every time after. */
        fun getInstance(identity: AdbIdentity): VoltlessAdbConnectionManager =
            instance ?: synchronized(this) {
                instance ?: VoltlessAdbConnectionManager(identity).also { instance = it }
            }

        /** Forces a new instance next time, e.g. after PrivKeyStore.generateAndStore() replaces the identity. */
        fun reset() {
            synchronized(this) { instance = null }
        }
    }
}
