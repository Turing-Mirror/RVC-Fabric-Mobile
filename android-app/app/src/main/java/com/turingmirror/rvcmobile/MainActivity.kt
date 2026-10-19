package com.turingmirror.rvcmobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.turingmirror.rvcmobile.net.ConnState
import com.turingmirror.rvcmobile.service.MobileSession
import com.turingmirror.rvcmobile.service.VcForegroundService
import com.turingmirror.rvcmobile.ui.RvcTheme
import com.turingmirror.rvcmobile.vm.ModuleProvider
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MainActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
    private val client get() = MobileSession.client
    private var job by mutableStateOf(JSONObject())
    private var busy by mutableStateOf(false)
    private var upload by mutableStateOf("")
    private var recording by mutableStateOf(false)
    private var picked = emptyList<String>()
    private var pitchValue = 0f
    private var player: MediaPlayer? = null
    private var pendingSave: File? = null
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val source = pendingSave
        if (uri != null && source != null) work {
            contentResolver.openOutputStream(uri)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
        }
    }
    private val prefs by lazy { getSharedPreferences("mobile", 0) }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) connect() else client.fail("microphone_permission")
    }
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work { contentResolver.openInputStream(uri)!!.use { input ->
            val bytes = input.readBytes()
            require(bytes.size <= 64*1024*1024) { "file_too_large" }
            upload = JSONObject(String(client.call("/v1/uploads", "POST", bytes.toRequestBody()))).getString("file")
        } }
    }

    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { App() } }
    override fun onDestroy() { player?.release(); scope.cancel(); super.onDestroy() }
    private fun connect() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO); return
        }
        // A newly created service observes the shared state immediately. Clear
        // the previous ERROR before its collector can stop this retry.
        client.disconnect()
        client.error.value = ""
        ContextCompat.startForegroundService(this, Intent(this, VcForegroundService::class.java)
            .putExtra("host", prefs.getString("host", "")).putExtra("token", prefs.getString("token", "")))
    }
    private fun work(action: suspend () -> Unit) {
        scope.launch {
            busy = true
            try { withContext(Dispatchers.IO) { action() } }
            catch (e: Exception) { client.error.value = e.message ?: "operation_failed" }
            finally { busy = false }
        }
    }
    private fun results() = job.optJSONArray("results") ?: JSONArray()
    private fun saveResult(name: String) = work {
        val file=File(cacheDir, "results/$name").apply {parentFile!!.mkdirs()}
        file.writeBytes(client.call("/v1/files/$name"))
        pendingSave=file
        withContext(Dispatchers.Main) {saveFile.launch(name)}
    }
    private fun fileAction(name: String, share: Boolean) = work {
        val file = File(cacheDir, "results/$name").apply { parentFile!!.mkdirs() }
        file.writeBytes(client.call("/v1/files/$name"))
        withContext(Dispatchers.Main) {
            if (share) {
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("audio/wav")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
            } else {
                player?.release()
                player = MediaPlayer().apply { setDataSource(file.absolutePath); prepare(); start() }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun App() {
        val state by client.state.collectAsState()
        val catalog by client.catalog.collectAsState()
        val status by client.status.collectAsState()
        val error by client.error.collectAsState()
        var host by remember { mutableStateOf(prefs.getString("host", "")!!) }
        var token by remember { mutableStateOf(prefs.getString("token", "")!!) }
        var selected by remember { mutableStateOf("") }
        var selectedProfile by remember { mutableStateOf("") }
        var compare by remember { mutableStateOf(setOf<String>()) }
        var pitch by remember { mutableStateOf(0f) }
        var gain by remember { mutableStateOf(0f) }
        val monitor by MobileSession.audio.monitoring.collectAsState()
        var inject by remember { mutableStateOf(prefs.getBoolean("inject", false)) }
        var shizuku by remember { mutableStateOf(prefs.getBoolean("shizuku", false)) }
        var targets by remember { mutableStateOf(prefs.getString("targets", ModuleProvider.DEFAULT_TARGETS)!!) }
        LaunchedEffect(status) {
            val settings = status.optJSONObject("settings")
            if (settings != null && !settings.isNull("pitch")) pitch = settings.optDouble("pitch").toFloat()
            if (settings != null && !settings.isNull("out_gain_db")) gain = settings.optDouble("out_gain_db").toFloat()
        }
        RvcTheme {
            Surface(Modifier.fillMaxSize(), color=MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement=Arrangement.spacedBy(14.dp)) {
                    Text(stringResource(R.string.app_name), style=MaterialTheme.typography.headlineMedium)
                    Text(stringResource(when(state) {
                        ConnState.IDLE -> R.string.state_idle
                        ConnState.CONNECTING -> R.string.state_connecting
                        ConnState.CONNECTED -> R.string.state_connected
                        ConnState.RUNNING -> R.string.state_running
                        ConnState.ERROR -> R.string.state_error
                    }))
                    if (error.isNotEmpty()) {
                        val message = when {
                            error == "monitor_headphones_required" -> R.string.mobile_monitor_headphones_required
                            error.contains("permission") -> R.string.mobile_permission_error
                            error.contains("shizuku", true) || error.contains("audio_policy") || error.contains("android_13") -> R.string.mobile_injection_error
                            error.contains("connection") || error.contains("pairing") || error.contains("network") -> R.string.mobile_connection_error
                            else -> R.string.mobile_operation_error
                        }
                        Text(stringResource(message))
                        LaunchedEffect(error) { android.util.Log.e("RVC Fabric", error) }
                    }
                    if (state == ConnState.IDLE || state == ConnState.ERROR) {
                        Group {
                            OutlinedTextField(host, { host=it }, label={Text(stringResource(R.string.server_address_label))}, singleLine=true)
                            OutlinedTextField(token, {token=it}, label={Text(stringResource(R.string.pairing_code_label))}, singleLine=true)
                        }
                        Button(onClick={
                            prefs.edit().putString("host", host.trim()).putString("token", token.trim()).apply()
                            connect()
                        }, enabled=host.isNotBlank() && token.isNotBlank()) { Text(stringResource(R.string.action_connect)) }
                    } else {
                        Button(onClick={ stopService(Intent(this@MainActivity, VcForegroundService::class.java)); client.disconnect() }) {
                            Text(stringResource(R.string.action_disconnect))
                        }
                        val voices = catalog.optJSONArray("voices") ?: JSONArray()
                        Group {
                            Text(stringResource(R.string.voice_title), style=MaterialTheme.typography.titleMedium)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                for (i in 0 until voices.length()) {
                                    val voice = voices.getJSONObject(i)
                                    val id = voice.getString("id")
                                    FilterChip(selected==id, onClick={
                                        selected=id; selectedProfile=""
                                        client.command("select", JSONObject().put("voice", id))
                                    }, label={Text(voice.getString("name"))})
                                }
                            }
                            val voice = (0 until voices.length()).map { voices.getJSONObject(it) }.find { it.optString("id")==selected }
                            val profiles = voice?.optJSONArray("profiles") ?: JSONArray()
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                for (i in 0 until profiles.length()) {
                                    val profile = profiles.getJSONObject(i)
                                    FilterChip(selectedProfile==profile.getString("id"), onClick={
                                        selectedProfile=profile.getString("id")
                                        client.command("select", JSONObject().put("voice", selected).put("profile", selectedProfile))
                                    }, label={Text(profile.getString("name"))})
                                }
                            }
                            Text(stringResource(R.string.mobile_pitch, pitch.toInt()))
                            Slider(pitch, {pitch=it}, valueRange=-24f..24f, steps=47,
                                onValueChangeFinished={client.command("settings", JSONObject().put("patch", JSONObject().put("pitch", pitch.toInt())))})
                            Text(stringResource(R.string.mobile_gain, gain.toInt()))
                            Slider(gain, {gain=it}, valueRange=-30f..12f,
                                onValueChangeFinished={client.command("settings", JSONObject().put("patch", JSONObject().put("out_gain_db", gain.toInt())))})
                            Text(stringResource(R.string.latency_detail, stringResource(R.string.latency_title),
                                "%.1f".format(status.optDouble("proc_ms")), "%.1f".format(status.optDouble("buffer_ms"))))
                            Row { Switch(monitor, {
                                if (MobileSession.audio.setMonitoring(it)) {
                                    if (client.error.value == "monitor_headphones_required") client.error.value = ""
                                } else client.error.value = "monitor_headphones_required"
                            }); Text(stringResource(R.string.mobile_monitor)) }
                            Button(onClick={client.command(if(state==ConnState.RUNNING) "stop" else "start")}) {
                                Text(stringResource(if(state==ConnState.RUNNING) R.string.action_stop else R.string.action_start))
                            }
                            TextButton(onClick={client.command("refresh")}) { Text(stringResource(R.string.mobile_refresh)) }
                        }
                        Group {
                            Text(stringResource(R.string.mobile_conversion), style=MaterialTheme.typography.titleMedium)
                            Button(onClick={pickFile.launch(arrayOf("audio/*"))}, enabled=!busy) { Text(stringResource(R.string.mobile_choose)) }
                            Button(onClick={
                                if (!recording) { MobileSession.audio.beginRecording(); recording=true }
                                else { val bytes=MobileSession.audio.endRecording(); recording=false; work {
                                    upload=JSONObject(String(client.call("/v1/uploads", "POST", bytes.toRequestBody()))).getString("file")
                                } }
                            }, enabled=!busy) { Text(stringResource(if(recording) R.string.mobile_record_stop else R.string.mobile_record)) }
                            for(i in 0 until voices.length()) {
                                val v=voices.getJSONObject(i); val id=v.getString("id")
                                FilterChip(id in compare, onClick={ compare=if(id in compare) compare-id else (compare+id).take(8).toSet() }, label={Text(v.getString("name"))})
                            }
                            Button(onClick={ picked=compare.toList(); pitchValue=pitch; startJob() }, enabled=upload.isNotEmpty() && compare.isNotEmpty() && !busy) {
                                Text(stringResource(R.string.mobile_convert))
                            }
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            val jobLabel = when(job.optString("state")) {
                                "running" -> R.string.mobile_job_running
                                "done" -> R.string.mobile_job_done
                                "cancelled" -> R.string.mobile_job_cancelled
                                "error" -> R.string.mobile_operation_error
                                else -> R.string.mobile_job_waiting
                            }
                            Text(stringResource(R.string.mobile_job, stringResource(jobLabel), (job.optDouble("progress", 0.0)*100).toInt()))
                            if (job.optString("id").isNotEmpty()) {
                                TextButton(onClick={work {client.call("/v1/jobs/"+job.getString("id"), "DELETE")}}) {Text(stringResource(R.string.mobile_cancel))}
                            }
                            job.optString("original").takeIf {it.isNotEmpty()}?.let { file ->
                                TextButton(onClick={fileAction(file, false)}) {Text(stringResource(R.string.mobile_original))}
                            }
                            val results=results()
                            for(i in 0 until results.length()) {
                                val result=results.getJSONObject(i)
                                Text(result.optString("name"))
                                Row {
                                    TextButton(onClick={fileAction(result.getString("file"), false)}) {Text(stringResource(R.string.mobile_listen))}
                                    TextButton(onClick={fileAction(result.getString("file"), true)}) {Text(stringResource(R.string.mobile_share))}
                                    TextButton(onClick={saveResult(result.getString("file"))}) {Text(stringResource(R.string.mobile_save))}
                                }
                            }
                        }
                        Group {
                            Text(stringResource(R.string.mobile_clips), style=MaterialTheme.typography.titleMedium)
                            val clips=catalog.optJSONArray("clips") ?: JSONArray()
                            for(i in 0 until clips.length()) {
                                val c=clips.getJSONObject(i); val id=c.getString("id")
                                TextButton(onClick={client.command("play", JSONObject().put("id", id))}) {Text(c.optString("name"))}
                            }
                            val tracks=status.optJSONArray("tracks") ?: JSONArray()
                            for(i in 0 until tracks.length()) {
                                val t=tracks.getJSONObject(i); val id=t.getString("id")
                                Text(id)
                                Row {
                                    TextButton(onClick={client.command("clip", JSONObject().put("id",id).put("action","pause").put("value", !t.optBoolean("paused")))}) {Text(stringResource(R.string.mobile_pause))}
                                    TextButton(onClick={client.command("clip", JSONObject().put("id",id).put("action","loop").put("value", !t.optBoolean("loop")))}) {Text(stringResource(R.string.mobile_loop))}
                                    TextButton(onClick={client.command("clip", JSONObject().put("id",id).put("action","stop"))}) {Text(stringResource(R.string.mobile_stop))}
                                }
                                Slider(t.optDouble("gain", 1.0).toFloat(), {client.command("clip", JSONObject().put("id",id).put("action","gain").put("value", it))}, valueRange=0f..2f)
                            }
                            TextButton(onClick={client.command("clip", JSONObject().put("action","stop_all"))}) {Text(stringResource(R.string.mobile_stop_all))}
                        }
                    }
                    Group {
                        Text(stringResource(R.string.mobile_root), style=MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.mobile_root_help))
                        Switch(inject, {
                            inject=it
                            if(it) {shizuku=false; MobileSession.useShizuku(applicationContext,false)}
                            prefs.edit().putBoolean("inject",it).putBoolean("shizuku",shizuku).apply()
                        })
                        OutlinedTextField(targets, {targets=it; prefs.edit().putString("targets",it).apply()}, label={Text(stringResource(R.string.mobile_targets))})
                        Text(stringResource(R.string.mobile_shizuku), style=MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.mobile_shizuku_help))
                        Switch(shizuku, {
                            shizuku=it
                            if(it) inject=false
                            prefs.edit().putBoolean("shizuku",it).putBoolean("inject",inject).apply()
                            if(MobileSession.active) MobileSession.useShizuku(applicationContext,it)
                        })
                    }
                }
            }
        }
    }
    private fun startJob() = work {
        val req=JSONObject().put("file", upload).put("voices", JSONArray(picked)).put("pitch", pitchValue.toInt())
        val id=JSONObject(String(client.call("/v1/jobs", "POST", req.toString().toRequestBody("application/json".toMediaType())))).getString("id")
        do {
            delay(500)
            job=JSONObject(String(client.call("/v1/jobs/$id")))
        } while (job.optString("state") in setOf("queued", "running"))
    }
    @Composable private fun Group(content: @Composable ColumnScope.() -> Unit) {
        Card(shape=MaterialTheme.shapes.medium,
            colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surface),
            border=BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement=Arrangement.spacedBy(10.dp), content=content)
        }
    }
}
