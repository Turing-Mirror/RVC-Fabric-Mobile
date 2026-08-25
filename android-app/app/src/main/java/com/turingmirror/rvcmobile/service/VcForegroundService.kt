package com.turingmirror.rvcmobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.turingmirror.rvcmobile.R
import com.turingmirror.rvcmobile.audio.AudioEngine
import com.turingmirror.rvcmobile.net.BridgeClient

class VcForegroundService : Service() {

    private var client: BridgeClient? = null
    private var audio: AudioEngine? = null

    override fun onBind(intent: Intent?): IBinder? {
        return VcBinder()
    }

    inner class VcBinder : android.os.Binder() {
        fun client(): BridgeClient? = client
        fun audio(): AudioEngine? = audio
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
    }

    fun startSession(host: String, token: String) {
        if (client != null) return
        audio = AudioEngine()
        client = BridgeClient { pcm -> audio?.enqueueForPlayback(pcm) }
        audio?.startPlayback()
        audio?.startCapture { frame -> client?.sendMicFrame(frame) }
        client?.connect(host, token)
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val n: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.state_running))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, n)
    }

    override fun onDestroy() {
        client?.disconnect()
        audio?.stop()
        client = null
        audio = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "vc_session"
        private const val NOTIFICATION_ID = 1
    }
}
