package com.turingmirror.rvcmobile.service

import android.app.*
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.turingmirror.rvcmobile.R
import com.turingmirror.rvcmobile.MainActivity
import com.turingmirror.rvcmobile.audio.AudioEngine
import com.turingmirror.rvcmobile.net.BridgeClient
import com.turingmirror.rvcmobile.net.ConnState
import com.turingmirror.rvcmobile.vm.ModuleBroker
import com.turingmirror.rvcmobile.vm.ShizukuVirtualMic
import android.content.Context
import kotlinx.coroutines.*

object MobileSession {
    val audio = AudioEngine()
    var broker: ModuleBroker? = null
    var shizuku: ShizukuVirtualMic? = null
    val client = BridgeClient { pcm -> audio.enqueue(pcm); broker?.publish(pcm); shizuku?.offer(pcm) }
    @Volatile var active = false
    fun useShizuku(context: Context, enabled: Boolean) {
        shizuku?.stop(); shizuku = null
        if (enabled) shizuku = ShizukuVirtualMic(context) {client.error.value=it}.also {it.start()}
    }
}

class VcForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        MobileSession.active = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("voice", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val pending = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, VcForegroundService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1, NotificationCompat.Builder(this, "voice").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name)).setContentText(getString(R.string.state_connected))
            .setContentIntent(pending).addAction(0, getString(R.string.action_disconnect), stop).setOngoing(true).build())
        scope.launch {
            MobileSession.client.state.collect { state ->
                if (state == ConnState.ERROR) {
                    MobileSession.audio.stop()
                    MobileSession.broker?.stop(); MobileSession.broker = null
                    MobileSession.shizuku?.stop(); MobileSession.shizuku = null
                    stopSelf()
                }
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { MobileSession.client.disconnect(); stopSelf(); return START_NOT_STICKY }
        scope.launch {
            try {
                MobileSession.broker?.stop()
                MobileSession.broker = ModuleBroker(applicationContext).also { it.start() }
                MobileSession.audio.start(applicationContext, {MobileSession.client.fail(it)}) { MobileSession.client.send(it) }
                if (getSharedPreferences("mobile",0).getBoolean("shizuku",false)) {
                    withContext(Dispatchers.Main) { MobileSession.useShizuku(applicationContext, true) }
                }
                MobileSession.client.connect(intent?.getStringExtra("host") ?: "", intent?.getStringExtra("token") ?: "")
            } catch (e: Exception) { MobileSession.client.fail(e.message ?: "connection_failed"); stopSelf() }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        scope.cancel()
        MobileSession.audio.stop()
        MobileSession.broker?.stop(); MobileSession.broker = null
        MobileSession.shizuku?.stop(); MobileSession.shizuku = null
        if (MobileSession.client.state.value != ConnState.ERROR) MobileSession.client.disconnect()
        MobileSession.active = false
        super.onDestroy()
    }
}
