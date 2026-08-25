package com.turingmirror.rvcmobile.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

object UdpPacket {
    private val MAGIC = byteArrayOf('R'.code.toByte(), 'V'.code.toByte(), 'C'.code.toByte(), 'M'.code.toByte())
    const val VERSION: Byte = 1
    const val TYPE_AUDIO_IN = 0
    const val TYPE_AUDIO_OUT = 1
    const val TYPE_PING = 2
    const val TYPE_PONG = 3
    const val HEADER_SIZE = 22

    data class Packet(val type: Int, val seq: Int, val session: Int, val tsMs: Long, val payload: ByteArray)

    fun pack(type: Int, seq: Int, session: Int, tsMs: Long, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size)
        buf.order(ByteOrder.BIG_ENDIAN)
        buf.put(MAGIC)
        buf.put(VERSION)
        buf.put(type.toByte())
        buf.putInt(seq)
        buf.putInt(session)
        buf.putLong(tsMs)
        buf.put(payload)
        return buf.array()
    }

    fun unpack(data: ByteArray, len: Int): Packet? {
        if (len < HEADER_SIZE) return null
        val buf = ByteBuffer.wrap(data, 0, len)
        buf.order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4)
        buf.get(magic)
        if (!magic.contentEquals(MAGIC)) return null
        if (buf.get() != VERSION) return null
        val type = buf.get().toInt()
        val seq = buf.int
        val session = buf.int
        val ts = buf.long
        val payload = ByteArray(len - HEADER_SIZE)
        buf.get(payload)
        return Packet(type, seq, session, ts, payload)
    }
}
