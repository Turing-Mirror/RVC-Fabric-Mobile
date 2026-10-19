package com.turingmirror.rvcmobile.vm

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class ModuleBroker(private val context: Context) {
    @Volatile private var server: LocalServerSocket? = null
    private var acceptThread: Thread? = null
    private val peers = ConcurrentHashMap<LocalSocket, ArrayBlockingQueue<ShortArray>>()
    fun start() {
        val listener = LocalServerSocket(SOCKET)
        server = listener
        acceptThread = Thread({
            while (server != null) {
                val socket = try { listener.accept() } catch (_: Exception) { break }
                if (server !== listener) { socket.close(); break }
                val allowed = context.getSharedPreferences("mobile", 0)
                    .getString("targets", ModuleProvider.DEFAULT_TARGETS)!!.split(',').map { it.trim() }.toSet()
                val packages = context.packageManager.getPackagesForUid(socket.peerCredentials.uid) ?: emptyArray()
                if (packages.none { it in allowed }) { socket.close(); continue }
                val queue = ArrayBlockingQueue<ShortArray>(100)
                peers[socket] = queue
                Thread({ serve(socket, queue) }, "module-pcm").start()
            }
        }, "module-broker").also { it.start() }
    }
    fun publish(pcm: ShortArray) {
        peers.values.forEach { q -> if (!q.offer(pcm)) { q.clear(); q.offer(pcm) } }
    }
    private fun serve(socket: LocalSocket, queue: ArrayBlockingQueue<ShortArray>) {
        try {
            socket.soTimeout = 10000
            val input = DataInputStream(socket.inputStream)
            val output = DataOutputStream(socket.outputStream)
            var chunk = ShortArray(0)
            var pos = 0.0
            while (server != null) {
                val frames = input.readInt()
                val rate = input.readInt()
                val channels = input.readInt()
                require(frames in 1..48000 && rate in 8000..192000 && channels in 1..2)
                val bytes = ByteArray(frames*channels*2)
                val enabled = context.getSharedPreferences("mobile", 0).getBoolean("inject", false)
                for (frame in 0 until frames) {
                    while (pos >= chunk.size) {
                        pos -= chunk.size
                        chunk = queue.poll(30, TimeUnit.MILLISECONDS) ?: ShortArray(960)
                    }
                    val s = if (enabled) chunk[pos.toInt()].toInt() else 0
                    pos += 48000.0/rate
                    for (c in 0 until channels) {
                        val i = (frame*channels+c)*2
                        bytes[i] = s.toByte(); bytes[i+1] = (s shr 8).toByte()
                    }
                }
                output.write(bytes); output.flush()
            }
        } catch (_: Exception) { } finally { peers.remove(socket); runCatching { socket.close() } }
    }
    fun stop() {
        val old = server; server = null
        if (old != null) {
            // Closing an fd on another thread does not cancel Linux accept().
            // Wake it first, then wait for it to release the abstract address.
            runCatching { LocalSocket().use { it.connect(LocalSocketAddress(SOCKET)) } }
            runCatching { old.close() }
            acceptThread?.join(1000)
            acceptThread = null
        }
        peers.keys.forEach { runCatching { it.close() } }; peers.clear()
    }
    companion object { const val SOCKET = "rvc-fabric-mobile-pcm-v1" }
}
