package com.turingmirror.rvcmobile.audio

data class AudioDemand(val capture: Boolean = false, val monitor: Boolean = false, val injection: Boolean = false) {
    val foreground: Boolean get() = capture || monitor || injection
}

/** Each port owns one resource; failure or removal of one never restarts the others. */
class AudioLifecycle(private val ports: Ports) {
    interface Ports {
        fun capture(enabled: Boolean)
        fun monitor(enabled: Boolean)
        fun injection(enabled: Boolean)
    }
    var demand = AudioDemand(); private set
    fun apply(next: AudioDemand) {
        val previous = demand
        demand = next
        if (previous.capture != next.capture) ports.capture(next.capture)
        if (previous.monitor != next.monitor) ports.monitor(next.monitor)
        if (previous.injection != next.injection) ports.injection(next.injection)
    }
    fun disconnect() = apply(AudioDemand())
}
