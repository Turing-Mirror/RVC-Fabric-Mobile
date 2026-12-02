package com.turingmirror.rvcmobile.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioFrameCodec {
    private var identity: Pair<Long, Long>? = null
    private var received: Long? = null
    private var sent = 0L

    @Synchronized fun update(stream: Long, generation: Long) {
        val next = stream to generation
        val old = identity
        if (old?.first == stream && java.lang.Long.compareUnsigned(generation, old.second) < 0) return
        if (old != next) { identity = next; received = null; sent = 0 }
    }

    @Synchronized fun decode(bytes: ByteArray): ShortArray? {
        if (bytes.size != HEADER + SAMPLES * 2 || !bytes.copyOfRange(0, 8).contentEquals(MAGIC)) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val current = identity ?: return null
        if (buffer.getLong(8) != current.first || buffer.getLong(16) != current.second) return null
        val sequence = buffer.getLong(24)
        if (received?.let { java.lang.Long.compareUnsigned(sequence, it) <= 0 } == true) return null
        received = sequence
        return ShortArray(SAMPLES).also { buffer.position(HEADER); buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
    }

    @Synchronized fun encode(samples: ShortArray, timestampMicros: Long = System.currentTimeMillis() * 1000): ByteArray? {
        val current = identity ?: return null
        require(samples.size == SAMPLES)
        val buffer = ByteBuffer.allocate(HEADER + SAMPLES * 2).order(ByteOrder.BIG_ENDIAN)
        buffer.put(MAGIC).putLong(current.first).putLong(current.second).putLong(sent++).putLong(timestampMicros)
        buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        return buffer.array()
    }

    companion object {
        const val HEADER = 40
        const val SAMPLES = 960
        private val MAGIC = byteArrayOf(82, 86, 67, 65, 2, 0, 0, 0)
    }
}
