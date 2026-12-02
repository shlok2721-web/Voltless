package com.voltless.companion.core

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.OpenableColumns
import com.voltless.companion.bluetooth.BtManager
import com.voltless.companion.bluetooth.ControlChannel
import com.voltless.companion.hotspot.HotspotManager
import com.voltless.companion.protocol.ControlMsg
import com.voltless.companion.protocol.Endpoint
import com.voltless.companion.protocol.Wire
import com.voltless.companion.transfer.SecureConn
import com.voltless.companion.transfer.Streaming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

enum class Phase { IDLE, PREPARING, CONNECTING_BT, WAITING_ACCEPT, STARTING_HOTSPOT, WAITING_LINUX, TRANSFERRING, DONE, FAILED, CANCELLED }

data class TransferUi(
    val phase: Phase = Phase.IDLE,
    val sending: Boolean = true,
    val name: String = "",
    val size: Long = 0,
    val done: Long = 0,
    val bytesPerSec: Long = 0,
    val detail: String = "",
    val savedUri: Uri? = null,
) {
    val active get() = phase != Phase.IDLE && phase != Phase.DONE && phase != Phase.FAILED && phase != Phase.CANCELLED
    val fraction get() = if (size > 0) (done.toFloat() / size).coerceIn(0f, 1f) else 0f
}

data class IncomingOffer(val sessionId: String, val name: String, val size: Long, val from: String)

private class Session(val id: String) {
    private val closeables = CopyOnWriteArrayList<Closeable>()
    @Volatile var cancelled = false
    fun <T : Closeable> track(c: T): T { closeables += c; return c }
    fun abortIo() = closeables.forEach { runCatching { it.close() } }
}

private const val ACCEPT_TIMEOUT_MS = 120_000L
private const val DIRECT_WAIT_MS = 6_000L
private const val JOIN_WAIT_MS = 75_000L
private const val OFFER_DECISION_MS = 60_000L
private const val IDLE_CONTROL_MS = 15 * 60_000L

