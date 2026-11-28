package com.tvlink.phone

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object AtvCertStore {

    private const val STORE_FILE = "atv_remote_v2_client.p12"
    private const val ALIAS = "atvremote"
    private val STORE_PASS = "remotetv2026".toCharArray()

    data class ClientCredentials(
        val keyStore: KeyStore,
        val clientCertificate: X509Certificate
    )

    @Volatile
    private var cached: ClientCredentials? = null

    @Synchronized
    fun getOrCreate(context: Context): ClientCredentials {
        cached?.let { return it }
        val file = File(context.applicationContext.filesDir, STORE_FILE)
        if (file.exists()) {
            try {
                val ks = KeyStore.getInstance("PKCS12")
                FileInputStream(file).use { ks.load(it, STORE_PASS) }
                val cert = ks.getCertificate(ALIAS) as? X509Certificate
                if (cert != null) {
                    val creds = ClientCredentials(ks, cert)
                    cached = creds
                    return creds
                }
            } catch (_: Exception) {
                file.delete()
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)
        val notAfter = Date(now + 20L * 365 * 24 * 60 * 60 * 1000)
        val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)
        val dn = X500Name("CN=RemoteTV, O=RemoteTV, OU=Android, C=RU")

        val builder = JcaX509v3CertificateBuilder(
            dn,
            serial,
            notBefore,
            notAfter,
            dn,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val certHolder = builder.build(signer)
        val cert = JcaX509CertificateConverter().getCertificate(certHolder)

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, STORE_PASS)
        ks.setKeyEntry(ALIAS, keyPair.private, STORE_PASS, arrayOf(cert))
        FileOutputStream(file).use { ks.store(it, STORE_PASS) }

        val creds = ClientCredentials(ks, cert)
        cached = creds
        return creds
    }

    fun createSslContext(context: Context): Pair<SSLContext, X509Certificate> {
        val creds = getOrCreate(context)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(creds.keyStore, STORE_PASS)

        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, trustAll, SecureRandom())
        return sslContext to creds.clientCertificate
    }
}
