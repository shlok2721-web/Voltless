package com.voltless.priv.starter

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Mints the self-signed certificate AbsAdbConnectionManager needs to present during the adb TLS
 * handshake. Uses BouncyCastle (bcpkix) because the platform's sun.security.x509 classes are not
 * available to Android apps.
 */
object CertGenerator {
    private const val SUBJECT = "CN=Voltless"
    private const val ALGORITHM_NAME = "SHA512withRSA"
    private const val VALIDITY_MS = 86_400_000L * 365 * 10 // 10 years; re-pairing already resets this

    fun selfSigned(keyPair: KeyPair): X509Certificate {
        val notBefore = Date()
        val notAfter = Date(notBefore.time + VALIDITY_MS)
        val name = X500Name(SUBJECT)
        val serial = BigInteger.valueOf(System.currentTimeMillis())

        val builder = JcaX509v3CertificateBuilder(
            name, serial, notBefore, notAfter, name, keyPair.public
        )
        val signer = JcaContentSignerBuilder(ALGORITHM_NAME).build(keyPair.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }
}
