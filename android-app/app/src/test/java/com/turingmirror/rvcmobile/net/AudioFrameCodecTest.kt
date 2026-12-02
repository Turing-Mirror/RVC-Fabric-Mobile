package com.turingmirror.rvcmobile.net

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class AudioFrameCodecTest {
    @Test fun exactHeaderByteOrdersAndAudioGeneration() {
        val codec = AudioFrameCodec().apply { update(Long.MIN_VALUE, 7) }
        val pcm = ShortArray(960) { (it - 480).toShort() }
        val bytes = codec.encode(pcm, 123456)!!
        assertEquals(1960, bytes.size)
        assertArrayEquals(byteArrayOf(82, 86, 67, 65, 2, 0, 0, 0), bytes.copyOfRange(0, 8))
        val header = ByteBuffer.wrap(bytes)
        assertEquals(Long.MIN_VALUE, header.getLong(8)); assertEquals(7, header.getLong(16))
        assertEquals(0, header.getLong(24)); assertEquals(123456, header.getLong(32))
        assertEquals(pcm[0].toInt() and 255, bytes[40].toInt() and 255)
        assertArrayEquals(pcm, codec.decode(bytes))
        assertNull(codec.decode(bytes))
        codec.update(Long.MIN_VALUE, 7)
        assertNull(codec.decode(bytes))
        codec.update(Long.MIN_VALUE, 8)
        assertNull(codec.decode(bytes))
        val next = codec.encode(pcm)!!
        assertEquals(0, ByteBuffer.wrap(next).getLong(24))
        assertArrayEquals(pcm, codec.decode(next))
        codec.update(Long.MIN_VALUE, 7) // Late handshake must not roll back a newer snapshot.
        assertNull(codec.decode(bytes))
    }
    @Test fun rejectsWrongSizeReservedBytesStreamAndOutOfOrderFrames() {
        val codec = AudioFrameCodec().apply { update(42, 9) }
        val good = codec.encode(ShortArray(960))!!
        assertNull(codec.decode(ByteArray(1920)))
        assertNull(codec.decode(good + 0))
        assertNull(codec.decode(good.copyOf().apply { this[7] = 1 }))
        assertNull(codec.decode(good.copyOf().apply { ByteBuffer.wrap(this).putLong(8, 43) }))
        val newer = good.copyOf().apply { ByteBuffer.wrap(this).putLong(24, 12) }
        assertNotNull(codec.decode(newer)); assertNull(codec.decode(good))
    }
}
