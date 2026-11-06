package com.turingmirror.rvcmobile.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.*
import java.io.File
import okhttp3.*
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

enum class ConnState { IDLE, CONNECTING, CONNECTED, RUNNING, ERROR }

class BridgeClient(private val audio: (ShortArray) -> Unit) {
    val state = MutableStateFlow(ConnState.IDLE)
    val catalog = MutableStateFlow(JSONObject())
    val status = MutableStateFlow(JSONObject())
    val error = MutableStateFlow("")
    val pending = MutableStateFlow("")
    val generation = MutableStateFlow(0L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var timeout: Job? = null
    private var heartbeat: Job? = null
    var phoneStatus: () -> JSONObject = { JSONObject() }
    fun supports(capability: String): Boolean {
        val values = catalog.value.optJSONArray("capabilities") ?: return false
        return (0 until values.length()).any { values.optString(it) == capability }
    }
    private var requestSequence = 0L
    private var pendingRequest = ""
    private val http = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build()
    @Volatile private var ws: WebSocket? = null
    private var endpoint = ""
    private var token = ""

    @Synchronized fun connect(host: String, code: String) {
        disconnect()
        endpoint = bridgeAddress(host).toString().trimEnd('/')
        token = code.trim()
        require(token.isNotEmpty()) { "pairing_failed" }
        val session = generation.value
        error.value = ""; state.value = ConnState.CONNECTING
        val request = request("/v1/ws").build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = synchronized(this@BridgeClient) {
                if (session != generation.value || state.value == ConnState.ERROR) return@synchronized
                runCatching {
                    val m = JSONObject(text)
                    when (m.optString("type")) {
                        "welcome" -> {
                            require(m.optInt("protocol") == 1 && m.optInt("sample_rate") == 48000 && m.optInt("frame_samples") == 960) { "protocol_mismatch" }
                            timeout?.cancel()
                            catalog.value = m; state.value = ConnState.CONNECTED
                            heartbeat?.cancel()
                            heartbeat = scope.launch {
                                while (session == generation.value) {
                                    if (supports("microphone_control")) command("phone_status", phoneStatus())
                                    delay(1000)
                                }
                            }
                        }
                        "catalog" -> {
                            val updated = JSONObject(catalog.value.toString())
                            m.keys().forEach { key -> updated.put(key, m.get(key)) }
                            catalog.value = updated
                        }
                        "status" -> {
                            status.value = m
                            if (m.optString("engine_error").isNotBlank()) error.value = "engine_failed"
                            state.value = if (m.optBoolean("running")) ConnState.RUNNING else ConnState.CONNECTED
                            acknowledge(m)
                        }
                        "error" -> {
                            error.value = m.optString("code")
                            if (m.optString("code") == "busy") fail("bridge_busy") else acknowledge(m)
                        }
                    }
                }.onFailure { fail(it.message ?: "connection_failed") }
                Unit
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (session != generation.value || state.value !in setOf(ConnState.CONNECTED, ConnState.RUNNING) || bytes.size != 1920) return
                val shorts = ShortArray(bytes.size/2)
                ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                audio(shorts)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = synchronized(this@BridgeClient) {
                if (session == generation.value && state.value != ConnState.ERROR) fail(if (response?.code == 401) "pairing_failed" else "connection_failed")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = synchronized(this@BridgeClient) {
                if (session == generation.value && state.value != ConnState.ERROR) fail("connection_failed")
            }
        })
        watchTimeout(session, "", 15_000)
    }

    private fun acknowledge(message: JSONObject) {
        if (pendingRequest.isNotEmpty() && message.optString("request_id") == pendingRequest) {
            timeout?.cancel(); pendingRequest = ""; pending.value = ""
        }
    }
    private fun watchTimeout(session: Long, id: String, millis: Long) {
        timeout?.cancel()
        timeout = scope.launch {
            delay(millis)
            synchronized(this@BridgeClient) {
                if (generation.value == session && pendingRequest == id) fail("connection_timeout")
            }
        }
    }

    private fun request(path: String) = Request.Builder().url(endpoint+path).header("Authorization", "Bearer $token")
    @Synchronized fun command(type: String, data: JSONObject = JSONObject()) {
        val id = (++requestSequence).toString()
        if (state.value !in setOf(ConnState.CONNECTED, ConnState.RUNNING)) { error.value = "connection_failed"; return }
        if (type in setOf("select", "settings", "start", "stop", "monitor")) {
            if (pending.value.isNotEmpty() && type != "stop") return
            pendingRequest = id; pending.value = type
            watchTimeout(generation.value, id, 120_000)
        }
        if (type != "phone_status") error.value = ""
        if (ws?.send(data.put("type", type).put("request_id", id).toString()) != true) {
            fail("connection_failed")
        }
    }
    fun send(pcm: ShortArray) {
        val socket = ws ?: return
        if (state.value != ConnState.RUNNING) return
        if (socket.queueSize() > 192000) { fail("network_slow"); socket.cancel(); return }
        val bytes = ByteBuffer.allocate(pcm.size*2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(pcm)
        socket.send(bytes.array().toByteString())
    }
    @Synchronized fun fail(message: String) {
        timeout?.cancel(); heartbeat?.cancel(); ws?.cancel(); ws = null
        error.value = message; pending.value = ""; pendingRequest = ""; state.value = ConnState.ERROR
    }
    @Synchronized fun disconnect() {
        generation.value++; timeout?.cancel(); heartbeat?.cancel()
        val old = ws; ws = null; old?.cancel()
        http.dispatcher.cancelAll()
        pending.value = ""; pendingRequest = ""; catalog.value = JSONObject(); status.value = JSONObject(); state.value = ConnState.IDLE
    }
    fun call(path: String, method: String = "GET", body: RequestBody? = null): ByteArray {
        http.newCall(request(path).method(method, body).build()).execute().use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}: ${r.body?.string()?.take(120)}" }
            return r.body?.bytes() ?: ByteArray(0)
        }
    }

    fun download(path: String, destination: File) {
        try {
            http.newCall(request(path).build()).execute().use { r ->
                check(r.isSuccessful) { "HTTP ${r.code}" }
                destination.outputStream().use { out -> requireNotNull(r.body).byteStream().use { it.copyTo(out) } }
            }
        } catch (e: Exception) { destination.delete(); throw e }
    }
}
