package com.voltless.priv.shizuku

import android.os.IBinder
import android.os.ParcelFileDescriptor
import moe.shizuku.server.IRemoteProcess
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** Server side of Shizuku's `Shizuku.newProcess()` — a child process whose streams are piped over Binder. */
class RemoteProcessHolder(private val process: Process, token: IBinder?) : IRemoteProcess.Stub() {
    private var stdin: ParcelFileDescriptor? = null
    private var stdout: ParcelFileDescriptor? = null

    init {
        // Don't leave a process running for a client that died.
        try {
            token?.linkToDeath({ runCatching { if (alive()) destroy() } }, 0)
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    override fun getOutputStream(): ParcelFileDescriptor {
        stdin?.let { return it }
        return pipeTo(process.outputStream).also { stdin = it }
    }

    @Synchronized
    override fun getInputStream(): ParcelFileDescriptor {
        stdout?.let { return it }
        return pipeFrom(process.inputStream).also { stdout = it }
    }

    override fun getErrorStream(): ParcelFileDescriptor = pipeFrom(process.errorStream)

    override fun waitFor(): Int = process.waitFor()

    override fun exitValue(): Int = process.exitValue()

    override fun destroy() = process.destroy()

    override fun alive(): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    override fun waitForTimeout(timeout: Long, unit: String): Boolean =
        process.waitFor(timeout, TimeUnit.valueOf(unit))

    private fun pipeFrom(input: InputStream): ParcelFileDescriptor {
        val pipe = ParcelFileDescriptor.createPipe()
        pump(input, ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]))
        return pipe[0]
    }

    private fun pipeTo(output: OutputStream): ParcelFileDescriptor {
        val pipe = ParcelFileDescriptor.createPipe()
        pump(ParcelFileDescriptor.AutoCloseInputStream(pipe[0]), output)
        return pipe[1]
    }

    private fun pump(from: InputStream, to: OutputStream) {
        Thread({
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = from.read(buf)
                    if (n <= 0) break
                    to.write(buf, 0, n)
                    to.flush()
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { from.close() }
                runCatching { to.close() }
            }
        }, "voltless-shizuku-pipe").apply { isDaemon = true; start() }
    }
}
