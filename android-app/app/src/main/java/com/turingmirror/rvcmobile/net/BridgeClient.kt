package com.turingmirror.rvcmobile.net

import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
    private var requestSequence = 0L
    private var pendingRequest = ""
    private val http = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
    private var ws: WebSocket? = null
    private var endpoint = ""
    private var token = ""

    fun connect(host: String, code: String) {
        disconnect()
        endpoint = if (host.startsWith("http://") || host.startsWith("https://")) host.trimEnd('/')
            else "http://${host.trimEnd('/')}"
        val parsed = requireNotNull(endpoint.toHttpUrlOrNull()) { "invalid_address" }
        if (parsed.port == 80 && !host.contains(Regex(":\\d+"))) endpoint += ":8787"
        token = code.trim()
        error.value = ""; state.value = ConnState.CONNECTING
        val request = request("/v1/ws").build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                runCatching {
                    val m = JSONObject(text)
                    when (m.optString("type")) {
                        "welcome" -> {
                            require(m.optInt("protocol") == 1) { "protocol_mismatch" }
                            catalog.value = m; state.value = ConnState.CONNECTED
                        }
                        "catalog" -> {
                            val updated = JSONObject(catalog.value.toString())
                            m.keys().forEach { key -> updated.put(key, m.get(key)) }
                            catalog.value = updated
                        }
                        "status" -> {
                            status.value = m
                            state.value = if (m.optBoolean("running")) ConnState.RUNNING else ConnState.CONNECTED
                            if (m.optString("request_id") == pendingRequest) { pending.value = ""; pendingRequest = "" }
                        }
                        "error" -> { error.value = m.optString("code"); pending.value = ""; pendingRequest = "" }
                    }
                }.onFailure { fail(it.message ?: "connection_failed") }
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (webSocket !== ws || bytes.size != 1920) return
                val shorts = ShortArray(bytes.size/2)
                ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                audio(shorts)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) fail(if (response?.code == 401) "pairing_failed" else "connection_failed")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) fail("connection_failed")
            }
        })
    }

    private fun request(path: String) = Request.Builder().url(endpoint+path).header("Authorization", "Bearer $token")
    fun command(type: String, data: JSONObject = JSONObject()) {
        val id = (++requestSequence).toString()
        error.value = ""
        if (type in setOf("select", "settings", "start", "stop", "monitor")) { pendingRequest = id; pending.value = type }
        if (ws?.send(data.put("type", type).put("request_id", id).toString()) != true) {
            pending.value = ""; pendingRequest = ""; error.value = "connection_failed"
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
    fun fail(message: String) { error.value = message; pending.value = ""; pendingRequest = ""; state.value = ConnState.ERROR }
    fun disconnect() {
        val old = ws; ws = null; old?.close(1000, null)
        pending.value = ""; pendingRequest = ""; catalog.value = JSONObject(); status.value = JSONObject(); state.value = ConnState.IDLE
    }
    fun call(path: String, method: String = "GET", body: RequestBody? = null): ByteArray {
        http.newCall(request(path).method(method, body).build()).execute().use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}: ${r.body?.string()?.take(120)}" }
            return r.body?.bytes() ?: ByteArray(0)
        }
    }
}
