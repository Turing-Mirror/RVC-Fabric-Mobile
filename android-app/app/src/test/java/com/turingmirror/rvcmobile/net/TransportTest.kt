package com.turingmirror.rvcmobile.net

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TransportTest {
    @Test fun addressPortsAndIpv6() {
        assertEquals("http://192.168.1.2:8787/", bridgeAddress(" 192.168.1.2 ").toString())
        assertEquals(80, bridgeAddress("http://host:80").port)
        assertEquals(443, bridgeAddress("https://host").port)
        assertEquals(8787, bridgeAddress("[::1]").port)
        assertEquals(9000, bridgeAddress("http://[::1]:9000/").port)
    }
    @Test fun rejectsMalformedAddressAndEmbeddedCredentials() {
        listOf("", "http://", "http://user:pass@host", "http://host/path", "http://host?key=value").forEach {
            try { bridgeAddress(it); fail(it) } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun importHasBoundedMemoryAndCleansPartialFile() {
        val file = File.createTempFile("fabric-test", ".input")
        try {
            MediaFiles.copy(byteArrayOf(1, 2, 3).inputStream(), file, 3)
            assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
            try { MediaFiles.copy(ByteArray(4).inputStream(), file, 3); fail() } catch (_: IllegalArgumentException) { }
            assertFalse(file.exists())
        } finally { file.delete() }
    }
}
