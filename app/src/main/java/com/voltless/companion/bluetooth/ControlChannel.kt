package com.voltless.companion.bluetooth

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.util.Log
import com.voltless.companion.protocol.ControlMsg
import com.voltless.companion.protocol.ProtocolException
import com.voltless.companion.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Newline-delimited JSON over one RFCOMM socket. The channel is long-lived and shared: a reader coroutine routes every
 * incoming message by `session_id`. A transfer registers its session with [session] and then sees only its own
 * messages; everything else (new offers from the laptop, stray late messages) lands in [idle], which the engine's
 * idle loop consumes. This lets an outgoing transfer and the idle listener use the same socket without stealing
 * each other's messages.
 */
class ControlChannel(private val socket: BluetoothSocket, val remote: BluetoothDevice, scope: CoroutineScope) : Closeable {
    private val general = Channel<ControlMsg>(Channel.UNLIMITED)
    private val routes = ConcurrentHashMap<String, Channel<ControlMsg>>()
    private val out = socket.outputStream
    @Volatile var isClosed = false
        private set

    /** A stream of messages with a receive timeout. Closing a session inbox unregisters its route. */
    inner class Inbox internal constructor(private val queue: Channel<ControlMsg>, private val routeKey: String?) : Closeable {
        /** Next message, or throws IOException if the channel closed / [timeoutMs] elapsed. */
        suspend fun recv(timeoutMs: Long = Long.MAX_VALUE): ControlMsg {
            val r = withTimeoutOrNull(timeoutMs) { queue.receiveCatching() }
                ?: throw IOException("Timed out waiting for the laptop")
            return r.getOrNull() ?: throw IOException("Bluetooth control channel closed")
        }

        override fun close() {
            if (routeKey != null) routes.remove(routeKey)
        }
    }

    /** Messages that belong to no registered session. */
    val idle = Inbox(general, null)

    /** Registers [id]; from now on messages with this session id are delivered only to the returned inbox. */
    fun session(id: String): Inbox {
        val q = Channel<ControlMsg>(Channel.UNLIMITED)
        routes[id] = q
        return Inbox(q, id)
    }

    init { scope.launch(Dispatchers.IO) { readLoop() } }

    private fun dispatch(msg: ControlMsg) {
        val q = routes[msg.sessionId]
        if (q != null) q.trySend(msg) else general.trySend(msg)
    }

    private fun readLoop() {
        try {
            val input = socket.inputStream
            val line = ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            while (true) {
                val n = input.read(tmp)
                if (n < 0) break
                for (i in 0 until n) {
                    val b = tmp[i]
                    if (b == '\n'.code.toByte()) {
                        if (line.size() > 0) {
                            val text = line.toString(Charsets.UTF_8.name())
                            line.reset()
                            try { dispatch(ControlMsg.parse(text)) }
                            catch (e: ProtocolException) { Log.w("Voltless", "ignored control line: ${e.message}") }
                        }
                    } else {
                        line.write(b.toInt())
                        if (line.size() > Wire.MAX_LINE) throw IOException("control line too long")
                    }
                }
            }
        } catch (_: IOException) {
        } finally {
            general.close()
            routes.values.forEach { it.close() }
            close()
        }
    }

    suspend fun send(msg: ControlMsg) = withContext(Dispatchers.IO) {
        val bytes = (msg.toLine() + "\n").toByteArray(Charsets.UTF_8)
        synchronized(out) { out.write(bytes); out.flush() }
    }

    override fun close() {
        isClosed = true
        runCatching { socket.close() }
    }
}
