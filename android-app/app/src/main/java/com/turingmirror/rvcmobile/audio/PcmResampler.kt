package com.turingmirror.rvcmobile.audio

/** Streaming mono interpolation; phase is retained across socket requests. */
class PcmResampler(private val inputRate: Int = 48000) {
    private var phase = 0.0
    private var first = 0
    private var second = 0
    private var initialized = false
    fun next(outputRate: Int, source: () -> Short): Short {
        require(outputRate > 0)
        if (!initialized) { first = source().toInt(); second = source().toInt(); initialized = true }
        val result = (first + (second-first)*phase).toInt().coerceIn(-32768,32767).toShort()
        phase += inputRate.toDouble()/outputRate
        while (phase >= 1) { first=second; second=source().toInt(); phase-=1 }
        return result
    }
}
