package com.turingmirror.rvcmobile

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.MediaPlayer
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.turingmirror.rvcmobile.service.MobileSession
import com.turingmirror.rvcmobile.service.VcForegroundService
import com.turingmirror.rvcmobile.net.ConnState
import com.turingmirror.rvcmobile.net.PairingInvitation
import com.turingmirror.rvcmobile.net.PairingStore
import com.turingmirror.rvcmobile.net.LanRoute
import com.turingmirror.rvcmobile.net.RouteInput
import com.turingmirror.rvcmobile.net.connectionError
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import android.graphics.BitmapFactory
import com.turingmirror.rvcmobile.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import rikka.shizuku.Shizuku
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private val workState by viewModels<MobileWorkState>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client get() = MobileSession.client
    private val prefs by lazy { getSharedPreferences("mobile", 0) }
    private val pairing by lazy { PairingStore(prefs) }
    private var pairingInProgress = false
    private var afterMicrophonePermission: (() -> Unit)? = null
    private var player: MediaPlayer? = null
    private var pendingSave: File? = null
    private var installedApps by mutableStateOf(emptyList<TargetApp>())
    private var access by mutableStateOf(AccessCheck())
    private var checking by mutableStateOf(false)

    override fun attachBaseContext(base: Context) {
        val tag = base.getSharedPreferences("mobile", 0).getString("language", "").orEmpty()
        val localized = if (tag.isEmpty()) base else base.createConfigurationContext(
            Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })
        super.attachBaseContext(localized)
    }
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = afterMicrophonePermission
        afterMicrophonePermission = null
        if (granted) action?.invoke()
        else client.error.value = "microphone_permission"
    }
    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let { actions.pair(it) }
    }
    private val pairingImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "pairing_invalid" }
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
                    val bitmap = contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                    } ?: error("pairing_invalid")
                    try {
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
                        MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(
                            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)).text
                    } finally { bitmap.recycle() }
                }
            }.onSuccess { actions.pair(it) }.onFailure { client.error.value = "pairing_invalid" }
        }
    }
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val source = pendingSave
        if (uri != null && source != null) workState.work {
            withContext(Dispatchers.IO) { contentResolver.openOutputStream(uri)!!.use { out -> source.inputStream().use { it.copyTo(out) } } }
        }
    }
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) workState.importAudio(applicationContext, uri)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MobileSession.initialize(applicationContext)
        loadApps()
        pendingSave = savedInstanceState?.getString("pending_save")?.let { File(it) }
        scope.launch { client.state.collect { if (it == ConnState.RUNNING) actions.stopPlayback() } }
        setContent {
            val job by workState.job.collectAsState()
            val busy by workState.busy.collectAsState()
            val file by workState.uploadedName.collectAsState()
            val recording by workState.recording.collectAsState()
            val started by workState.recordStarted.collectAsState()
            RvcTheme { FabricApp(prefs, installedApps, job, busy, file, recording, started, access, checking, actions) }
        }
    }
    private val actions: MobileActions = object : MobileActions {
        override fun connect(host: String, token: String) {
            prefs.edit().putString("host", host.trim()).putString("token", token.trim()).apply()
            this@MainActivity.connect()
        }
        override fun disconnect() { stopService(Intent(this@MainActivity, VcForegroundService::class.java)); client.disconnect() }
        override fun scanPairing() { scanLauncher.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(getString(R.string.pair_scan_hint)).setBeepEnabled(false).setOrientationLocked(false)) }
        override fun importPairing() { pairingImage.launch("image/*") }
        override fun pair(payload: String) {
            if (pairingInProgress) return
            pairingInProgress = true
            scope.launch {
                client.error.value = ""
                try {
                    val invitation = PairingInvitation.parse(payload)
                    val computer = withContext(Dispatchers.IO) { pairing.pair(invitation, android.os.Build.MODEL) }
                    prefs.edit().putString("host", computer.endpoint).putString("token", computer.token).apply()
                    connect()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { client.error.value = if (connectionError(e) == "certificate_invalid") "certificate_invalid" else e.message ?: "pairing_failed" }
                finally { pairingInProgress = false }
            }
        }
        override fun forgetComputer(id: String) {
            val computer = pairing.computers().find { it.id == id }
            if (computer?.token == prefs.getString("token", "")) {
                disconnect(); prefs.edit().remove("host").remove("token").apply()
            }
            runCatching { pairing.forget(id) }.onFailure { client.error.value = "pairing_failed" }
        }
        override fun microphone(enabled: Boolean) {
            if (enabled) enableMicrophone()
            else { client.command("stop"); MobileSession.legacyMicrophone(false) }
        }
        override fun toggleEngine() {
            if (!client.canWrite.value) { client.error.value = "control_required"; return }
            val needsMicrophone = client.isLan.value && client.state.value != ConnState.RUNNING &&
                client.route().input == RouteInput("mobile", client.deviceId)
            val action = { runAudioAction { MobileSession.toggleEngine() } }
            if (needsMicrophone) withMicrophone(action) else action()
        }
        override fun setRoute(route: LanRoute, revision: Long) {
            if (!client.canWrite.value) { client.error.value = "control_required"; return }
            val action = { runAudioAction { MobileSession.setRoute(route, revision) } }
            if (route.input == RouteInput("mobile", client.deviceId)) withMicrophone(action) else action()
        }
        override fun chooseFile() { pickFile.launch(arrayOf("audio/*")) }
        override fun record() {
            stopPlayback()
            val action = { runAudioAction {
                if (!workState.recording.value) MobileSession.prepareRecording()
                try { workState.record(getString(R.string.mobile_record) + ".wav") }
                finally { if (!workState.recording.value) MobileSession.recordingFinished() }
            } }
            if (workState.recording.value) action() else withMicrophone(action)
        }
        override fun convert(voices: List<String>, pitch: Int) { workState.convert(voices, pitch) }
        override fun cancelConversion() { workState.cancel() }
        override fun play(file: String) { fileAction(file, "play") }
        override fun stopPlayback() { player?.release(); player = null }
        override fun share(file: String) { fileAction(file, "share") }
        override fun save(file: String) { fileAction(file, "save") }
        override fun checkAccess() { this@MainActivity.checkAccess() }
        override fun setLanguage(tag: String) { prefs.edit().putString("language", tag).apply(); recreate() }
    }
    private fun connect() {
        val host = prefs.getString("host", "").orEmpty()
        val token = prefs.getString("token", "").orEmpty()
        val computer = pairing.computers().find { it.endpoint == host && it.token == token }
        val connectAction = {
            scope.launch {
                actions.disconnect()
                try {
                    withTimeout(5000) { while (MobileSession.owner != null) delay(25) }
                    if (computer != null) client.connect(computer, pairing.deviceId()) else {
                        client.connect(host, token)
                        withTimeout(15_000) { client.state.first { it == ConnState.CONNECTED || it == ConnState.ERROR } }
                        if (client.state.value == ConnState.CONNECTED) MobileSession.legacyMicrophone(true)
                    }
                } catch (e: CancellationException) { if (e is TimeoutCancellationException) client.fail("connection_failed") else throw e }
                catch (e: Exception) { client.fail(e.message ?: "connection_failed") }
            }
            Unit
        }
        if (computer == null) withMicrophone(connectAction) else connectAction()
    }
    private fun enableMicrophone() {
        if (client.state.value !in setOf(ConnState.CONNECTED, ConnState.RUNNING)) return
        withMicrophone { MobileSession.legacyMicrophone(true) }
    }
    private fun withMicrophone(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val epoch = client.generation.value
            afterMicrophonePermission = { if (client.generation.value == epoch) action() }
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        } else action()
    }
    private fun runAudioAction(action: suspend () -> Unit) {
        scope.launch {
            client.error.value = ""
            try { action() }
            catch (e: CancellationException) { if (e is TimeoutCancellationException) client.error.value = "connection_timeout" else throw e }
            catch (e: Exception) { client.error.value = e.message ?: "operation_failed" }
        }
    }
    private fun loadApps() = scope.launch {
        installedApps = withContext(Dispatchers.IO) {
            packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { TargetApp(it.activityInfo.packageName, it.loadLabel(packageManager).toString()) }
                .filter { it.id != packageName }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
        }
    }
    private fun checkAccess() {
        if (checking) return
        scope.launch {
            checking = true
            try {
                access = withContext(Dispatchers.IO) {
                    val result = runCatching {
                        val process = ProcessBuilder("su", "-c", "id; test -d /data/adb/lspd && echo LSPOSED_FOUND").redirectErrorStream(true).start()
                        if (!process.waitFor(10, TimeUnit.SECONDS)) { process.destroy(); "" } else process.inputStream.bufferedReader().readText()
                    }.getOrDefault("")
                    val available = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                    AccessCheck(true, "uid=0" in result, "LSPOSED_FOUND" in result, available,
                        available && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false))
                }
                MobileSession.access(access.root && access.framework, access.shizukuGranted)
            } finally { checking = false }
        }
    }
    private fun fileAction(name: String, action: String) = scope.launch {
        try {
        if (action == "play" && client.state.value == ConnState.RUNNING) {
            check(client.canWrite.value) { "control_required" }
            client.command("stop")
            withTimeout(5000) { client.pending.first { it.isEmpty() } }
            check(client.state.value == ConnState.CONNECTED) { "connection_failed" }
        }
        val file = withContext(Dispatchers.IO) {
            File(cacheDir, "results/${File(name).name}").apply {
                parentFile!!.mkdirs()
                if (!isFile) client.download("/v1/files/$name", this)
            }
        }
        when (action) {
            "save" -> { pendingSave = file; saveFile.launch(file.name) }
            "share" -> {
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("audio/wav")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
            }
            else -> {
                player?.release()
                player = MediaPlayer().apply {
                    setDataSource(file.absolutePath)
                    setOnPreparedListener {
                        if (client.state.value != ConnState.RUNNING && !workState.recording.value) it.start()
                    }
                    setOnErrorListener { _, _, _ -> client.error.value = "playback_failed"; true }
                    prepareAsync()
                }
            }
        }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { client.error.value = e.message ?: "operation_failed" }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pending_save", pendingSave?.absolutePath)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { player?.release(); scope.cancel(); super.onDestroy() }
}
