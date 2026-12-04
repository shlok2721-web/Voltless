package com.voltless.priv.starter

import sun.security.x509.AlgorithmId
import sun.security.x509.CertificateAlgorithmId
import sun.security.x509.CertificateExtensions
import sun.security.x509.CertificateIssuerName
import sun.security.x509.CertificateSerialNumber
import sun.security.x509.CertificateSubjectName
import sun.security.x509.CertificateValidity
import sun.security.x509.CertificateVersion
import sun.security.x509.CertificateX509Key
import sun.security.x509.KeyIdentifier
import sun.security.x509.PrivateKeyUsageExtension
import sun.security.x509.SubjectKeyIdentifierExtension
import sun.security.x509.X500Name
import sun.security.x509.X509CertImpl
import sun.security.x509.X509CertInfo
import java.security.KeyPair
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Random

/**
 * Mints the self-signed certificate AbsAdbConnectionManager needs to present during the adb TLS
 * handshake, following the recipe in libadb-android's own README (the `sun-security-android`
 * dependency added in app/build.gradle.kts is a portable, non-hidden-API port of these classes,
 * not Android's restricted internal ones).
 */
object CertGenerator {
    private const val SUBJECT = "CN=Voltless"
    private const val ALGORITHM_NAME = "SHA512withRSA"
    private const val VALIDITY_MS = 86_400_000L * 365 * 10 // 10 years; re-pairing already resets this

    fun selfSigned(keyPair: KeyPair): X509Certificate {
        val publicKey: PublicKey = keyPair.public
        val notBefore = Date()
        val notAfter = Date(notBefore.time + VALIDITY_MS)

        val extensions = CertificateExtensions().apply {
            set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
            set(
                "SubjectKeyIdentifier",
                SubjectKeyIdentifierExtension(KeyIdentifier(publicKey).identifier)
            )
        }
        val x500Name = X500Name(SUBJECT)
        val validity = CertificateValidity(notBefore, notAfter)

        val info = X509CertInfo().apply {
            set("version", CertificateVersion(2))
            set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
            set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(ALGORITHM_NAME)))
            set("subject", CertificateSubjectName(x500Name))
            set("key", CertificateX509Key(publicKey))
            set("validity", validity)
            set("issuer", CertificateIssuerName(x500Name))
            set("extensions", extensions)
        }

        val unsigned = X509CertImpl(info)
        unsigned.sign(keyPair.private, ALGORITHM_NAME)
        return unsigned
    }
}
