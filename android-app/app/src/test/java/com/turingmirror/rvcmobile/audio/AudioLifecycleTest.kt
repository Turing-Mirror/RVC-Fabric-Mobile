package com.turingmirror.rvcmobile.audio

import org.junit.Assert.*
import org.junit.Test

class AudioLifecycleTest {
    @Test fun receivingNeverStartsCaptureAndEachOutputHasIndependentLifetime() {
        val events = mutableListOf<String>()
        val lifecycle = AudioLifecycle(object : AudioLifecycle.Ports {
            override fun capture(enabled: Boolean) { events += "capture:$enabled" }
            override fun monitor(enabled: Boolean) { events += "monitor:$enabled" }
            override fun injection(enabled: Boolean) { events += "injection:$enabled" }
        })
        lifecycle.apply(AudioDemand(monitor = true))
        assertEquals(listOf("monitor:true"), events)
        lifecycle.apply(AudioDemand(monitor = true, injection = true))
        assertEquals(listOf("monitor:true", "injection:true"), events)
        lifecycle.apply(AudioDemand(injection = true))
        assertEquals("monitor:false", events.last())
        assertTrue(lifecycle.demand.foreground)
        lifecycle.apply(AudioDemand(capture = true, injection = true))
        assertEquals("capture:true", events.last())
        lifecycle.apply(AudioDemand(capture = true))
        assertEquals("injection:false", events.last())
        lifecycle.disconnect()
        assertEquals("capture:false", events.last())
        assertFalse(lifecycle.demand.foreground)
        val count = events.size
        lifecycle.apply(AudioDemand())
        assertEquals(count, events.size)
    }
}
