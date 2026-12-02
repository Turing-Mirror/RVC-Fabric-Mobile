package com.turingmirror.rvcmobile.service

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.turingmirror.rvcmobile.audio.*
import com.turingmirror.rvcmobile.net.*
import com.turingmirror.rvcmobile.vm.ModuleBroker
import com.turingmirror.rvcmobile.vm.ShizukuVirtualMic
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import rikka.shizuku.Shizuku

object MobileSession {
    val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val lifecycleLock = Mutex()
    var owner: VcForegroundService? = null
    val audio = AudioEngine()
    @Volatile var broker: ModuleBroker? = null
    @Volatile var shizuku: ShizukuVirtualMic? = null
    val microphone = MutableStateFlow(false)
    val injection = MutableStateFlow(false)
    val injectionAvailable = MutableStateFlow(false)
    val microphoneInterrupted = MutableStateFlow(false)
    val preparing = MutableStateFlow(false)
    private val operations = Mutex()
    val active: Boolean get() = microphone.value
    var preferences: SharedPreferences? = null
    private var context: Context? = null
    private var captureRequested = false
    private var preparingCapture = false
    private var localRecording = false
    private var legacyMonitor = false
    private var rootGranted = false
    private var shizukuGranted = false
    private var initialized = false
    var injectionStarting = false; private set
    @Volatile var demand = AudioDemand(); private set
    @Volatile private var monitorGain = 1f
    @Volatile private var injectionGain = 1f
    val client = BridgeClient { pcm ->
        audio.enqueue(gain(pcm, monitorGain))
        if (injection.value) {
            val output = gain(pcm, injectionGain)
            broker?.publish(output); shizuku?.offer(output)
        }
    }
    private fun gain(pcm: ShortArray, gain: Float) = if (gain == 1f) pcm else
        ShortArray(pcm.size) { (pcm[it] * gain).toInt().coerceIn(-32768, 32767).toShort() }

    private val resources = AudioLifecycle(object : AudioLifecycle.Ports {
        override fun capture(enabled: Boolean) {
            if (!enabled) { audio.stopCapture(); microphone.value = false; return }
            runCatching {
                audio.startCapture(requireNotNull(context), { message -> lifecycleScope.launch {
                    client.error.value = message; captureRequested = false; preparingCapture = false; localRecording = false
                    microphone.value = false; refreshDemand()
                } }, client::send)
                microphone.value = true
            }.onFailure { microphone.value = false; client.error.value = "microphone_failed" }
        }
        override fun monitor(enabled: Boolean) {
            runCatching { if (!audio.setMonitoring(enabled) && enabled) client.error.value = "monitor_headphones_required" }
                .onFailure { client.error.value = "monitor_failed" }
        }
        override fun injection(enabled: Boolean) {
            val previous = shizuku
            shizuku = null
            previous?.stop()
            broker?.stop(); broker = null
            injection.value = false; injectionStarting = false
            if (!enabled) return
            if (preferences?.getBoolean("inject", false) == true && rootGranted) {
                runCatching { broker = ModuleBroker(requireNotNull(context)).also { it.start() }; injection.value = true }
                    .onFailure { client.error.value = "injection_failed" }
            } else if (preferences?.getBoolean("shizuku", false) == true && shizukuGranted) {
                injectionStarting = true
                val backend = ShizukuVirtualMic(requireNotNull(context), onError = { message -> lifecycleScope.launch {
                    injection.value = false; injectionStarting = false; client.error.value = message; owner?.updatePlaybackState()
                } }, onReady = { ready -> lifecycleScope.launch {
                    injection.value = ready; injectionStarting = false; owner?.updatePlaybackState()
                } })
                shizuku = backend
                runCatching { backend.start() }.onFailure {
                    injectionStarting = false; client.error.value = "shizuku_bind_failed"
                }
                lifecycleScope.launch {
                    delay(10_000)
                    if (shizuku === backend && injectionStarting) {
                        backend.stop(); injectionStarting = false; client.error.value = "shizuku_bind_failed"; owner?.updatePlaybackState()
                    }
                }
            }
        }
    })

