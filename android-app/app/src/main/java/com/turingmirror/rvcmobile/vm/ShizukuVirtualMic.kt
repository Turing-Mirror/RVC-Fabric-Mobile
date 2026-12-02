package com.turingmirror.rvcmobile.vm

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import rikka.shizuku.Shizuku

/** Optional shell backend. Independent of the LSPosed root backend. */
class ShizukuVirtualMic(context: Context, private val onError: (String) -> Unit, private val onReady: (Boolean) -> Unit = {}) {
    private val ctx = context.applicationContext
    @Volatile private var shell: IShellAudio? = null
    @Volatile private var active = false
    private var bound = false
    private val args = Shizuku.UserServiceArgs(ComponentName(ctx, ShellAudioService::class.java))
        .daemon(false).tag("fabric-audio").processNameSuffix("audio_injector").version(3)
    private val permission = Shizuku.OnRequestPermissionResultListener { request, grant ->
        if (active && request == 720 && grant == PackageManager.PERMISSION_GRANTED) bind()
        else if (request == 720) onError("shizuku_permission_denied")
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!active) return
            val remote = IShellAudio.Stub.asInterface(binder)
            Thread({
                val error = runCatching { remote?.startAudio(intArrayOf(5, 6, 7)) ?: "shizuku_disconnected" }
                    .getOrElse { it.message ?: "shizuku_disconnected" }
                if (!active) { runCatching { remote?.stopAudio() }; return@Thread }
                if (error.isNotEmpty()) onError("shizuku: $error") else { shell = remote; onReady(true) }
            }, "shizuku-start").start()
        }
        override fun onServiceDisconnected(name: ComponentName?) { shell = null; bound = false; if (active) { onReady(false); onError("shizuku_disconnected") } }
    }
    fun isShizukuAvailable() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    fun start() {
        if (active) return
        if (Build.VERSION.SDK_INT < 33) { onError("android_13_required"); return }
        if (!isShizukuAvailable()) { onError("shizuku_not_running"); return }
        active = true
        Shizuku.addRequestPermissionResultListener(permission)
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bind()
        else Shizuku.requestPermission(720)
    }
    private fun bind() {
        if (bound || !active) return
        runCatching { Shizuku.bindUserService(args, connection); bound = true }
            .onFailure { onError(it.message ?: "shizuku_bind_failed") }
    }
    fun offer(pcm: ShortArray) {
        val remote = shell ?: return
        val bytes = java.nio.ByteBuffer.allocate(pcm.size*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(pcm)
        runCatching { remote.offer(bytes.array()) }.onFailure { shell = null; if (active) { onReady(false); onError("shizuku_disconnected") } }
    }
    fun stop() {
        active = false
        Shizuku.removeRequestPermissionResultListener(permission)
        runCatching { shell?.stopAudio() }
        if (bound) runCatching { Shizuku.unbindUserService(args, connection, true) }
        bound = false; shell = null
    }
}
