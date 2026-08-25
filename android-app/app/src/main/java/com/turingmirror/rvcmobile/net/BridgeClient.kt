package com.turingmirror.rvcmobile.net

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class ConnState { IDLE, CONNECTING, CONNECTED, RUNNING, ERROR }

data class ServerStatus(
    val ringMs: Double = 0.0,
    val procMs: Double = 0.0,
    val underruns: Int = 0
)

class BridgeClient(
    private val onAudioOut: (ShortArray) -> Unit
) {
    private val _state = MutableStateFlow(ConnState.IDLE)
    val state: StateFlow<ConnState> = _state

    private val _errorMsg = MutableStateFlow<String?>(null)
    val errorMsg: StateFlow<String?> = _errorMsg

    private val _voices = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val voices: StateFlow<List<Pair<String, String>>> = _voices

    private val _status = MutableStateFlow(ServerStatus())
    val status: StateFlow<ServerStatus> = _status

    var currentVoice: String = "passthrough"
        private set

    private var ws: WebSocket? = null
    private var udp: DatagramSocket? = null
    private var session = -1
    private var serverAddr: InetAddress? = null
    private var dataPort = 0
    private var host = ""
    private val outSeq = AtomicInteger(0)
    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .build()

    fun connect(host: String, token: String) {
        this.host = host
        _state.value = ConnState.CONNECTING
        _errorMsg.value = null
        serverAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
        if (serverAddr == null) {
            fail("无法连接到电脑。请确认电脑端服务已启动，且手机与电脑处于同一网络。")
            return
        }
        val req = Request.Builder().url("ws://$host:${CONTROL_PORT}").build()
        ws = client.newWebSocket(req, listener(token))
        udp = DatagramSocket().apply { soTimeout = 50 }
        Thread({ udpLoop() }, "udp-rx").start()
    }

    fun disconnect() {
        ws?.close(1000, null)
        ws = null
        udp?.close()
        udp = null
        _state.value = ConnState.IDLE
    }

    fun start() {
        send("""{"type":"start"}""")
    }

    fun stop() {
        send("""{"type":"stop"}""")
    }

    fun setVoice(id: String) {
        currentVoice = id
        send(JSONObject().put("type", "set_voice").put("voice", id).toString())
    }

    private fun listener(token: String) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val hello = JSONObject()
                .put("type", "hello")
                .put("token", token)
                .put("device_name", android.os.Build.MODEL)
                .put("app_version", "0.1.0")
            webSocket.send(hello.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleJson(JSONObject(text), webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (_state.value != ConnState.IDLE) {
                fail("连接已断开。请检查网络后重新连接。")
            }
        }
    }

    private fun handleJson(m: JSONObject, socket: WebSocket) {
        when (m.optString("type")) {
            "welcome" -> {
                if (m.optString("token_error").isNotEmpty()) {
                    fail("配对码不正确。请核对电脑端窗口中显示的配对码。")
                    return
                }
                session = m.optInt("session", -1)
                dataPort = DATA_PORT
                _voices.value = m.optJSONArray("voices")?.let { arr ->
                    (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        o.getString("id") to o.getString("name")
                    }
                } ?: emptyList()
                _state.value = ConnState.CONNECTED
                bindUdp()
            }
            "started" -> _state.value = ConnState.RUNNING
            "stopped" -> _state.value = ConnState.CONNECTED
            "voice_changed" -> if (m.optBoolean("ok")) currentVoice = m.optString("voice")
            "error" -> {
                if (m.optString("code") == "bad_token") {
                    fail("配对码不正确。请核对电脑端窗口中显示的配对码。")
                }
            }
            "status" -> _status.value = ServerStatus(
                ringMs = m.optDouble("ring_ms", 0.0),
                procMs = m.optDouble("proc_ms", 0.0),
                underruns = m.optInt("underruns", 0)
            )
        }
    }

    private fun bindUdp() {
        val port = udp?.localPort ?: return
        send(JSONObject().put("type", "udp_bind").put("port", port).toString())
    }

    fun sendMicFrame(pcm: ShortArray) {
        val sock = udp ?: return
        val addr = serverAddr ?: return
        if (session < 0 || _state.value != ConnState.RUNNING) return
        val payload = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            payload[i * 2] = (pcm[i].toInt() and 0xFF).toByte()
            payload[i * 2 + 1] = ((pcm[i].toInt() shr 8) and 0xFF).toByte()
        }
        val pkt = UdpPacket.pack(UdpPacket.TYPE_AUDIO_IN, outSeq.getAndIncrement(), session, 0, payload)
        runCatching { sock.send(DatagramPacket(pkt, pkt.size, addr, dataPort)) }
    }

    private fun udpLoop() {
        val buf = ByteArray(65536)
        while (udp != null && !udp!!.isClosed) {
            try {
                val p = DatagramPacket(buf, buf.size)
                udp?.receive(p) ?: break
                val pkt = UdpPacket.unpack(buf, p.length) ?: continue
                if (pkt.session != session) continue
                if (pkt.type == UdpPacket.TYPE_AUDIO_OUT) {
                    val pcm = ShortArray(pkt.payload.size / 2)
                    for (i in pcm.indices) {
                        pcm[i] = ((pkt.payload[i * 2 + 1].toInt() shl 8) or (pkt.payload[i * 2].toInt() and 0xFF)).toShort()
                    }
                    onAudioOut(pcm)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun send(json: String): Boolean = ws?.send(json) ?: false

    fun notifyError(msg: String) = fail(msg)

    private fun fail(msg: String) {
        _errorMsg.value = msg
        _state.value = ConnState.ERROR
        ws?.cancel()
    }

    companion object {
        const val CONTROL_PORT = 8787
        const val DATA_PORT = 8788
    }
}
