package com.turingmirror.rvcmobile.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.turingmirror.rvcmobile.service.MobileSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class MobileWorkState : ViewModel() {
    val job = MutableStateFlow(ConversionState())
    val busy = MutableStateFlow(false)
    val uploadedName = MutableStateFlow("")
    val recording = MutableStateFlow(false)
    val recordStarted = MutableStateFlow(0L)
    private var uploadId = ""
    private var operations = 0
    private val client get() = MobileSession.client

    fun work(action: suspend () -> Unit) {
        viewModelScope.launch {
            operations++; busy.value = true
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { client.error.value = e.message ?: "operation_failed" }
            finally { operations--; busy.value = operations > 0 }
        }
    }
    fun upload(bytes: ByteArray, name: String) = work {
        require(bytes.size <= 64 * 1024 * 1024) { "file_too_large" }
        val response = withContext(Dispatchers.IO) { client.call("/v1/uploads", "POST", bytes.toRequestBody()) }
        uploadId = JSONObject(String(response)).getString("file")
        uploadedName.value = name
        job.value = ConversionState()
    }
    fun record(name: String) {
        if (!recording.value) {
            check(MobileSession.active) { "connection_failed" }
            MobileSession.audio.beginRecording()
            recordStarted.value = System.currentTimeMillis(); recording.value = true
        } else {
            val bytes = MobileSession.audio.endRecording()
            recording.value = false; upload(bytes, name)
        }
    }
    fun convert(voices: List<String>, pitch: Int) = work {
        require(uploadId.isNotEmpty()) { "select_file_first" }
        require(voices.size in 1..MobileUiConfig.MAX_COMPARISON_VOICES) { "comparison_limit" }
        val request = JSONObject().put("file", uploadId).put("voices", JSONArray(voices)).put("pitch", pitch)
        val response = withContext(Dispatchers.IO) { client.call("/v1/jobs", "POST", request.toString().toRequestBody("application/json".toMediaType())) }
        val id = JSONObject(String(response)).getString("id")
        do {
            val snapshot = withContext(Dispatchers.IO) { JSONObject(String(client.call("/v1/jobs/$id"))) }
            job.value = ConversionState.from(snapshot)
            if (job.value.state in setOf("queued", "running")) delay(500)
        } while (job.value.state in setOf("queued", "running"))
    }
    fun cancel() = viewModelScope.launch {
        try { withContext(Dispatchers.IO) { client.call("/v1/jobs/${job.value.id}", "DELETE") } }
        catch (e: Exception) { client.error.value = e.message ?: "operation_failed" }
    }
}
