package com.turingmirror.rvcmobile.net

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.util.Base64
import java.util.UUID

class InstanceTransportTest {
    private fun ca() = HeldCertificate.Builder().certificateAuthority(1).commonName("instance").build()
    private fun pin(ca: HeldCertificate) = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(ca.certificate.publicKey.encoded))
    private fun leaf(ca: HeldCertificate, host: String = "127.0.0.1") = HeldCertificate.Builder().commonName(host)
        .addSubjectAlternativeName(host).signedBy(ca).build()

    @Test fun pinnedCaIsSharedForPairingControlAudioAndFiles() {
        val ca = ca()
        val leaf = leaf(ca)
        val tls = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(tls.sslSocketFactory(), false); server.start()
            val instance = UUID.randomUUID().toString()
            val client = InstanceTransport.client(instance, 2, pin(ca))
            assertSame(client, InstanceTransport.client(instance, 2, pin(ca)))
            listOf("/v1/pair", "/v1/rpc", "/v1/ws", "/v1/files/result.wav").forEach { path ->
                server.enqueue(MockResponse().setBody("ok"))
                client.newCall(Request.Builder().url(server.url(path)).build()).execute().use { assertEquals("ok", it.body!!.string()) }
                assertEquals(path, server.takeRequest().path)
            }
            client.connectionPool.evictAll()
        }
    }
    @Test fun wrongPinWrongHostnameAndCleartextNeverFallBack() {
        val ca = ca()
        val tls = HandshakeCertificates.Builder().heldCertificate(leaf(ca, "wrong.example"), ca.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(tls.sslSocketFactory(), false); server.start()
            val wrong = InstanceTransport.client(UUID.randomUUID().toString(), 2, pin(ca()))
            assertThrows(java.io.IOException::class.java) { wrong.newCall(Request.Builder().url(server.url("/")).build()).execute() }
            val correct = InstanceTransport.client(UUID.randomUUID().toString(), 2, pin(ca))
            assertThrows(java.io.IOException::class.java) {
                correct.newCall(Request.Builder().url(server.url("/").newBuilder().host("127.0.0.1").build()).build()).execute()
            }
            assertThrows(java.io.IOException::class.java) {
                correct.newCall(Request.Builder().url(server.url("/").newBuilder().scheme("http").build()).build()).execute()
            }
        }
    }
    @Test fun matchingPinDoesNotBypassChainOrValidityChecks() {
        val ca = ca()
        val trusted = InstanceTrustManager(pin(ca))
        trusted.checkServerTrusted(arrayOf(leaf(ca).certificate, ca.certificate), "RSA")
        val now = System.currentTimeMillis()
        val expired = HeldCertificate.Builder().signedBy(ca).validityInterval(now - 200_000, now - 100_000).build()
        assertThrows(CertificateException::class.java) { trusted.checkServerTrusted(arrayOf(expired.certificate, ca.certificate), "RSA") }
        val unrelated = leaf(ca())
        assertThrows(CertificateException::class.java) { trusted.checkServerTrusted(arrayOf(unrelated.certificate, ca.certificate), "RSA") }
        val expiredCa = HeldCertificate.Builder().certificateAuthority(1).validityInterval(now - 200_000, now - 100_000).build()
        assertThrows(CertificateException::class.java) {
            InstanceTrustManager(pin(expiredCa)).checkServerTrusted(arrayOf(leaf(expiredCa).certificate, expiredCa.certificate), "RSA")
        }
    }
}
