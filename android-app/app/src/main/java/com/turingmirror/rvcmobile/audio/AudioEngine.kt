package com.turingmirror.rvcmobile.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

class AudioEngine {
    private val running = AtomicBoolean(false)
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private val playback = ArrayBlockingQueue<ShortArray>(100)
    val monitoring = MutableStateFlow(false)
    val inputLevel = MutableStateFlow(0f)
    private val monitorLock = Any()
    private var manager: AudioManager? = null
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.id == track?.preferredDevice?.id }) setMonitoring(false)
        }
    }
    private val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
        val device = routing.routedDevice
        if (monitoring.value && device != null && device.id != track?.preferredDevice?.id) setMonitoring(false)
    }
    @Volatile var recording = false
    private val recordingBytes = ByteArrayOutputStream()

    @SuppressLint("MissingPermission")
    fun start(context: Context, onError: (String) -> Unit, onFrame: (ShortArray) -> Unit) {
        if (running.get()) return
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        require(min > 0)
        val input = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, FRAME * 4))
        if (input.state != AudioRecord.STATE_INITIALIZED) { input.release(); error("microphone_failed") }
        val output = AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, FRAME * 4), AudioTrack.MODE_STREAM)
        record = input; track = output
        manager = context.getSystemService(AudioManager::class.java)
        manager?.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        output.addOnRoutingChangedListener(routingListener, Handler(Looper.getMainLooper()))
        running.set(true)
        try { input.startRecording() } catch (e: Exception) { stop(); throw e }
        captureThread = Thread({
            try {
                while (running.get()) {
                    val buf = ShortArray(FRAME)
                    var offset = 0
                    while (offset < FRAME && running.get()) {
                        val read = input.read(buf, offset, FRAME-offset, AudioRecord.READ_BLOCKING)
                        if (read <= 0) throw IllegalStateException("microphone_failed")
                        offset += read
                    }
                    if (offset == FRAME) {
                        inputLevel.value = kotlin.math.sqrt(buf.sumOf { it.toDouble() * it } / FRAME).toFloat() / 32768f
                        if (recording) synchronized(recordingBytes) {
                            if (recordingBytes.size() < RATE*2*600) {
                                buf.forEach { recordingBytes.write(it.toInt() and 255); recordingBytes.write(it.toInt() shr 8 and 255) }
                            } else recording = false
                        }
                        onFrame(buf)
                    }
                }
            } catch (e: Exception) {
                if (running.getAndSet(false)) onError(e.message ?: "microphone_failed")
            }
        }, "mobile-microphone").also { it.start() }
        playbackThread = Thread({
            try {
                while (running.get()) {
                    val pcm = playback.take()
                    synchronized(monitorLock) {
                        if (monitoring.value) {
                            val preferred = output.preferredDevice
                            val attached = headphones().any { it.id == preferred?.id }
                            val routed = output.routedDevice
                            if (!attached || (routed != null && routed.id != preferred?.id)) {
                                setMonitoring(false)
                            } else {
                                // A preferred route is not a guaranteed route. Only
                                // silence may be written until Android confirms it.
                                val data = if (routed == null) ShortArray(pcm.size) else pcm
                                var offset = 0
                                while (offset < data.size && monitoring.value && running.get()) {
                                    val written = output.write(data, offset, data.size-offset, AudioTrack.WRITE_BLOCKING)
                                    check(written > 0) { "monitor_failed" }
                                    offset += written
                                }
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) { } catch (e: Exception) {
                if (running.getAndSet(false)) onError(e.message ?: "monitor_failed")
            }
        }, "mobile-monitor").also { it.start() }
    }

    fun enqueue(pcm: ShortArray) {
        if (!playback.offer(pcm)) { playback.clear(); playback.offer(pcm) }
    }

    private fun headphones() = manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        ?.filter { MonitorRouting.isHeadphone(it.type) }.orEmpty()

    fun setMonitoring(enabled: Boolean): Boolean = synchronized(monitorLock) {
        val output = track
        if (enabled) {
            val device = headphones().firstOrNull { it.id == output?.routedDevice?.id }
                ?: headphones().firstOrNull()
            if (output == null || device == null || !output.setPreferredDevice(device)) return@synchronized false
            playback.clear()
            output.play()
            monitoring.value = true
        } else {
            monitoring.value = false
            playback.clear()
            runCatching { output?.pause(); output?.flush() }
        }
        true
    }

    fun beginRecording() { synchronized(recordingBytes) { recordingBytes.reset(); recording = true } }
    fun endRecording(): ByteArray = synchronized(recordingBytes) {
        recording = false
        val pcm = recordingBytes.toByteArray()
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(pcm.size+36).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(RATE).putInt(RATE*2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(pcm.size)
        header.array() + pcm
    }

    fun stop() {
        inputLevel.value = 0f
        setMonitoring(false)
        running.set(false); recording = false
        runCatching { record?.stop() }
        captureThread?.interrupt(); playbackThread?.interrupt()
        captureThread?.join(1000); playbackThread?.join(1000)
        record?.release(); record = null
        runCatching { manager?.unregisterAudioDeviceCallback(deviceCallback) }
        track?.removeOnRoutingChangedListener(routingListener)
        runCatching { track?.stop() }; track?.release(); track = null
        manager = null
        playback.clear()
    }

    companion object { const val RATE = 48000; const val FRAME = 960 }
}
