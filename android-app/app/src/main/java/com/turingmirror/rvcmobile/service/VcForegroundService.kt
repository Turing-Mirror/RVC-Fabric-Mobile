package com.turingmirror.rvcmobile.service

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.turingmirror.rvcmobile.R
import com.turingmirror.rvcmobile.MainActivity
import com.turingmirror.rvcmobile.audio.AudioDemand
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

class VcForegroundService : Service() {
    private var destroyed = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("voice", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
    }
    private fun foreground(demand: AudioDemand) {
        val pending = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, VcForegroundService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, "voice").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name)).setContentText(getString(R.string.state_running))
            .setContentIntent(pending).addAction(0, getString(R.string.action_disconnect), stop).setOngoing(true).build()
        val types = (if (demand.capture) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
            (if (demand.monitor || demand.injection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, types) else startForeground(1, notification)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { MobileSession.client.disconnect(); stopSelf(); return START_NOT_STICKY }
        val demand = MobileSession.demand
        if (!demand.foreground) { stopSelf(); return START_NOT_STICKY }
        foreground(demand)
        MobileSession.lifecycleScope.launch {
            MobileSession.lifecycleLock.withLock {
                if (destroyed) return@withLock
                MobileSession.owner = this@VcForegroundService
                MobileSession.applyAudioDemand()
                updatePlaybackState()
            }
        }
        return START_NOT_STICKY
    }
    fun updatePlaybackState() {
        val actual = AudioDemand(MobileSession.active, MobileSession.audio.monitoring.value,
            MobileSession.injection.value || MobileSession.injectionStarting)
        if (!actual.foreground) stopSelf() else foreground(actual)
    }
    override fun onDestroy() {
        destroyed = true
        MobileSession.lifecycleScope.launch {
            MobileSession.lifecycleLock.withLock {
                if (MobileSession.owner === this@VcForegroundService) {
                    MobileSession.stopAudioResources()
                    MobileSession.owner = null
                }
            }
        }
        super.onDestroy()
    }
}
