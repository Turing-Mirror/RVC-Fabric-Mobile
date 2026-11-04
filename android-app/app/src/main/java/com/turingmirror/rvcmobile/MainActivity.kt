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
        if (granted) connect() else client.fail("microphone_permission")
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
    private val actions = object : MobileActions {
        override fun connect(host: String, token: String) {
            prefs.edit().putString("host", host.trim()).putString("token", token.trim()).apply()
            this@MainActivity.connect()
        }
        override fun disconnect() { stopService(Intent(this@MainActivity, VcForegroundService::class.java)); client.disconnect() }
        override fun chooseFile() { pickFile.launch(arrayOf("audio/*")) }
        override fun record() {
            stopPlayback()
            runCatching { workState.record(getString(R.string.mobile_record) + ".wav") }
                .onFailure { client.error.value = it.message ?: "operation_failed" }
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO); return
        }
        client.disconnect(); client.error.value = ""
        runCatching {
            com.turingmirror.rvcmobile.net.bridgeAddress(prefs.getString("host", "").orEmpty())
            ContextCompat.startForegroundService(this, Intent(this, VcForegroundService::class.java)
                .putExtra("host", prefs.getString("host", "")).putExtra("token", prefs.getString("token", "")))
        }.onFailure { client.fail(it.message ?: "connection_failed") }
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
            } finally { checking = false }
        }
    }
    private fun fileAction(name: String, action: String) = scope.launch {
        try {
        if (action == "play" && client.state.value in setOf(ConnState.CONNECTED, ConnState.RUNNING)) {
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
