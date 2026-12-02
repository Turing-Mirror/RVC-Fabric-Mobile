package com.turingmirror.rvcmobile.net

import androidx.annotation.Keep
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient

/** Trust the invitation's CA key, then perform normal PKIX and hostname checks. */
class InstanceTrustManager(fingerprint: String) : X509TrustManager {
    private val pin = decodeFingerprint(fingerprint)
    @Volatile private var authority: X509Certificate? = null

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        if (chain.isEmpty()) throw CertificateException("certificate_invalid")
        val ca = (chain.asList() + listOfNotNull(authority)).firstOrNull {
            MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(it.publicKey.encoded))
        } ?: throw CertificateException("certificate_invalid")
        if (ca.basicConstraints < 0) throw CertificateException("certificate_invalid")
        ca.checkValidity()
        ca.verify(ca.publicKey)
        chain.forEach { it.checkValidity() }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("instance", ca)
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        factory.trustManagers.filterIsInstance<X509TrustManager>().single().checkServerTrusted(chain, authType)
        authority = ca
    }

    // Android's X509TrustManagerExtensions uses this overload when cleaning a chain.
    // OkHttp's default hostname verifier remains enabled on every transport.
    @Keep
    @Suppress("UNUSED_PARAMETER")
    fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, host: String): List<X509Certificate> {
        checkServerTrusted(chain, authType)
        return chain.asList()
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("client_certificate_unsupported")
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = listOfNotNull(authority).toTypedArray()

    companion object {
        fun decodeFingerprint(value: String): ByteArray {
            val bytes = runCatching { Base64.getDecoder().decode(value) }.getOrNull()
            require(bytes != null && bytes.size == 32 && Base64.getEncoder().encodeToString(bytes) == value) { "pairing_invalid" }
            return bytes
        }
    }
}

object InstanceTransport {
    private val pinned = ConcurrentHashMap<Pair<String, String>, OkHttpClient>()
    private fun builder() = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
    val legacy: OkHttpClient by lazy { builder().build() }

    fun client(instance: String, version: Int, fingerprint: String): OkHttpClient {
        if (version == 1) return legacy
        require(version == 2) { "protocol_mismatch" }
        return pinned.getOrPut(instance to fingerprint) {
            val trust = InstanceTrustManager(fingerprint)
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            builder().sslSocketFactory(tls.socketFactory, trust)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS)).build()
        }
    }
}

fun connectionError(error: Throwable): String =
    if (generateSequence(error) { it.cause }.any { it is CertificateException || it is javax.net.ssl.SSLException })
        "certificate_invalid" else "connection_failed"
