package com.voltless.companion.transfer

import com.voltless.companion.protocol.Wire
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest

fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** An established TCP connection plus the per-session cipher. `first` is a pre-read, already authenticated frame. */
class SecureConn(val socket: Socket, key: ByteArray, var first: ByteArray? = null) : Closeable {
    private val cipher = FrameCipher(key)
    val uploaderWriter by lazy { FrameWriter(socket.getOutputStream(), cipher, DIR_UPLOADER) }
    val downloaderReader by lazy { FrameReader(socket.getInputStream(), cipher, DIR_DOWNLOADER) }
    val uploaderReader by lazy { FrameReader(socket.getInputStream(), cipher, DIR_UPLOADER) }
    val downloaderWriter by lazy { FrameWriter(socket.getOutputStream(), cipher, DIR_DOWNLOADER) }
    override fun close() { runCatching { socket.close() } }
}

object Streaming {
    /** Fills [buf] as far as possible; returns bytes read (0 only at EOF). */
    private fun fill(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val k = input.read(buf, n, buf.size - n)
            if (k < 0) break
            n += k
        }
        return n
    }

    /** SHA-256 and byte count of a stream, bounded memory. */
    fun hashStream(input: InputStream, check: () -> Unit, onBytes: (Long) -> Unit): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(Wire.CHUNK)
        var total = 0L
        while (true) {
            check()
            val n = fill(input, buf)
            if (n == 0) break
            md.update(buf, 0, n); total += n; onBytes(total)
            if (n < buf.size) break
        }
        return hex(md.digest()) to total
    }

    /** Uploader side: stream chunks, EOF frame, then verify the receiver's SHA-256 ack. */
    fun upload(conn: SecureConn, input: InputStream, check: () -> Unit, onBytes: (Long) -> Unit) {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(Wire.CHUNK)
        val w = conn.uploaderWriter
        var sent = 0L
        while (true) {
            check()
            val n = fill(input, buf)
            if (n == 0) break
            md.update(buf, 0, n)
            w.write(buf, n)
            sent += n; onBytes(sent)
            if (n < buf.size) break
        }
        w.write(buf, 0) // empty frame = end of file
        val ack = String(conn.downloaderReader.read(), Charsets.US_ASCII)
        val ours = hex(md.digest())
        if (!ack.equals(ours, ignoreCase = true)) throw IOException("Integrity check failed: receiver computed $ack, we computed $ours")
    }

    /** Downloader side: write to [out], enforce size, send our hash as the ack, then compare to the announced hash. */
    fun download(conn: SecureConn, out: OutputStream, expectedSize: Long, expectedSha: String, check: () -> Unit, onBytes: (Long) -> Unit) {
        val md = MessageDigest.getInstance("SHA-256")
        val r = conn.uploaderReader
        var received = 0L
        var pending = conn.first
        conn.first = null
        while (true) {
            check()
            val chunk = pending ?: r.read()
            pending = null
            if (chunk.isEmpty()) break
            received += chunk.size
            if (received > expectedSize) throw IOException("Received more data than announced ($expectedSize bytes)")
            md.update(chunk)
            out.write(chunk)
            onBytes(received)
        }
        if (received != expectedSize) throw IOException("Received $received bytes, expected $expectedSize")
        out.flush()
        val ours = hex(md.digest())
        conn.downloaderWriter.write(ours.toByteArray(Charsets.US_ASCII), ours.length)
        if (!ours.equals(expectedSha, ignoreCase = true)) throw IOException("Integrity check failed: expected $expectedSha, got $ours")
    }
}
