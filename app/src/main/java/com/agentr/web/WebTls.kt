package com.agentr.web

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.security.auth.x500.X500Principal

/**
 * The HTTPS identity of the web remote: an EC key in the Android Keystore with a self-signed certificate, created the
 * first time and kept (so the browser's exception stays valid). Browsers warn once; the user accepts it by hand.
 */
object WebTls {
    private const val ALIAS = "agentr_web_tls"

    fun sslContext(): SSLContext {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(ALIAS)) generate()
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, null)
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    /** SHA-256 fingerprint of the certificate, to compare with what the browser shows. */
    fun fingerprint(): String? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val cert = ks.getCertificate(ALIAS) ?: return null
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }
    }.getOrNull()

    private fun generate() {
        val from = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }.time
        val to = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }.time
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_NONE)
                    .setCertificateSubject(X500Principal("CN=Agentr"))
                    .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                    .setCertificateNotBefore(from)
                    .setCertificateNotAfter(to)
                    .build(),
            )
        }.generateKeyPair()
    }
}
