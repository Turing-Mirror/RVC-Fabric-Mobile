package com.turingmirror.rvcmobile.net

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class RpcFailure(message: String) : Exception(message)

/** Business writes use only rpc; the audio socket only negotiates and reports readiness. */
class LanConnection(
    private val http: OkHttpClient,
    private val endpoint: String,
    private val token: String,
    private val onSnapshot: (JSONObject) -> Unit,
    private val onCatalog: (JSONObject) -> Unit,
    private val onAuthority: () -> Unit,
    private val onConnected: () -> Unit,
    private val onFailure: (String) -> Unit,
    private val onNotice: (String) -> Unit,
    private val audio: (ShortArray) -> Unit,
    private val phoneStatus: () -> JSONObject
) {
    val control = ControlSession()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sequence = AtomicLong()
    private val replies = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val audioReplies = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val ready = CompletableDeferred<Unit>()
    private val attached = CompletableDeferred<Unit>()
    private val writes = Mutex()
    private val frames = AudioFrameCodec()
    @Volatile private var closed = false
    @Volatile private var rpc: WebSocket? = null
    @Volatile private var stream: WebSocket? = null

    private fun request(path: String) = Request.Builder().url(endpoint + path).header("Authorization", "Bearer $token").build()
    private fun fail(message: String) { if (!closed) { close(); onFailure(message) } }
    private fun acceptSnapshot(value: JSONObject, fetched: Boolean = false) {
        if (control.snapshot(value, fetched)) {
            frames.update(value.get("streamId").toString().toULong().toLong(), value.get("generation").toString().toULong().toLong())
            onSnapshot(value)
        }
        onAuthority()
    }
    fun start() {
        rpc = http.newWebSocket(request("/v1/rpc"), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closed) return
                runCatching {
                    val value = JSONObject(text)
                    require(value.optString("jsonrpc") == "2.0") { "protocol_mismatch" }
                    if (value.has("id")) {
                        val reply = replies.remove(value.get("id").toString()) ?: return
                        val error = value.optJSONObject("error")
                        if (error == null) reply.complete(value.getJSONObject("result"))
                        else reply.completeExceptionally(RpcFailure(error.optString("message", "operation_failed")))
                    } else {
                        val params = value.optJSONObject("params") ?: JSONObject()
                        when (value.optString("method")) {
                            "session.ready" -> { control.ready(params); ready.complete(Unit) }
                            "rvc.session.changed" -> acceptSnapshot(params)
                            "rvc.route.changed" -> scope.launch { runCatching { fetchSnapshot() }.onFailure { fail(connectionError(it)) } }
                            "control.changed" -> { control.observe(params); onAuthority() }
                            "control.lost" -> { control.lost(params); onAuthority(); onNotice("control_lost") }
                            "server.stopping" -> fail("connection_failed")
                        }
                    }
                }.onFailure { fail(it.message ?: "protocol_mismatch") }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                fail(if (response?.code == 401) "pairing_failed" else connectionError(t))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null); fail("connection_failed") }
        })
        stream = http.newWebSocket(request("/v1/ws"), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closed) return
                runCatching {
                    val value = JSONObject(text)
                    when (value.optString("type")) {
                        "welcome" -> {
                            require(value.optInt("protocol") == 2 && value.optInt("sample_rate") == 48000 && value.optInt("frame_samples") == 960) { "protocol_mismatch" }
                            check(webSocket.send(JSONObject().put("type", "stream.attach").put("version", 2).toString())) { "connection_failed" }
                        }
                        "stream.attached" -> {
                            require(value.optInt("version") == 2 && value.optInt("sampleRate") == 48000 && value.optInt("frameSamples") == 960) { "protocol_mismatch" }
                            frames.update(value.get("streamId").toString().toULong().toLong(), value.get("generation").toString().toULong().toLong())
                            attached.complete(Unit)
                        }
                        "ack" -> audioReplies.remove(value.optString("request_id"))?.complete(Unit)
                        "error" -> {
                            val message = value.optString("code", "operation_failed")
                            val reply = audioReplies.remove(value.optString("request_id"))
                            if (reply != null) reply.completeExceptionally(RpcFailure(message)) else onNotice(message)
                        }
                        // Legacy status/catalog messages are deliberately not control snapshots.
                    }
                }.onFailure { fail(it.message ?: "protocol_mismatch") }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!closed && attached.isCompleted) frames.decode(bytes.toByteArray())?.let(audio)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                fail(if (response?.code == 401) "pairing_failed" else connectionError(t))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null); fail("connection_failed") }
        })
        scope.launch {
            try {
                withTimeout(15_000) { ready.await(); refresh(); attached.await() }
                if (closed) return@launch
                onConnected()
                launch {
                    while (isActive) { reportPhoneStatus(); delay(1000) }
                }
                while (isActive) {
                    delay(minOf(control.renewIntervalMs, 1000))
                    onAuthority() // Reflect local expiry even before the server's notification arrives.
                    if (control.renewalDue()) {
                        try { control.granted(call("control.renew", control.leaseParams(), minOf(control.renewIntervalMs, 10_000))); onAuthority() }
                        catch (e: RpcFailure) { control.lost(); onAuthority(); onNotice(e.message ?: "control_lost") }
                    }
                }
            } catch (e: CancellationException) { if (e is TimeoutCancellationException) fail("connection_timeout") }
            catch (e: Exception) { fail(e.message ?: "connection_failed") }
        }
    }

    private suspend fun call(method: String, params: JSONObject = JSONObject(), timeout: Long = 120_000): JSONObject {
        check(!closed) { "connection_failed" }
        val id = sequence.incrementAndGet().toString()
        val reply = CompletableDeferred<JSONObject>()
        replies[id] = reply
        try {
            check(rpc?.send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params).toString()) == true) { "connection_failed" }
            return withTimeout(timeout) { reply.await() }
        } finally { replies.remove(id) }
    }
    suspend fun fetchSnapshot() { acceptSnapshot(call("rvc.session.get"), fetched = true) }
    suspend fun refresh() { fetchSnapshot(); onCatalog(call("rvc.catalog")) }
    suspend fun acquire(takeover: Boolean) {
        control.granted(call("control.acquire", JSONObject().put("takeover", takeover)))
        onAuthority()
        fetchSnapshot()
    }
    suspend fun release() {
        val params = control.leaseParams()
        control.lost(); onAuthority()
        control.observe(call("control.release", params)); onAuthority()
    }
    suspend fun write(method: String, data: JSONObject = JSONObject(), revision: Long? = null): JSONObject = writes.withLock {
        val params = control.writeParams(data, revision ?: control.revision)
        try {
            call(method, params).also { acceptSnapshot(it) }
        } catch (e: RpcFailure) {
            when (e.message) {
                "revision_conflict" -> {
                    control.conflict(); onAuthority()
                    // Refresh for the next user action. Never replay the failed write.
                    fetchSnapshot()
                }
                "control_lost", "control_required" -> { control.lost(); onAuthority() }
            }
            throw e
        }
    }
    suspend fun reportPhoneStatus(awaitAcknowledgement: Boolean = false) {
        attached.await()
        val id = "audio-${sequence.incrementAndGet()}"
        val reply = if (awaitAcknowledgement) CompletableDeferred<Unit>().also { audioReplies[id] = it } else null
        try {
            check(stream?.send(phoneStatus().put("type", "phone_status").put("request_id", id).toString()) == true) { "connection_failed" }
            if (reply != null) withTimeout(5000) { reply.await() }
        } finally { audioReplies.remove(id) }
    }
    fun send(pcm: ShortArray) {
        val socket = stream ?: return
        if (!attached.isCompleted || closed) return
        if (socket.queueSize() > 192000) { fail("network_slow"); return }
        frames.encode(pcm)?.let { socket.send(it.toByteString()) }
    }
    fun close() {
        closed = true
        control.lost()
        rpc?.cancel(); rpc = null
        stream?.cancel(); stream = null
        val error = CancellationException("connection_closed")
        replies.values.forEach { it.cancel(error) }; replies.clear()
        audioReplies.values.forEach { it.cancel(error) }; audioReplies.clear()
        scope.cancel()
    }
}
