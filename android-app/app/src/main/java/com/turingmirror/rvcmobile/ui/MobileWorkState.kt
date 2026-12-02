package com.turingmirror.rvcmobile.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import com.turingmirror.rvcmobile.net.MediaFiles
import okhttp3.RequestBody.Companion.asRequestBody
import androidx.lifecycle.viewModelScope
import com.turingmirror.rvcmobile.service.MobileSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class MobileWorkState(private val saved: SavedStateHandle) : ViewModel() {
    val job = MutableStateFlow(ConversionState())
    val busy = MutableStateFlow(false)
    val uploadedName = MutableStateFlow(saved.get<String>("upload_name").orEmpty())
    val recording = MutableStateFlow(false)
    val recordStarted = MutableStateFlow(0L)
    private var uploadId = saved.get<String>("upload_id").orEmpty()
    private var conversion: Job? = null
    private var operations = 0
    private val client get() = MobileSession.client

    init {
        viewModelScope.launch {
            client.catalog.collect { catalog ->
                val session = catalog.optString("session_id")
                if (session.isNotEmpty()) {
                    if (saved.get<String>("bridge_session") != session) {
                        conversion?.cancelAndJoin(); conversion = null
                        uploadId = ""; uploadedName.value = ""; job.value = ConversionState()
                        saved["upload_id"] = ""; saved["upload_name"] = ""; saved["job_id"] = ""
                        saved["bridge_session"] = session
                    } else if (!saved.get<String>("job_id").isNullOrEmpty() && conversion?.isActive != true) {
                        conversion = work { poll(saved.get<String>("job_id")!!) }
                    }
                    val pendingFile = saved.get<String>("pending_file")?.let { File(it) }
                    if (operations == 0 && pendingFile?.isFile == true) upload(pendingFile, saved.get<String>("pending_name").orEmpty())
                }
            }
        }
        viewModelScope.launch {
            while (isActive) {
                if (recording.value && !MobileSession.audio.recording) {
                    recording.value = false
                    runCatching { MobileSession.audio.endRecording() }.onSuccess { upload(it, saved.get<String>("record_name").orEmpty()) }
                    MobileSession.recordingFinished()
                }
                delay(500)
            }
        }
    }
    fun work(action: suspend () -> Unit): Job {
        operations++; busy.value = true
        return viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { client.error.value = e.message ?: "operation_failed" }
            finally { operations--; busy.value = operations > 0 }
        }
    }
    private suspend fun sendUpload(file: File, name: String) {
        val generation = client.generation.value
        require(file.length() in 1..MediaFiles.MAX_BYTES) { "file_too_large" }
        val response = withContext(Dispatchers.IO) { client.call("/v1/uploads", "POST", file.asRequestBody()) }
        check(generation == client.generation.value) { "connection_failed" }
        uploadId = JSONObject(String(response)).getString("file")
        uploadedName.value = name
        saved["upload_id"] = uploadId; saved["upload_name"] = name; saved["job_id"] = ""
        job.value = ConversionState()
    }
    fun upload(file: File, name: String) = work {
        saved["pending_file"] = file.absolutePath; saved["pending_name"] = name
        sendUpload(file, name)
        saved["pending_file"] = ""; saved["pending_name"] = ""
        file.delete()
    }
    fun importAudio(context: Context, uri: Uri) = work {
        val source = File.createTempFile("upload-", ".input", context.cacheDir)
        try {
            val name = withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val label = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: uri.lastPathSegment.orEmpty()
                resolver.openInputStream(uri)!!.use { MediaFiles.copy(it, source) }
                label
            }
            saved["pending_file"] = source.absolutePath; saved["pending_name"] = name
            sendUpload(source, name)
            saved["pending_file"] = ""; saved["pending_name"] = ""
            source.delete()
        } catch (e: Exception) {
            if (saved.get<String>("pending_file") != source.absolutePath) source.delete()
            throw e
        }
    }
    fun record(name: String) {
        if (!recording.value) {
            check(MobileSession.active) { "connection_failed" }
            MobileSession.audio.beginRecording()
            saved["record_name"] = name
            recordStarted.value = System.currentTimeMillis(); recording.value = true
        } else {
            val file = MobileSession.audio.endRecording()
            recording.value = false; upload(file, name)
            MobileSession.recordingFinished()
        }
    }
    fun convert(voices: List<String>, pitch: Int) {
        if (conversion?.isActive == true || busy.value) return
        conversion = work {
        require(uploadId.isNotEmpty()) { "select_file_first" }
        require(voices.size in 1..MobileUiConfig.MAX_COMPARISON_VOICES) { "comparison_limit" }
        val request = JSONObject().put("file", uploadId).put("voices", JSONArray(voices)).put("pitch", pitch)
        val response = withContext(Dispatchers.IO) { client.call("/v1/jobs", "POST", request.toString().toRequestBody("application/json".toMediaType())) }
        val id = JSONObject(String(response)).getString("id")
        saved["job_id"] = id
        poll(id)
        }
    }
    private suspend fun poll(id: String) {
        do {
            val snapshot = withContext(Dispatchers.IO) { JSONObject(String(client.call("/v1/jobs/$id"))) }
            job.value = ConversionState.from(snapshot)
            if (job.value.state in setOf("queued", "running")) delay(500)
        } while (job.value.state in setOf("queued", "running"))
        if (job.value.state == "error") client.error.value = "conversion_failed"
    }
    fun cancel() = viewModelScope.launch {
        try { withContext(Dispatchers.IO) { client.call("/v1/jobs/${job.value.id}", "DELETE") } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { client.error.value = e.message ?: "operation_failed" }
    }
}
