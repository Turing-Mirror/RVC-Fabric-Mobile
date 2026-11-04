package com.turingmirror.rvcmobile.audio

import org.junit.Assert.*
import org.junit.Test

class PcmResamplerTest {
    @Test fun preservesUnityRateOrderAcrossRequests() {
        val resampler=PcmResampler()
        var input=0
        val first=List(960) { resampler.next(48000) { (input++).toShort() } }
        val second=List(960) { resampler.next(48000) { (input++).toShort() } }
        assertEquals((0 until 1920).map { it.toShort() },first+second)
    }
    @Test fun interpolatesAndKeepsFractionalPhase() {
        val resampler=PcmResampler(48000)
        var input=0
        val values=List(6) { resampler.next(96000) { ((input++)*100).toShort() } }
        assertEquals(listOf<Short>(0,50,100,150,200,250),values)
        assertEquals(300.toShort(),resampler.next(96000) { ((input++)*100).toShort() })
    }
}
