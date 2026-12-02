package com.turingmirror.rvcmobile.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.*
import java.io.File
import okhttp3.*
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class ConnState { IDLE, CONNECTING, CONNECTED, RUNNING, ERROR }

class BridgeClient(private val audio: (ShortArray) -> Unit) {
    val state = MutableStateFlow(ConnState.IDLE)
    val catalog = MutableStateFlow(JSONObject())
    val status = MutableStateFlow(JSONObject())
    val error = MutableStateFlow("")
    val pending = MutableStateFlow("")
    val generation = MutableStateFlow(0L)
    val isLan = MutableStateFlow(false)
    val canWrite = MutableStateFlow(false)
    val sessionSnapshot = MutableStateFlow(JSONObject())
    val controlState = MutableStateFlow(JSONObject())
    var deviceId = ""; private set
    var onDisconnected: () -> Unit = {}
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
    private var http = InstanceTransport.legacy
    @Volatile private var lan: LanConnection? = null
    @Volatile private var ws: WebSocket? = null
    private var endpoint = ""
    private var token = ""

    @Synchronized fun connect(host: String, code: String) {
        disconnect()
        http = InstanceTransport.legacy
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
                            catalog.value = m; state.value = ConnState.CONNECTED; canWrite.value = true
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

    @Synchronized fun connect(computer: SavedComputer, device: String) {
        if (computer.version == 1) { connect(computer.endpoint, computer.token); deviceId = device; return }
        disconnect()
        require(computer.version == 2 && bridgeAddress(computer.endpoint).scheme == "https") { "pairing_invalid" }
        http = InstanceTransport.client(computer.id, computer.version, computer.fingerprint)
        endpoint = computer.endpoint.trimEnd('/'); token = computer.token; deviceId = device
        isLan.value = true; error.value = ""; state.value = ConnState.CONNECTING
        val epoch = generation.value
        fun current(action: () -> Unit) = synchronized(this@BridgeClient) { if (generation.value == epoch) action() }
        lan = LanConnection(http, endpoint, token,
            onSnapshot = { snapshot -> current {
                sessionSnapshot.value = snapshot
                val engine = snapshot.getJSONObject("engine")
                status.value = JSONObject().put("voice", engine.opt("voice")).put("profile", engine.opt("preset"))
                    .put("settings", engine.opt("settings")).put("tracks", snapshot.opt("tracks"))
                    .put("running", engine.optString("state") == "running")
                if (state.value != ConnState.CONNECTING) updateLanState()
                if (engine.optString("error").isNotBlank()) error.value = "engine_failed"
            } },
            onCatalog = { value -> current { catalog.value = value.put("session_id", lan?.control?.bootId) } },
            onAuthority = { current { canWrite.value = lan?.control?.canWrite() == true; controlState.value = lan?.control?.control ?: JSONObject() } },
            onConnected = { current { updateLanState() } },
            onFailure = { message -> current { fail(message) } },
            onNotice = { message -> current { error.value = message } },
            audio = { pcm -> if (generation.value == epoch) audio(pcm) }, phoneStatus = { phoneStatus() })
        lan!!.start()
    }
    private fun updateLanState() {
        state.value = if (sessionSnapshot.value.optJSONObject("engine")?.optString("state") == "running") ConnState.RUNNING else ConnState.CONNECTED
    }
    fun acquire(takeover: Boolean) = launchLan("control") { it.acquire(takeover) }
    fun release() = launchLan("control") { it.release() }
    fun route(): LanRoute = LanRoute.from(sessionSnapshot.value.optJSONObject("route") ?: JSONObject())
    suspend fun reportReadiness() { lan?.reportPhoneStatus(awaitAcknowledgement = true) }
    suspend fun write(method: String, data: JSONObject = JSONObject(), revision: Long? = null) {
        val connection = lan ?: error("connection_failed")
        val epoch = generation.value
        check(pending.value.isEmpty()) { "operation_pending" }
        pending.value = method
        try { connection.write(method, data, revision) }
        finally { if (generation.value == epoch) pending.value = "" }
    }
    private fun launchLan(label: String, operation: suspend (LanConnection) -> Unit) {
        val connection = lan ?: return
        val epoch = generation.value
        if (pending.value.isNotEmpty()) return
        pending.value = label; error.value = ""
        scope.launch {
            try { operation(connection) }
            catch (e: CancellationException) { if (e is TimeoutCancellationException && generation.value == epoch) fail("connection_timeout") }
            catch (e: Exception) { if (generation.value == epoch) error.value = e.message ?: "operation_failed" }
            finally { if (generation.value == epoch) pending.value = "" }
        }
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
        if (isLan.value) {
            launchLan(type) { connection ->
                when (type) {
                    "refresh" -> connection.refresh()
                    "start", "stop" -> connection.write("rvc.session.$type")
                    "select" -> {
                        if (data.has("profile")) connection.write("rvc.preset.select", JSONObject().put("id", data.get("profile")))
                        else connection.write("rvc.voice.select", JSONObject().put("id", data.get("voice")))
                    }
                    "settings" -> connection.write("rvc.settings.update", data)
                    "play" -> connection.write("rvc.clip.play", data)
                    "clip" -> connection.write("rvc.clip.control", data)
                    else -> throw RpcFailure("method_not_found")
                }
            }
            return
        }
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
        if (isLan.value) {
            if (state.value == ConnState.RUNNING && route().input == RouteInput("mobile", deviceId)) lan?.send(pcm)
            return
        }
        val socket = ws ?: return
        if (state.value != ConnState.RUNNING) return
        if (socket.queueSize() > 192000) { fail("network_slow"); socket.cancel(); return }
        val bytes = ByteBuffer.allocate(pcm.size*2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(pcm)
        socket.send(bytes.array().toByteString())
    }
    @Synchronized fun fail(message: String) {
        lan?.close(); lan = null; canWrite.value = false
        timeout?.cancel(); heartbeat?.cancel(); ws?.cancel(); ws = null
        error.value = message; pending.value = ""; pendingRequest = ""; state.value = ConnState.ERROR
        onDisconnected()
    }
    @Synchronized fun disconnect() {
        onDisconnected()
        generation.value++; timeout?.cancel(); heartbeat?.cancel()
        lan?.close(); lan = null; isLan.value = false; canWrite.value = false
        sessionSnapshot.value = JSONObject(); controlState.value = JSONObject()
        val old = ws; ws = null; old?.cancel()
        pending.value = ""; pendingRequest = ""; catalog.value = JSONObject(); status.value = JSONObject(); state.value = ConnState.IDLE
    }
    fun call(path: String, method: String = "GET", body: RequestBody? = null): ByteArray {
        val call = synchronized(this) { http.newCall(request(path).method(method, body).build()) }
        call.execute().use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}: ${r.body?.string()?.take(120)}" }
            return r.body?.bytes() ?: ByteArray(0)
        }
    }

    fun download(path: String, destination: File) {
        try {
            val call = synchronized(this) { http.newCall(request(path).build()) }
            call.execute().use { r ->
                check(r.isSuccessful) { "HTTP ${r.code}" }
                destination.outputStream().use { out -> requireNotNull(r.body).byteStream().use { it.copyTo(out) } }
            }
        } catch (e: Exception) { destination.delete(); throw e }
    }
}