    fun initialize(value: Context) {
        context = value.applicationContext
        preferences = value.getSharedPreferences("mobile", 0)
        audio.initialize(value) { message -> lifecycleScope.launch { client.error.value = message; owner?.updatePlaybackState() } }
        if (initialized) return
        initialized = true
        client.phoneStatus = {
            JSONObject().put("microphone_ready", active).put("monitor_ready", audio.monitoring.value).put("injection_ready", injection.value)
                .put("monitor", audio.monitoring.value).put("root", broker != null).put("shizuku", injection.value && shizuku != null)
        }
        client.onDisconnected = {
            if (active && client.isLan.value && client.route().input == RouteInput("mobile", client.deviceId)) microphoneInterrupted.value = true
            captureRequested = false; preparingCapture = false; localRecording = false; legacyMonitor = false
            demand = AudioDemand()
            lifecycleScope.launch { resources.disconnect(); owner?.stopSelf() }
        }
        lifecycleScope.launch { client.sessionSnapshot.collect {
            if (!preparingCapture && client.state.value != ConnState.RUNNING) captureRequested = false
            refreshDemand()
        } }
        lifecycleScope.launch { client.state.collect { refreshDemand() } }
        lifecycleScope.launch { audio.monitoring.collect { owner?.updatePlaybackState() } }
        Shizuku.addRequestPermissionResultListener { request, granted ->
            if (request == 720) lifecycleScope.launch {
                shizukuGranted = granted == PackageManager.PERMISSION_GRANTED
                updateInjectionAvailability()
                if (!shizukuGranted) client.error.value = "shizuku_permission_denied"
            }
        }
    }
    fun access(root: Boolean, shizuku: Boolean) {
        rootGranted = root; shizukuGranted = shizuku; updateInjectionAvailability()
    }
    fun injectionSettingsChanged() {
        if (preferences?.getBoolean("shizuku", false) == true) {
            shizukuGranted = runCatching { Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
            if (!shizukuGranted) runCatching { Shizuku.requestPermission(720) }.onFailure { client.error.value = "shizuku_not_running" }
        }
        resources.apply(resources.demand.copy(injection = false))
        updateInjectionAvailability()
        if (owner != null) applyAudioDemand()
    }
    private fun updateInjectionAvailability() {
        injectionAvailable.value = (rootGranted && preferences?.getBoolean("inject", false) == true) ||
            (shizukuGranted && android.os.Build.VERSION.SDK_INT >= 33 && preferences?.getBoolean("shizuku", false) == true)
        refreshDemand()
    }
    fun refreshDemand() {
        val connected = client.state.value in setOf(ConnState.CONNECTED, ConnState.RUNNING)
        val route = client.route()
        val monitor = route.output("mobileMonitor", client.deviceId)
        val inject = route.output("mobileInject", client.deviceId)
        monitorGain = monitor?.gain ?: 1f; injectionGain = inject?.gain ?: 1f
        val next = AudioDemand(
            localRecording || preparingCapture || (connected && captureRequested && (!client.isLan.value ||
                (client.state.value == ConnState.RUNNING && route.input == RouteInput("mobile", client.deviceId)))),
            connected && (if (client.isLan.value) monitor?.enabled == true else legacyMonitor),
            connected && injectionAvailable.value && (if (client.isLan.value) inject?.enabled == true else captureRequested))
        if (next == demand) return
        demand = next
        val ctx = context ?: return
        if (!next.foreground) { resources.apply(next); owner?.stopSelf(); return }
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, VcForegroundService::class.java)) }
            .onFailure { client.error.value = if (next.capture) "microphone_failed" else "playback_failed" }
    }
    fun applyAudioDemand() = resources.apply(demand)
    fun stopAudioResources() {
        resources.disconnect()
        captureRequested = false; preparingCapture = false; localRecording = false
    }
    fun legacyMicrophone(enabled: Boolean) { captureRequested = enabled; refreshDemand() }
    fun legacyMonitoring(enabled: Boolean) { legacyMonitor = enabled; refreshDemand() }
    suspend fun prepareRecording() {
        localRecording = true; refreshDemand()
        try { withTimeout(5000) { microphone.first { it } } }
        catch (e: Exception) { localRecording = false; refreshDemand(); throw e }
    }
    fun recordingFinished() { localRecording = false; refreshDemand() }
    private suspend fun prepareInput() {
        preparingCapture = true; refreshDemand()
        withTimeout(5000) { microphone.first { it } }
        // Wait across the two independently ordered sockets before selecting mobile input.
        client.reportReadiness()
    }
    private suspend fun operation(action: suspend (Long) -> Unit) {
        check(operations.tryLock()) { "operation_pending" }
        preparing.value = true
        try { action(client.generation.value) }
        finally { preparing.value = false; operations.unlock() }
    }
    suspend fun setRoute(route: LanRoute, revision: Long) = operation { epoch ->
        try {
            if (route.input == RouteInput("mobile", client.deviceId)) prepareInput()
            check(client.generation.value == epoch) { "connection_failed" }
            client.write("rvc.route.set", route.json(), revision)
        } finally {
            if (client.generation.value == epoch) {
                preparingCapture = false
                captureRequested = client.state.value == ConnState.RUNNING && client.route().input == RouteInput("mobile", client.deviceId)
                refreshDemand()
            }
        }
    }
    suspend fun toggleEngine() = operation { epoch ->
        if (!client.isLan.value) { client.command(if (client.state.value == ConnState.RUNNING) "stop" else "start"); return@operation }
        val starting = client.state.value != ConnState.RUNNING
        try {
            if (starting && client.route().input == RouteInput("mobile", client.deviceId)) prepareInput()
            check(client.generation.value == epoch) { "connection_failed" }
            client.write(if (starting) "rvc.session.start" else "rvc.session.stop")
            if (starting) microphoneInterrupted.value = false
        } finally {
            if (client.generation.value == epoch) {
                preparingCapture = false
                captureRequested = client.state.value == ConnState.RUNNING && client.route().input == RouteInput("mobile", client.deviceId)
                refreshDemand()
            }
        }
    }
}
