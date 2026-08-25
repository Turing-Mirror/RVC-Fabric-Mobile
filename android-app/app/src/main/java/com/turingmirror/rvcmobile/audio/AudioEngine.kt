package com.turingmirror.rvcmobile.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

class AudioEngine(
    private val sampleRate: Int = 48000,
    private val frameSamples: Int = 960
) {
    private val running = AtomicBoolean(false)
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private val playQueue = ConcurrentLinkedQueue<ShortArray>()

    @SuppressLint("MissingPermission")
    fun startCapture(onFrame: (ShortArray) -> Unit): Boolean {
        if (running.get()) return true
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false
        record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (record?.state != AudioRecord.STATE_INITIALIZED) {
            record = null
            return false
        }
        running.set(true)
        record?.startRecording()
        Thread({
            val buf = ShortArray(frameSamples)
            while (running.get()) {
                val n = record?.read(buf, 0, frameSamples) ?: -1
                if (n == frameSamples) onFrame(buf.copyOf())
            }
        }, "audio-capture").start()
        return true
    }

    fun startPlayback() {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        track = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, frameSamples * 4),
            AudioTrack.MODE_STREAM
        )
        track?.play()
        Thread({
            while (running.get()) {
                val chunk = playQueue.poll()
                if (chunk != null) {
                    track?.write(chunk, 0, chunk.size)
                } else {
                    track?.write(ShortArray(frameSamples), 0, frameSamples)
                    Thread.sleep(15)
                }
            }
        }, "audio-playback").start()
    }

    fun enqueueForPlayback(pcm: ShortArray) {
        if (playQueue.size < 32) playQueue.offer(pcm)
    }

    fun stop() {
        running.set(false)
        runCatching { record?.stop() }
        record?.release()
        record = null
        runCatching { track?.stop() }
        track?.release()
        track = null
        playQueue.clear()
    }
}
