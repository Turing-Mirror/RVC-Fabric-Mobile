package com.turingmirror.rvcmobile.net

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class LanConnectionTest {
    private class Server : AutoCloseable {
        val requests = CopyOnWriteArrayList<JSONObject>()
        val uplink = CopyOnWriteArrayList<ByteArray>()
        val received = CopyOnWriteArrayList<ShortArray>()
        val notices = CopyOnWriteArrayList<String>()
        val connected = CompletableDeferred<Unit>()
        val conflict = AtomicBoolean(false)
        val holdStart = AtomicBoolean(false)
        var pendingStart: JSONObject? = null
        lateinit var rpc: WebSocket
        lateinit var audio: WebSocket
        var revision = 0L
        var generation = 0L
        var lease = JSONObject().put("holder", JSONObject.NULL)
        val server = MockWebServer()
        val connection: LanConnection
        init {
            val ca = HeldCertificate.Builder().certificateAuthority(1).build()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").signedBy(ca).build()
            val tls = HandshakeCertificates.Builder().heldCertificate(cert, ca.certificate).build()
            server.useHttps(tls.sslSocketFactory(), false)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (request.path == "/v1/rpc") {
                            rpc = webSocket
                            notify("session.ready", JSONObject().put("sessionId", "rpc-session").put("bootId", "boot").put("renewIntervalMs", 80))
                        } else {
                            audio = webSocket
                            webSocket.send(JSONObject().put("type", "welcome").put("protocol", 2).put("sample_rate", 48000).put("frame_samples", 960).toString())
                        }
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val message = JSONObject(text)
                        if (request.path == "/v1/rpc") {
                            requests.add(message)
                            val result = when (message.getString("method")) {
                                "rvc.session.get" -> snapshot()
                                "rvc.catalog" -> JSONObject().put("voices", JSONArray()).put("clips", JSONArray())
                                "control.acquire" -> {
                                    generation++
                                    lease = JSONObject().put("lease", "lease-$generation").put("generation", generation).put("mine", true)
                                        .put("expiresAt", System.currentTimeMillis() + 5000)
                                        .put("holder", JSONObject().put("device_id", "phone").put("session_id", "rpc-session"))
                                    lease
                                }
                                "control.renew" -> lease.put("expiresAt", System.currentTimeMillis() + 5000)
                                "control.release" -> JSONObject().put("holder", JSONObject.NULL).also { lease = it }
                                else -> {
                                    if (conflict.getAndSet(false)) {
                                        revision++
                                        rpc.send(JSONObject().put("jsonrpc", "2.0").put("id", message.get("id"))
                                            .put("error", JSONObject().put("code", -32000).put("message", "revision_conflict")).toString())
                                        return
                                    }
                                    if (message.getString("method") == "rvc.session.start" && holdStart.get()) { pendingStart = message; return }
                                    revision++
                                    snapshot()
                                }
                            }
                            reply(message, result)
                        } else when (message.optString("type")) {
                            "stream.attach" -> webSocket.send(JSONObject().put("type", "stream.attached").put("version", 2).put("streamId", 15)
                                .put("generation", 300).put("sampleRate", 48000).put("frameSamples", 960).toString())
                            "phone_status" -> webSocket.send(JSONObject().put("type", "ack").put("request_id", message.get("request_id")).toString())
                            else -> error("Business command sent on audio socket")
                        }
                    }
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) { uplink.add(bytes.toByteArray()) }
                })
            }
            server.start()
            val fingerprint = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(ca.certificate.publicKey.encoded))
            connection = LanConnection(InstanceTransport.client(UUID.randomUUID().toString(), 2, fingerprint), server.url("/").toString().trimEnd('/'), "fixture-token",
                onSnapshot = {}, onCatalog = {}, onAuthority = {}, onConnected = { connected.complete(Unit) },
                onFailure = { connected.completeExceptionally(IllegalStateException(it)); notices.add(it) }, onNotice = notices::add,
                audio = { received.add(it) }, phoneStatus = { JSONObject().put("microphone_ready", false).put("monitor_ready", true).put("injection_ready", false) })
        }
        fun snapshot() = JSONObject().put("bootId", "boot").put("revision", revision).put("streamId", 15).put("generation", 300)
            .put("engine", JSONObject().put("state", "idle")).put("route", LanRoute().json()).put("control", lease).put("tracks", JSONArray())
        fun reply(request: JSONObject, result: JSONObject) { rpc.send(JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString()) }
        fun notify(method: String, params: JSONObject) { rpc.send(JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params).toString()) }
        suspend fun start() { connection.start(); withTimeout(5000) { connected.await() } }
        override fun close() { connection.close(); server.close() }
    }
    private suspend fun until(check: () -> Boolean) = withTimeout(5000) { while (!check()) delay(10) }

    @Test fun realTlsRpcRenewsDuringSlowWritesAndNeverRetriesRevisionConflicts() = runBlocking {
        Server().use { server ->
            server.start()
            val connection = server.connection
            assertFalse(connection.control.canWrite())
            connection.acquire(false)
            assertTrue(connection.control.canWrite())
            server.holdStart.set(true)
            val start = async { connection.write("rvc.session.start") }
            until { server.pendingStart != null }
            until { server.requests.count { it.optString("method") == "control.renew" } >= 2 }
            server.revision++
            server.reply(server.pendingStart!!, server.snapshot())
            start.await()
            server.conflict.set(true)
            val before = server.requests.count { it.optString("method") == "rvc.clip.play" }
            assertEquals("revision_conflict", runCatching { connection.write("rvc.clip.play", JSONObject().put("id", "clip")) }.exceptionOrNull()?.message)
            assertEquals(before + 1, server.requests.count { it.optString("method") == "rvc.clip.play" })
            assertEquals(server.revision, connection.control.revision)
            assertTrue(connection.control.canWrite())
            connection.write("rvc.clip.control", JSONObject().put("action", "stop_all"))
            val write = server.requests.last { it.optString("method") == "rvc.clip.control" }.getJSONObject("params")
            assertEquals(1L, write.getLong("generation"))
            assertTrue(write.getString("requestId").isNotEmpty())
            server.notify("control.lost", server.lease)
            until { !connection.control.canWrite() }
            server.notify("rvc.session.changed", server.snapshot())
            assertFalse(connection.control.canWrite())
            connection.acquire(true)
            assertTrue(connection.control.canWrite())
            connection.release()
            assertFalse(connection.control.canWrite())
        }
    }
    @Test fun audioHandshakeReadinessAndDuplicateFilteringUseSeparateSocket() = runBlocking {
        Server().use { server ->
            server.start()
            server.connection.reportPhoneStatus(awaitAcknowledgement = true)
            val pcm = ShortArray(960) { 123 }
            val codec = AudioFrameCodec().apply { update(15, 300) }
            val frame = codec.encode(pcm)!!
            server.audio.send(frame.toByteString()); server.audio.send(frame.toByteString())
            until { server.received.isNotEmpty() }
            server.connection.send(pcm)
            until { server.uplink.isNotEmpty() }
            assertArrayEquals(pcm, codec.decode(server.uplink.single()))
            assertEquals(1, server.received.size)
            assertTrue(server.requests.none { it.has("type") })
        }
    }
}
