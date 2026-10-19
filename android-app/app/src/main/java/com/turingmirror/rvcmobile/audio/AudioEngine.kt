package com.turingmirror.rvcmobile.audio

import android.annotation.SuppressLint
import android.media.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class AudioEngine {
    private val running = AtomicBoolean(false)
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private val playback = ArrayBlockingQueue<ShortArray>(100)
    @Volatile var monitor = false
    @Volatile var recording = false
    private val recordingBytes = ByteArrayOutputStream()

    @SuppressLint("MissingPermission")
    fun start(onError: (String) -> Unit, onFrame: (ShortArray) -> Unit) {
        if (running.get()) return
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        require(min > 0)
        val input = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, FRAME * 4))
        if (input.state != AudioRecord.STATE_INITIALIZED) { input.release(); error("microphone_failed") }
        val output = AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, FRAME * 4), AudioTrack.MODE_STREAM)
        record = input; track = output
        running.set(true)
        try { input.startRecording(); output.play() } catch (e: Exception) { stop(); throw e }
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
                    if (monitor) output.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                }
            } catch (_: InterruptedException) { } catch (e: Exception) {
                if (running.getAndSet(false)) onError(e.message ?: "monitor_failed")
            }
        }, "mobile-monitor").also { it.start() }
    }

    fun enqueue(pcm: ShortArray) {
        if (!playback.offer(pcm)) { playback.clear(); playback.offer(pcm) }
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
        running.set(false); recording = false
        runCatching { record?.stop() }
        captureThread?.interrupt(); playbackThread?.interrupt()
        captureThread?.join(1000); playbackThread?.join(1000)
        record?.release(); record = null
        runCatching { track?.stop() }; track?.release(); track = null
        playback.clear()
    }

    companion object { const val RATE = 48000; const val FRAME = 960 }
}
