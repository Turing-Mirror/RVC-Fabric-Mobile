package com.turingmirror.rvcmobile.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URLEncoder
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer

class PairingTest {
    @Test fun v2RequiresHttpsTlsAndCanonicalCaSpkiFingerprint() {
        val fingerprint = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        fun v2() = invitation().put("version", 2).put("tls", true).put("endpoint", "https://192.168.1.2:8787").put("fingerprint", fingerprint)
        val parsed = PairingInvitation.parse(v2().toString(), 1000)
        assertEquals(2, parsed.version); assertEquals(fingerprint, parsed.fingerprint)
        listOf(v2().put("tls", false), v2().put("endpoint", "http://192.168.1.2:8787"),
            v2().put("fingerprint", "00".repeat(32)), v2().put("fingerprint", fingerprint.trimEnd('='))).forEach {
            assertThrows(IllegalArgumentException::class.java) { PairingInvitation.parse(it.toString(), 1000) }
        }
        assertEquals(1, PairingInvitation.parse(invitation().toString(), 1000).version)
    }
    private fun invitation() = JSONObject().put("kind", "rvc-fabric-pairing").put("version", 1)
        .put("endpoint", "http://192.168.1.2:8787").put("instance", "a".repeat(64))
        .put("ticket", "b".repeat(64)).put("expires_at", 2000).put("name", "电脑")
    @Test fun acceptsDesktopPayloadAndRoundTripsOfflineQr() {
        val uri = "rvcfabric://pair?data=" + URLEncoder.encode(invitation().toString(), "UTF-8")
        val matrix = MultiFormatWriter().encode(uri, BarcodeFormat.QR_CODE, 512, 512)
        val pixels = IntArray(512 * 512) { if (matrix[it % 512, it / 512]) 0xff000000.toInt() else 0xffffffff.toInt() }
        val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(512, 512, pixels)))).text
        val parsed = PairingInvitation.parse(decoded, 1000)
        assertEquals("电脑", parsed.name)
        assertEquals("http://192.168.1.2:8787", parsed.endpoint)
        assertEquals("b".repeat(64), parsed.ticket)
    }
    @Test fun rejectsExpiredUnrelatedAndCredentialBearingPayloads() {
        listOf(invitation().put("expires_at", 1000).toString(),
            invitation().put("endpoint", "http://user:secret@host:8787").toString(),
            invitation().put("version", 9).toString(), invitation().put("kind", "other").toString(),
            invitation().put("ticket", "short").toString(), "https://example.com/pair?data=x").forEach {
            try { PairingInvitation.parse(it, 1000); fail("Accepted invalid invitation") } catch (_: IllegalArgumentException) { }
        }
    }
}
