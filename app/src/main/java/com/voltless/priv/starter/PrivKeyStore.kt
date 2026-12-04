package com.voltless.priv.starter

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AdbIdentity(val keyPair: java.security.KeyPair, val certificate: X509Certificate)

/**
 * Stores the adb key pair used for wireless-debugging pairing/connect. The RSA private key
 * itself is generated in software (adb's wire protocol needs the raw key material to sign the
 * auth challenge, so it can't live inside AndroidKeyStore the normal non-exportable way) but is
 * immediately wrapped with an AndroidKeyStore-backed AES-GCM key before it ever touches disk, so
 * the on-disk blob is useless without this device's Keystore. Same pattern Prefs.kt already uses
 * for the manual hotspot password (see SecretBox there).
 */
object PrivKeyStore {
    private const val WRAP_KEY_ALIAS = "voltless_priv_adb_wrap_key"
    private const val PREFS = "voltless_priv_adb"
    private const val KEY_PRIVATE = "adb_private_key"
    private const val KEY_PUBLIC = "adb_public_key"
    private const val KEY_IV = "adb_key_iv"
    private const val KEY_CERT = "adb_certificate" // not secret, stored alongside in plain base64

    private fun wrapKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(WRAP_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(WRAP_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    /**
     * Generates a fresh 2048-bit RSA key pair plus the self-signed certificate
     * AbsAdbConnectionManager needs (see CertGenerator), and stores both, replacing any previous
     * identity — which means a device paired under the old identity will need to be re-paired.
     */
    fun generateAndStore(context: Context): AdbIdentity {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val certificate = CertGenerator.selfSigned(pair)
        store(context, pair, certificate)
        return AdbIdentity(pair, certificate)
    }

    fun store(context: Context, pair: java.security.KeyPair, certificate: X509Certificate) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, wrapKey()) }
        val privateCt = cipher.doFinal(pair.private.encoded)
        val iv = cipher.iv
        // Public key and certificate don't need secrecy, kept alongside for convenience.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PRIVATE, Base64.encodeToString(privateCt, Base64.NO_WRAP))
            .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
            .putString(KEY_PUBLIC, Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP))
            .putString(KEY_CERT, Base64.encodeToString(certificate.encoded, Base64.NO_WRAP))
            .apply()
    }

    fun load(context: Context): AdbIdentity? {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val privB64 = sp.getString(KEY_PRIVATE, null) ?: return null
        val ivB64 = sp.getString(KEY_IV, null) ?: return null
        val pubB64 = sp.getString(KEY_PUBLIC, null) ?: return null
        val certB64 = sp.getString(KEY_CERT, null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
            }
            val privBytes = cipher.doFinal(Base64.decode(privB64, Base64.NO_WRAP))
            val pubBytes = Base64.decode(pubB64, Base64.NO_WRAP)
            val factory = java.security.KeyFactory.getInstance("RSA")
            val private = factory.generatePrivate(java.security.spec.PKCS8EncodedKeySpec(privBytes))
            val public = factory.generatePublic(java.security.spec.X509EncodedKeySpec(pubBytes))
            val certBytes = Base64.decode(certB64, Base64.NO_WRAP)
            val certificate = java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(certBytes.inputStream()) as X509Certificate
            AdbIdentity(java.security.KeyPair(public, private), certificate)
        } catch (_: Throwable) {
            null
        }
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun hasStoredKey(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_PRIVATE)
}
