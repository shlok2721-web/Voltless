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

/** Newline-delimited JSON over one RFCOMM socket. A reader coroutine feeds [inbox] so receives can time out. */
class ControlChannel(private val socket: BluetoothSocket, val remote: BluetoothDevice, scope: CoroutineScope) : Closeable {
    private val inbox = Channel<ControlMsg>(Channel.UNLIMITED)
    private val out = socket.outputStream
    @Volatile var isClosed = false
        private set

    init { scope.launch(Dispatchers.IO) { readLoop() } }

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
                            try { inbox.trySend(ControlMsg.parse(text)) }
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
            inbox.close()
            close()
        }
    }

    suspend fun send(msg: ControlMsg) = withContext(Dispatchers.IO) {
        val bytes = (msg.toLine() + "\n").toByteArray(Charsets.UTF_8)
        synchronized(out) { out.write(bytes); out.flush() }
    }

    /** Next message, or throws IOException if the channel closed / [timeoutMs] elapsed. */
    suspend fun recv(timeoutMs: Long = Long.MAX_VALUE): ControlMsg {
        val r = withTimeoutOrNull(timeoutMs) { inbox.receiveCatching() }
            ?: throw IOException("Timed out waiting for the laptop")
        return r.getOrNull() ?: throw IOException("Bluetooth control channel closed")
    }

    override fun close() {
        isClosed = true
        runCatching { socket.close() }
    }
}
