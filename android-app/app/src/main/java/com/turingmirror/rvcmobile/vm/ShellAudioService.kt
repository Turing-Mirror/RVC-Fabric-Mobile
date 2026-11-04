package com.turingmirror.rvcmobile.vm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Looper
import java.util.concurrent.ArrayBlockingQueue

/** Created by Shizuku as shell (or root). AudioPolicy lifetime stays in this process. */
class ShellAudioService : IShellAudio.Stub() {
    private val queues = mutableListOf<ArrayBlockingQueue<ShortArray>>()
    @Volatile private var running = false
    private val workers = mutableListOf<Thread>()
    private val tracks = mutableListOf<AudioTrack>()
    private var manager: AudioManager? = null
    private var policy: Any? = null

    @Synchronized override fun startAudio(presets: IntArray): String {
        stopAudio()
        if (Build.VERSION.SDK_INT < 33) return "android_13_required"
        return try {
            if (Looper.myLooper() == null) Looper.prepare()
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getDeclaredMethod("currentActivityThread").invoke(null)
                ?: at.getDeclaredMethod("systemMain").invoke(null)
            val ctx = at.getDeclaredMethod("getSystemContext").invoke(thread) as Context
            val audio = ctx.getSystemService(AudioManager::class.java)
            val ruleType = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderType = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val mixType = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBuilderType = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val policyBuilderType = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val builder = policyBuilderType.getConstructor(Context::class.java).newInstance(ctx)
            val format = AudioFormat.Builder().setSampleRate(48000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            val mixes = presets.distinct().map { preset ->
                // MIC is reserved for the client's actual microphone capture.
                require(preset in setOf(5, 6, 7)) { "invalid_capture_preset" }
                val attrBuilder = AudioAttributes.Builder()
                AudioAttributes.Builder::class.java.getDeclaredMethod("setCapturePreset", Int::class.javaPrimitiveType)
                    .invoke(attrBuilder, preset)
                val ruleBuilder = ruleBuilderType.getConstructor().newInstance()
                ruleBuilderType.getDeclaredMethod("setTargetMixRole", Int::class.javaPrimitiveType).invoke(ruleBuilder, 1)
                ruleBuilderType.getDeclaredMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                    .invoke(ruleBuilder, 2, attrBuilder.build())
                val rule = ruleBuilderType.getDeclaredMethod("build").invoke(ruleBuilder)
                val mixBuilder = mixBuilderType.getConstructor(ruleType).newInstance(rule)
                mixBuilderType.getDeclaredMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
                mixBuilderType.getDeclaredMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, 2)
                mixBuilderType.getDeclaredMethod("build").invoke(mixBuilder).also {
                    policyBuilderType.getDeclaredMethod("addMix", mixType).invoke(builder, it)
                }
            }
            val newPolicy = policyBuilderType.getDeclaredMethod("build").invoke(builder)
            val policyType = Class.forName("android.media.audiopolicy.AudioPolicy")
            val result = AudioManager::class.java.getDeclaredMethod("registerAudioPolicy", policyType)
                .invoke(audio, newPolicy) as Int
            check(result == 0) { "audio_policy_denied" }
            manager = audio; policy = newPolicy
            for (mix in mixes) {
                val track = policyType.getDeclaredMethod("createAudioTrackSource", mixType)
                    .invoke(newPolicy, mix) as AudioTrack
                tracks.add(track)
                track.play()
                queues.add(ArrayBlockingQueue(100))
            }
            running = true
            tracks.forEachIndexed { index, track ->
                val frames = queues[index]
                val worker = Thread({
                try {
                    while (running) {
                        val chunk = frames.take()
                        var offset = 0
                        while (offset < chunk.size && running) {
                            val written = track.write(chunk, offset, chunk.size-offset, AudioTrack.WRITE_BLOCKING)
                            if (written <= 0) break
                            offset += written
                        }
                    }
                } catch (_: InterruptedException) { } catch (_: Exception) { running = false }
                }, "shell-audio-$index").also { it.start() }
                workers.add(worker)
            }
            ""
        } catch (e: Throwable) {
            stopAudio()
            (e.cause ?: e).message ?: "audio_policy_unavailable"
        }
    }

    @Synchronized override fun offer(bytes: ByteArray) {
        if (!running || bytes.size != 1920) return
        val pcm = ShortArray(960)
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        queues.forEach { frames -> if (!frames.offer(pcm)) { frames.clear(); frames.offer(pcm) } }
    }
    @Synchronized override fun stopAudio() {
        running = false
        tracks.forEach { runCatching { it.pause(); it.flush() } }
        workers.forEach {it.interrupt()}; workers.forEach {it.join(1000)}; workers.clear()
        tracks.forEach { it.release() }; tracks.clear(); queues.clear()
        policy?.let { p -> runCatching {
            AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicy", p.javaClass).invoke(manager, p)
        } }
        policy = null; manager = null
    }
    override fun destroy() { stopAudio(); kotlin.system.exitProcess(0) }
}
