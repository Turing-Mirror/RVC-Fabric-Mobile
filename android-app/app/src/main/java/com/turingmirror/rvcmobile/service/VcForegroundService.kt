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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

object MobileSession {
    val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val lifecycleLock = Mutex()
    var owner: VcForegroundService? = null
    val audio = AudioEngine()
    @Volatile var broker: ModuleBroker? = null
    @Volatile var shizuku: ShizukuVirtualMic? = null
    val client = BridgeClient { pcm -> audio.enqueue(pcm); broker?.publish(pcm); shizuku?.offer(pcm) }
    val microphone = MutableStateFlow(false)
    var active: Boolean
        get() = microphone.value
        set(value) { microphone.value = value }
    var preferences: android.content.SharedPreferences? = null
    init {
        client.phoneStatus = {
            JSONObject().put("microphone_ready", active).put("monitor", audio.monitoring.value)
                .put("root", active && preferences?.getBoolean("inject", false) == true).put("shizuku", shizuku != null)
        }
    }
    fun useShizuku(context: Context, enabled: Boolean) {
        shizuku?.stop(); shizuku = null
        if (enabled) shizuku = ShizukuVirtualMic(context) {client.error.value=it}.also {it.start()}
    }
}

class VcForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var startJob: Job? = null
    @Volatile private var destroyed = false
    private var keepConnection = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("voice", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val pending = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, VcForegroundService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, "voice").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name)).setContentText(getString(R.string.state_connecting))
            .setContentIntent(pending).addAction(0, getString(R.string.action_disconnect), stop).setOngoing(true)
        startForeground(1, notification.build())
        scope.launch {
            MobileSession.client.state.collect { state ->
                val label = when (state) {
                    ConnState.RUNNING -> R.string.state_running
                    ConnState.CONNECTED -> R.string.state_connected
                    ConnState.CONNECTING -> R.string.state_connecting
                    ConnState.ERROR -> R.string.state_error
                    else -> R.string.state_idle
                }
                runCatching { getSystemService(NotificationManager::class.java).notify(1, notification.setContentText(getString(label)).build()) }
                if (state == ConnState.ERROR) {
                    stopSelf()
                }
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { MobileSession.client.disconnect(); stopSelf(); return START_NOT_STICKY }
        keepConnection = intent?.getBooleanExtra("keep_connection", false) == true
        startJob?.cancel()
        startJob = MobileSession.lifecycleScope.launch {
          MobileSession.lifecycleLock.withLock {
            if (destroyed) return@withLock
            try {
                MobileSession.owner = this@VcForegroundService
                MobileSession.broker?.stop()
                MobileSession.audio.stop()
                MobileSession.shizuku?.stop(); MobileSession.shizuku = null
                MobileSession.broker = ModuleBroker(applicationContext).also { it.start() }
                MobileSession.audio.start(applicationContext, {MobileSession.client.fail(it)}) { MobileSession.client.send(it) }
                if (getSharedPreferences("mobile",0).getBoolean("shizuku",false)) {
                    withContext(Dispatchers.Main) { MobileSession.useShizuku(applicationContext, true) }
                }
                if (!keepConnection) MobileSession.client.connect(intent?.getStringExtra("host") ?: "", intent?.getStringExtra("token") ?: "")
                MobileSession.active = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { MobileSession.client.fail(e.message ?: "connection_failed"); stopSelf() }
          }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        destroyed = true; startJob?.cancel()
        scope.cancel()
        MobileSession.lifecycleScope.launch {
            MobileSession.lifecycleLock.withLock {
                if (MobileSession.owner === this@VcForegroundService) {
                    MobileSession.audio.stop()
                    MobileSession.broker?.stop(); MobileSession.broker = null
                    MobileSession.shizuku?.stop(); MobileSession.shizuku = null
                    if (!keepConnection && MobileSession.client.state.value != ConnState.ERROR) MobileSession.client.disconnect()
                    MobileSession.active = false; MobileSession.owner = null
                }
            }
        }
        super.onDestroy()
    }
}