class TransferEngine(
    private val ctx: Context,
    private val prefs: Prefs,
    private val bt: BtManager,
    private val hotspot: HotspotManager,
    private val notifier: Notifier,
    private val scope: CoroutineScope,
) {
    val ui = MutableStateFlow(TransferUi())
    val pendingOffer = MutableStateFlow<IncomingOffer?>(null)
    /** True while a transfer (either direction) owns the engine. */
    val busy = MutableStateFlow(false)

    private val busyFlag = AtomicBoolean(false)
    private var job: Job? = null
    @Volatile private var session: Session? = null
    private var decision: CompletableDeferred<Boolean>? = null
    private val rng = SecureRandom()

    // ------------------------------------------------------------------ public API

    fun send(uri: Uri) {
        if (!busyFlag.compareAndSet(false, true)) { ui.value = TransferUi(Phase.FAILED, detail = "Another transfer is already in progress."); return }
        busy.value = true
        job = scope.launch { runSend(uri) }
    }

    fun cancel() {
        session?.let { it.cancelled = true; it.abortIo() }
        decision?.complete(false)
        job?.cancel()
    }

    fun respondToOffer(accept: Boolean) { decision?.complete(accept) }

    fun dismissResult() { if (!ui.value.active) ui.value = TransferUi() }

    /** Entry point for every RFCOMM connection the laptop opens to us. */
    suspend fun handleIncoming(chan: ControlChannel) {
        try {
            while (true) {
                when (val msg = chan.recv(IDLE_CONTROL_MS)) {
                    is ControlMsg.SendOffer -> runReceive(chan, msg)
                    is ControlMsg.ReceiveRequest ->
                        chan.send(ControlMsg.Reject(msg.sessionId, "This phone does not serve pull requests; use Send on the phone instead."))
                    else -> {}
                }
            }
        } catch (_: IOException) {
        } finally {
            chan.close()
        }
    }

    // ------------------------------------------------------------------ Android -> Linux

    private suspend fun runSend(uri: Uri) {
        val s = Session(UUID.randomUUID().toString())
        session = s
        var meta = Meta(uri.lastPathSegment ?: "file", -1)
        var chan: ControlChannel? = null
        var server: ServerSocket? = null
        var lease: HotspotManager.Lease? = null
        var pfd: ParcelFileDescriptor? = null
        val wake = acquireWake()
        val speed = Speed()
        try {
            set(Phase.PREPARING, true, meta.name, 0, "Reading file…")
            val device = bt.registeredDevice() ?: throw UserError("No laptop is registered. Open Settings and choose your laptop.")
            meta = readMeta(uri)
            val file: ParcelFileDescriptor = withContext(Dispatchers.IO) { ctx.contentResolver.openFileDescriptor(uri, "r") } ?: throw UserError("Cannot open the selected file.")
            pfd = file
            val check = { if (s.cancelled) throw CancellationException("cancelled") }

            set(Phase.PREPARING, true, meta.name, meta.size, "Calculating checksum…")
            val (sha, realSize) = withContext(Dispatchers.IO) {
                Streaming.hashStream(openStream(file, uri, s), check) { b -> progress(b, meta.size, speed, "Calculating checksum…", Phase.PREPARING) }
            }
            meta = meta.copy(size = realSize)

            val srv = s.track(ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(Wire.TRANSFER_PORT), 4) })
            server = srv
            val key = ByteArray(32).also { rng.nextBytes(it) }

            set(Phase.CONNECTING_BT, true, meta.name, meta.size, "Connecting to ${device.name ?: "laptop"} over Bluetooth…")
            val ctl = s.track(bt.connect(device))
            chan = ctl

            val ip = Net.preferredEndpointIp(ctx, prefs.reuseWifi.value)
            ctl.send(ControlMsg.SendOffer(s.id, meta.name, meta.size, sha, Endpoint(ip, Wire.TRANSFER_PORT), key))
            set(Phase.WAITING_ACCEPT, true, meta.name, meta.size, "Waiting for the laptop to accept…")
            when (val r = awaitReply(ctl, s.id, ACCEPT_TIMEOUT_MS)) {
                is ControlMsg.Accept -> {}
                is ControlMsg.Reject -> throw UserError("The laptop declined: ${r.reason}")
                else -> throw UserError("The laptop cancelled the transfer.")
            }

            var conn: SecureConn? = null
            if (ip != null) {
                set(Phase.WAITING_LINUX, true, meta.name, meta.size, "Using the existing network…")
                conn = acceptConnection(srv, DIRECT_WAIT_MS, key, false, s)
            }
            if (conn == null) {
                set(Phase.STARTING_HOTSPOT, true, meta.name, meta.size, "Starting hotspot…")
                lease = hotspot.ensureActive()
                ctl.send(ControlMsg.HotspotInfo(s.id, lease.access.ssid, lease.access.password, Endpoint(lease.access.ip, Wire.TRANSFER_PORT)))
                set(Phase.WAITING_LINUX, true, meta.name, meta.size, "Waiting for the laptop to join the hotspot…")
                conn = acceptConnection(srv, JOIN_WAIT_MS, key, false, s)
                    ?: throw UserError("The laptop did not join the hotspot in time.")
            }
            val tcp: SecureConn = s.track(conn!!)
            // The key is only valid for the TCP session it was announced for; the listener is no longer needed.
            runCatching { srv.close() }

            val done = CompletableDeferred<ControlMsg.Done>()
            val watcher = scope.launch { watchControl(ctl, s, done) }
            try {
                set(Phase.TRANSFERRING, true, meta.name, meta.size, "Sending…")
                withContext(Dispatchers.IO) {
                    Streaming.upload(tcp, openStream(file, uri, s), check) { b -> progress(b, meta.size, speed, "Sending…", Phase.TRANSFERRING) }
                }
            } finally { watcher.cancel() }

            val finalDone = withTimeoutOrNull(8_000) { done.await() }
            if (finalDone != null && !finalDone.ok) throw UserError("The laptop reported: ${finalDone.message}")
            runCatching { ctl.send(ControlMsg.Done(s.id, true, "ok")) }
            finish(true, true, meta, "Sent to ${device.name ?: "laptop"}", null)
        } catch (e: Throwable) {
            handleFailure(e, s, chan, true, meta)
        } finally {
            withContext(NonCancellable) {
                s.abortIo(); runCatching { pfd?.close() }
                hotspot.release(lease)
                chan?.close()
                release(wake)
            }
            endSession(s)
        }
    }

    // ------------------------------------------------------------------ Linux -> Android

    private suspend fun runReceive(chan: ControlChannel, offer: ControlMsg.SendOffer) {
        if (!busyFlag.compareAndSet(false, true)) {
            chan.send(ControlMsg.Reject(offer.sessionId, "Phone is busy with another transfer"))
            return
        }
        busy.value = true
        val s = Session(offer.sessionId)
        session = s
        job = kotlinx.coroutines.currentCoroutineContext()[Job]
        val from = chan.remote.name ?: "laptop"
        var meta = Meta(offer.filename, offer.size)
        var server: ServerSocket? = null
        var lease: HotspotManager.Lease? = null
        var target: IncomingFile? = null
        val wake = acquireWake()
        val speed = Speed()
        try {
            val safe = sanitizeFileName(offer.filename)
            val validSession = runCatching { UUID.fromString(offer.sessionId) }.isSuccess
            val validHash = Regex("^[0-9a-fA-F]{64}$").matches(offer.sha256)
            if (safe == null || !validSession || !validHash || offer.size < 0) {
                chan.send(ControlMsg.Reject(offer.sessionId, "Invalid offer"))
                throw UserError("Ignored an invalid offer from the laptop.")
            }
            meta = Meta(safe, offer.size)
            set(Phase.WAITING_ACCEPT, false, safe, offer.size, "Waiting for your decision…")

            val accepted = if (prefs.autoAccept.value) true else {
                val d = CompletableDeferred<Boolean>()
                decision = d
                val incoming = IncomingOffer(offer.sessionId, safe, offer.size, from)
                pendingOffer.value = incoming
                notifier.showOffer(incoming)
                try { withTimeoutOrNull(OFFER_DECISION_MS) { d.await() } ?: false }
                finally { decision = null; pendingOffer.value = null; notifier.clearOffer() }
            }
            if (!accepted) {
                chan.send(ControlMsg.Reject(offer.sessionId, "Declined on the phone"))
                set(Phase.CANCELLED, false, safe, offer.size, "Declined")
                return
            }
            chan.send(ControlMsg.Accept(offer.sessionId))

            val check = { if (s.cancelled) throw CancellationException("cancelled") }
            val key = offer.key
            var conn: SecureConn? = null
            val theirIp = offer.endpoint.ip
            if (theirIp != null && Net.isOnLocalSubnet(theirIp)) {
                set(Phase.WAITING_LINUX, false, safe, offer.size, "Connecting to the laptop…")
                conn = connectTo(theirIp, offer.endpoint.port, key, s)
            }
            if (conn == null) {
                val srv = s.track(ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(Wire.TRANSFER_PORT), 4) })
                server = srv
                set(Phase.STARTING_HOTSPOT, false, safe, offer.size, "Starting hotspot…")
                lease = hotspot.ensureActive()
                chan.send(ControlMsg.HotspotInfo(offer.sessionId, lease.access.ssid, lease.access.password, Endpoint(lease.access.ip, Wire.TRANSFER_PORT)))
                set(Phase.WAITING_LINUX, false, safe, offer.size, "Waiting for the laptop to join the hotspot…")
                conn = acceptConnection(srv, JOIN_WAIT_MS, key, true, s) ?: throw UserError("The laptop did not join the hotspot in time.")
                runCatching { srv.close() }
            }
            val tcp: SecureConn = s.track(conn!!)

            val watcherDone = CompletableDeferred<ControlMsg.Done>()
            val watcher = scope.launch { watchControl(chan, s, watcherDone) }
            try {
                target = withContext(Dispatchers.IO) { Storage.create(ctx, prefs.saveTree.value, safe) }
                set(Phase.TRANSFERRING, false, safe, offer.size, "Receiving…")
                val t = target!!
                withContext(Dispatchers.IO) {
                    Streaming.download(tcp, t.out, offer.size, offer.sha256, check) { b -> progress(b, offer.size, speed, "Receiving…", Phase.TRANSFERRING) }
                    t.commit()
                }
            } finally { watcher.cancel() }

            runCatching { chan.send(ControlMsg.Done(offer.sessionId, true, "ok")) }
            finish(true, false, meta, "Received from $from", target?.uri)
        } catch (e: Throwable) {
            target?.discard()
            handleFailure(e, s, chan, false, meta)
        } finally {
            withContext(NonCancellable) {
                s.abortIo()
                hotspot.release(lease)
                release(wake)
            }
            endSession(s)
        }
    }

    // ------------------------------------------------------------------ helpers

    private data class Meta(val name: String, val size: Long)

    private suspend fun readMeta(uri: Uri): Meta = withContext(Dispatchers.IO) {
        var name: String? = null
        var size = -1L
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
            }
        }
        Meta(sanitizeFileName(name ?: uri.lastPathSegment ?: "file") ?: "file", size)
    }

    /** Fresh stream positioned at 0 (seeks the shared descriptor; reopens the URI if it is not seekable). */
    private fun openStream(pfd: ParcelFileDescriptor, uri: Uri, s: Session): InputStream {
        val fis = FileInputStream(pfd.fileDescriptor)
        return try {
            fis.channel.position(0)
            fis
        } catch (_: IOException) {
            s.track(ctx.contentResolver.openInputStream(uri) ?: throw IOException("Cannot reopen the file"))
        }
    }

    private suspend fun awaitReply(chan: ControlChannel, id: String, timeoutMs: Long): ControlMsg {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) throw UserError("The laptop did not answer in time.")
            val m = chan.recv(left)
            if (m.sessionId != id) continue
            if (m is ControlMsg.Accept || m is ControlMsg.Reject || m is ControlMsg.Cancel) return m
        }
    }

    /** Watches the control link during the TCP transfer for Cancel / Done from the laptop. */
    private suspend fun watchControl(chan: ControlChannel, s: Session, done: CompletableDeferred<ControlMsg.Done>) {
        try {
            while (true) {
                val m = chan.recv()
                if (m.sessionId != s.id) continue
                when (m) {
                    is ControlMsg.Cancel -> { s.cancelled = true; s.abortIo() }
                    is ControlMsg.Done -> done.complete(m)
                    else -> {}
                }
            }
        } catch (_: IOException) {
            // Bluetooth dropped: the Wi-Fi transfer may still complete.
        }
    }

    /**
     * Waits for the laptop to connect. With [authenticate] (we are the receiver) the first frame must decrypt, so stray
     * connections are dropped; otherwise (we are the sender) the first connection wins and is protected by the key
     * because everything we send is encrypted and the final ack must match.
     */
    private suspend fun acceptConnection(server: ServerSocket, timeoutMs: Long, key: ByteArray, authenticate: Boolean, s: Session): SecureConn? {
        val end = System.currentTimeMillis() + timeoutMs
        return ioCancellable(onCancel = { server.close() }) {
            var result: SecureConn? = null
            while (result == null) {
                if (s.cancelled) throw CancellationException("cancelled")
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                server.soTimeout = minOf(left, 1000L).toInt()
                val sock = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                sock.tcpNoDelay = true
                sock.soTimeout = 30_000
                val c = SecureConn(sock, key)
                if (!authenticate) {
                    result = c
                } else {
                    try {
                        c.first = c.uploaderReader.read()
                        result = c
                    } catch (_: IOException) { c.close() }
                }
            }
            result
        }
    }

    private suspend fun connectTo(ip: String, port: Int, key: ByteArray, s: Session): SecureConn? {
        val sock = Socket()
        s.track(sock)
        return try {
            ioCancellable(onCancel = { sock.close() }) {
                sock.connect(InetSocketAddress(ip, port), 4_000)
                sock.tcpNoDelay = true
                sock.soTimeout = 30_000
                SecureConn(sock, key)
            }
        } catch (e: IOException) { runCatching { sock.close() }; null }
    }

    private class Speed { var t0 = System.nanoTime(); var b0 = 0L; var bps = 0L; var lastUi = 0L }

    private fun progress(bytes: Long, total: Long, sp: Speed, detail: String, phase: Phase) {
        val now = System.nanoTime()
        if (now - sp.lastUi < 150_000_000L && bytes != total) return
        sp.lastUi = now
        val dt = (now - sp.t0) / 1e9
        if (dt >= 1.0) { sp.bps = ((bytes - sp.b0) / dt).toLong(); sp.t0 = now; sp.b0 = bytes }
        ui.value = ui.value.copy(phase = phase, done = bytes, size = if (total > 0) total else ui.value.size, bytesPerSec = sp.bps, detail = detail)
    }

    private fun set(phase: Phase, sending: Boolean, name: String, size: Long, detail: String) {
        ui.value = TransferUi(phase, sending, name, size, 0, 0, detail)
    }

    private fun finish(ok: Boolean, sending: Boolean, meta: Meta, message: String, saved: Uri?) {
        ui.value = TransferUi(Phase.DONE, sending, meta.name, meta.size, meta.size, 0, message, saved)
        prefs.addHistory(HistoryItem(System.currentTimeMillis(), sending, meta.name, meta.size, ok, message))
        notifier.showResult("Transfer complete", "${meta.name} — $message")
    }

    private suspend fun handleFailure(e: Throwable, s: Session, chan: ControlChannel?, sending: Boolean, meta: Meta) {
        val userCancelled = s.cancelled || e is CancellationException
        if (userCancelled) {
            withContext(NonCancellable) { runCatching { chan?.send(ControlMsg.Cancel(s.id)) } }
            ui.value = TransferUi(Phase.CANCELLED, sending, meta.name, meta.size, 0, 0, "Cancelled")
            prefs.addHistory(HistoryItem(System.currentTimeMillis(), sending, meta.name, meta.size, false, "Cancelled"))
            return
        }
        val msg = if (e is UserError) e.message ?: "Failed" else e.message ?: e.javaClass.simpleName
        withContext(NonCancellable) { runCatching { chan?.send(ControlMsg.Done(s.id, false, msg)) } }
        ui.value = TransferUi(Phase.FAILED, sending, meta.name, meta.size, 0, 0, msg)
        prefs.addHistory(HistoryItem(System.currentTimeMillis(), sending, meta.name, meta.size, false, msg))
        notifier.showResult("Transfer failed", "${meta.name} — $msg")
    }

    private fun endSession(s: Session) {
        if (session === s) session = null
        job = null
        busyFlag.set(false)
        busy.value = false
    }

    private fun acquireWake(): PowerManager.WakeLock? = runCatching {
        ctx.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Voltless:transfer").apply { acquire(2 * 60 * 60 * 1000L) }
    }.getOrNull()

    private fun release(w: PowerManager.WakeLock?) { runCatching { if (w?.isHeld == true) w.release() } }
}
