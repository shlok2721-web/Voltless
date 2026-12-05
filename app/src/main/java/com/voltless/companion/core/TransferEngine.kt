package com.voltless.companion.core

import android.util.Log
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.OpenableColumns
import com.voltless.companion.bluetooth.BtManager
import com.voltless.companion.bluetooth.ControlChannel
import com.voltless.companion.wifi.WifiControlManager
import com.voltless.companion.hotspot.HotspotManager
import com.voltless.companion.protocol.ControlMsg
import com.voltless.companion.protocol.Endpoint
import com.voltless.companion.protocol.Wire
import com.voltless.companion.transfer.SecureConn
import com.voltless.companion.transfer.Streaming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /** Set when the laptop reports a failure (`Done(ok=false)`) for this session. */
    @Volatile var remoteFailure: String? = null
    fun <T : Closeable> track(c: T): T { closeables += c; return c }
    fun abortIo() = closeables.forEach { runCatching { it.close() } }

    /** Throws if the session was cancelled locally or failed on the laptop's side. */
    fun check() {
        if (cancelled) throw CancellationException("cancelled")
        remoteFailure?.let { throw UserError("The laptop reported: $it") }
    }
}

private const val ACCEPT_TIMEOUT_MS = 120_000L
/**
 * How long we wait for the laptop to reach us over a shared network before falling back to the hotspot. Must exceed
 * the laptop's shared-network retry window (7 s in controller.rs), so a slow first packet (Wi-Fi power save, ARP) is
 * given time instead of immediately triggering a hotspot that may knock this phone off the very Wi-Fi it is on.
 */
private const val DIRECT_WAIT_MS = 12_000L
private const val JOIN_WAIT_MS = 75_000L
/** The laptop may need to join our hotspot before it can answer with `ReceiveReady`. */
private const val READY_TIMEOUT_MS = 100_000L
private const val CONNECT_RETRY_MS = 20_000L
private const val OFFER_DECISION_MS = 60_000L
/** After the final ack, how long we give the laptop's own `Done` to arrive (it can still report a late failure). */
private const val FINAL_DONE_MS = 2_000L

class TransferEngine(
    private val ctx: Context,
    private val prefs: Prefs,
    private val bt: BtManager,
    private val wifi: WifiControlManager,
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
    /** The one persistent control channel to the laptop (whichever side opened it). */
    @Volatile private var active: ControlChannel? = null
    /**
     * Single-flight guard for opening a control link. When a transfer and a second request (or the laptop dialling in)
     * overlap, the later one waits for the attempt already running and then reuses its channel, instead of starting a
     * competing Wi-Fi discovery / Bluetooth dial.
     */
    private val linkMutex = Mutex()
    @Volatile private var decision: CompletableDeferred<Boolean>? = null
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

    /**
     * Serves one control channel for as long as it lives: either the laptop connected to us (called by [BtManager]) or
     * we connected to it (see [obtainChannel]). While idle it handles offers from the laptop; an outgoing transfer
     * uses the same channel through its own session route.
     */
    suspend fun handleIncoming(chan: ControlChannel) {
        active = chan
        try {
            while (true) {
                when (val msg = chan.idle.recv()) {
                    is ControlMsg.SendOffer -> runReceive(chan, msg)
                    is ControlMsg.ReceiveRequest ->
                        chan.send(ControlMsg.Reject(msg.sessionId, "This phone does not accept pull requests; use Send on the phone instead."))
                    else -> {} // late Done/Cancel/etc. for sessions that are over
                }
            }
        } catch (_: IOException) {
        } finally {
            if (active === chan) active = null
            chan.close()
        }
    }

    /**
     * Reuses the live channel to the laptop, or opens one (and serves it, so the laptop can also send over it).
     * Priority 1 is Wi-Fi (last endpoint, then NSD discovery); Priority 2 is Bluetooth. Same order as the Linux
     * daemon's `ensure_link_any`. Every channel returned has already passed the Hello/HelloAck handshake.
     */
    private suspend fun obtainChannel(): ControlChannel {
        active?.let { if (!it.isClosed) return it }
        return linkMutex.withLock {
            // Someone else may have finished opening (or the laptop dialled in) while we waited for the lock.
            active?.let { if (!it.isClosed) return@withLock it }
            // The phone never switches Wi-Fi on: it is the hotspot side. Wi-Fi is only tried if a LAN is already there.
            val lan = Net.wifiClientAddress(ctx) != null || Net.hotspotAddress(ctx) != null
            val viaWifi = if (!lan) null else try {
                wifi.connect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("Voltless", "Wi-Fi control unavailable (${e.message}); falling back to Bluetooth")
                null
            }
            val ch = viaWifi ?: run {
                if (!bt.isEnabled) Radios.ensureBluetooth(ctx)
                bt.connectAny()
            }
            active = ch
            scope.launch { handleIncoming(ch) }
            ch
        }
    }

    // ------------------------------------------------------------------ Android -> Linux

    private suspend fun runSend(uri: Uri) {
        val s = Session(UUID.randomUUID().toString())
        session = s
        var meta = Meta(uri.lastPathSegment ?: "file", -1)
        var chan: ControlChannel? = null
        var inbox: ControlChannel.Inbox? = null
        var lease: HotspotManager.Lease? = null
        var hashJob: kotlinx.coroutines.Deferred<Pair<String, Long>>? = null
        var hotspotJob: kotlinx.coroutines.Deferred<HotspotManager.Lease>? = null
        var pfd: ParcelFileDescriptor? = null
        val wake = acquireWake()
        val speed = Speed()
        try {
            set(Phase.PREPARING, true, meta.name, 0, "Reading file…")
            meta = readMeta(uri)
            val file: ParcelFileDescriptor = withContext(Dispatchers.IO) { ctx.contentResolver.openFileDescriptor(uri, "r") } ?: throw UserError("Cannot open the selected file.")
            pfd = file
            val check = { s.check() }
            val key = ByteArray(32).also { rng.nextBytes(it) }

            // Everything slow starts at once instead of one after the other: the checksum, the (cheap) Bluetooth/Wi-Fi
            // control link, and - whenever the laptop can only be reached through our hotspot - the hotspot itself.
            // A phone that is not on Wi-Fi can only ever use its hotspot, so that one starts before anything else.
            val startMeta = meta
            hashJob = scope.async(Dispatchers.IO) {
                Streaming.hashStream(openStream(file, uri, s), check) { b ->
                    progress(b, startMeta.size, speed, ui.value.detail.ifEmpty { "Preparing…" }, ui.value.phase.takeIf { ui.value.active } ?: Phase.PREPARING)
                }
            }
            val running = Net.hotspotAddress(ctx)?.hostAddress
            val wifiIp = if (prefs.reuseWifi.value) Net.wifiClientAddress(ctx)?.hostAddress else null
            fun startHotspot() { if (hotspotJob == null) hotspotJob = scope.async { hotspot.ensureActive() } }
            if (running != null || wifiIp == null) startHotspot()

            set(Phase.CONNECTING_BT, true, meta.name, meta.size, "Connecting to ${prefs.deviceName.value ?: "laptop"}…")
            var ctl = obtainChannel()
            chan = ctl
            var inb = ctl.session(s.id)
            inbox = inb
            s.check()

            // A control link that came over Bluetooth only means the Wi-Fi control link could not be opened (mDNS can
            // be slow or blocked); it does NOT prove the laptop is off our Wi-Fi network. Starting the hotspot here
            // would often knock the phone off the very Wi-Fi both devices share, so only start it eagerly when we have
            // no shared network to offer. Otherwise the request carries our Wi-Fi address as a hint: the laptop accepts
            // it directly if it is on that subnet, or answers `hotspot-required` and the fallback below starts the
            // hotspot, one round trip later.
            if (ctl.remote.transport == "bluetooth" && wifiIp == null) startHotspot()
            if (hotspotJob != null) {
                set(Phase.STARTING_HOTSPOT, true, meta.name, meta.size, "Starting hotspot…")
                runCatching { ctl.send(ControlMsg.HotspotStarting(s.id)) } // laptop starts scanning right now
            }

            val (sha, realSize) = hashJob!!.await()
            meta = meta.copy(size = realSize)
            val m = meta

            var access: HotspotManager.Access? = null
            var hint: String? = running ?: wifiIp
            hotspotJob?.let { job ->
                try {
                    val l = job.await(); lease = l; access = l.access; hint = l.access.ip
                } catch (e: UserError) {
                    // A hotspot that was already running may just not expose its credentials: rely on the laptop being on it.
                    if (running == null) throw e
                }
            }
            s.check()

            var req = receiveRequest(s.id, m, sha, key, lease?.startedByUs == true, access, hint)
            try {
                ctl.send(req)
            } catch (_: IOException) {
                // The cached channel was stale: open a fresh one and retry once.
                inb.close(); ctl.close()
                ctl = obtainChannel()
                chan = ctl
                inb = ctl.session(s.id)
                inbox = inb
                ctl.send(req)
            }

            set(Phase.WAITING_ACCEPT, true, m.name, m.size, "Waiting for the laptop to accept…")
            var reply = awaitReply(inb, ACCEPT_TIMEOUT_MS)
            if (reply is ControlMsg.Reject && reply.reason == Wire.REJECT_HOTSPOT_REQUIRED && access == null) {
                // The laptop isn't on our shared network: start (or reuse) the hotspot and resend with credentials.
                set(Phase.STARTING_HOTSPOT, true, m.name, m.size, "Starting hotspot…")
                runCatching { ctl.send(ControlMsg.HotspotStarting(s.id)) }
                val l = hotspot.ensureActive()
                lease = l; access = l.access; hint = l.access.ip
                s.check()
                req = receiveRequest(s.id, m, sha, key, l.startedByUs, access, hint)
                ctl.send(req)
                reply = awaitReply(inb, ACCEPT_TIMEOUT_MS)
            }
            when (val r = reply) {
                is ControlMsg.Accept -> {}
                is ControlMsg.Reject -> throw UserError("The laptop declined: ${r.reason}")
                else -> throw UserError("The laptop cancelled the transfer.")
            }

            // awaitReady itself watches for Reject/Cancel/failed Done while we wait for the laptop.
            set(Phase.WAITING_LINUX, true, m.name, m.size, "Waiting for the laptop to get ready…")
            val ready = awaitReady(inb, s)

            // From here a Cancel or failure reported by the laptop aborts our connect and I/O.
            val laptopDone = CompletableDeferred<ControlMsg.Done>()
            val watcher = scope.launch { watchControl(inb, s, laptopDone) }
            try {
                set(Phase.WAITING_LINUX, true, m.name, m.size, "Connecting to the laptop…")
                val conn = connectWithRetry(ready.endpoint.ip, ready.endpoint.port, key, s, CONNECT_RETRY_MS)
                    ?: throw UserError("Could not connect to the laptop at ${ready.endpoint.ip}:${ready.endpoint.port}.")
                val tcp = s.track(conn)

                set(Phase.TRANSFERRING, true, m.name, m.size, "Sending…")
                withContext(Dispatchers.IO) {
                    Streaming.upload(tcp, openStream(file, uri, s), check) { b -> progress(b, m.size, speed, "Sending…", Phase.TRANSFERRING) }
                }
                // The ack already proves the laptop hashed what we sent; its own Done can still report a late failure.
                val fd = withTimeoutOrNull(FINAL_DONE_MS) { laptopDone.await() }
                if (fd != null && !fd.ok) throw UserError("The laptop reported: ${fd.message}")
            } finally { watcher.cancel() }

            runCatching { ctl.send(ControlMsg.Done(s.id, true, "ok")) }
            finish(true, true, m, "Sent to ${prefs.deviceName.value ?: "laptop"}", null)
        } catch (e: Throwable) {
            handleFailure(e, s, chan, true, meta)
        } finally {
            withContext(NonCancellable) {
                s.abortIo()
                hashJob?.cancel()
                // A hotspot still being started when we bail out must finish before we can switch it off again.
                if (lease == null) hotspotJob?.let { j -> runCatching { lease = j.await() } }
                runCatching { pfd?.close() }
                inbox?.close()
                hotspot.release(lease)
                release(wake)
            }
            endSession(s)
        }
    }

    private fun receiveRequest(
        sid: String, m: Meta, sha: String, key: ByteArray, startedHotspot: Boolean,
        access: HotspotManager.Access?, hintIp: String?,
    ) = ControlMsg.ReceiveRequest(
        sid, m.name, m.size, sha, key, startedHotspot,
        access?.ssid, access?.password, hintIp?.let { Endpoint(it, Wire.TRANSFER_PORT) },
    )

    // ------------------------------------------------------------------ Linux -> Android

    private suspend fun runReceive(chan: ControlChannel, offer: ControlMsg.SendOffer) {
        if (!busyFlag.compareAndSet(false, true)) {
            chan.send(ControlMsg.Reject(offer.sessionId, "Phone is busy with another transfer"))
            return
        }
        busy.value = true
        val s = Session(offer.sessionId)
        session = s
        job = null // cancel() works cooperatively here, so the channel's serve loop keeps running
        val inbox = chan.session(offer.sessionId)
        val from = chan.remote.name
        var meta = Meta(offer.filename, offer.size)
        var lease: HotspotManager.Lease? = null
        var target: IncomingFile? = null
        var preHotspot: kotlinx.coroutines.Deferred<HotspotManager.Lease>? = null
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

            val hs0 = Net.hotspotAddress(ctx)?.hostAddress
            val mine0 = offer.endpoint?.ip?.let { Net.localAddressOnSubnetOf(it) }
            val sharedOk = mine0 != null && (mine0 == hs0 || prefs.reuseWifi.value)
            // Auto-accepting with no shared network: the hotspot is the only way, so start it while we reply.
            if (prefs.autoAccept.value && !sharedOk) preHotspot = scope.async { hotspot.ensureActive() }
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
            if (preHotspot != null) runCatching { chan.send(ControlMsg.HotspotStarting(offer.sessionId)) }

            val key = offer.key
            // We are always the TCP server in this direction: the laptop dials us, on the shared network or our hotspot.
            val srv = s.track(ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(Wire.TRANSFER_PORT), 4) })
            val watcher = scope.launch { watchControl(inbox, s, null) }
            try {
                var conn: SecureConn? = null

                // Shared network? Only if the laptop's hint lies on a subnet we are attached to (and, for plain Wi-Fi, the user allows it).
                val hs = Net.hotspotAddress(ctx)?.hostAddress
                val mine = offer.endpoint?.ip?.let { Net.localAddressOnSubnetOf(it) }
                if (mine != null && (mine == hs || prefs.reuseWifi.value)) {
                    set(Phase.WAITING_LINUX, false, safe, offer.size, "Waiting for the laptop on the shared network…")
                    chan.send(ControlMsg.HotspotInfo(offer.sessionId, false, null, null, Endpoint(mine, Wire.TRANSFER_PORT)))
                    conn = acceptConnection(srv, DIRECT_WAIT_MS, key, s)
                }
                if (conn == null) {
                    set(Phase.STARTING_HOTSPOT, false, safe, offer.size, "Starting hotspot…")
                    if (preHotspot == null) runCatching { chan.send(ControlMsg.HotspotStarting(offer.sessionId)) } // laptop starts scanning now
                    val l = preHotspot?.await() ?: hotspot.ensureActive()
                    lease = l
                    s.check()
                    chan.send(ControlMsg.HotspotInfo(offer.sessionId, l.startedByUs, l.access.ssid, l.access.password, Endpoint(l.access.ip, Wire.TRANSFER_PORT)))
                    set(Phase.WAITING_LINUX, false, safe, offer.size, "Waiting for the laptop to join the hotspot…")
                    conn = acceptConnection(srv, JOIN_WAIT_MS, key, s) ?: throw UserError("The laptop did not join the hotspot in time.")
                }
                runCatching { srv.close() }
                val tcp = s.track(checkNotNull(conn))

                target = withContext(Dispatchers.IO) { Storage.create(ctx, prefs.saveTree.value, safe) }
                set(Phase.TRANSFERRING, false, safe, offer.size, "Receiving…")
                val t = checkNotNull(target)
                val check = { s.check() }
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
                if (lease == null) preHotspot?.let { j -> runCatching { lease = j.await() } }
                inbox.close()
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

    /** Waits for Accept / Reject / Cancel on this session's inbox. */
    private suspend fun awaitReply(inbox: ControlChannel.Inbox, timeoutMs: Long): ControlMsg {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) throw UserError("The laptop did not answer in time.")
            val m = inbox.recv(left)
            if (m is ControlMsg.Accept || m is ControlMsg.Reject || m is ControlMsg.Cancel) return m
        }
    }

    /** Waits for the laptop's `ReceiveReady` (it may first have to join our hotspot). */
    private suspend fun awaitReady(inbox: ControlChannel.Inbox, s: Session): ControlMsg.ReceiveReady {
        val end = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (true) {
            s.check()
            val left = end - System.currentTimeMillis()
            if (left <= 0) throw UserError("The laptop did not get ready in time.")
            when (val m = inbox.recv(left)) {
                is ControlMsg.ReceiveReady -> return m
                is ControlMsg.Reject -> throw UserError("The laptop declined: ${m.reason}")
                is ControlMsg.Cancel -> throw UserError("The laptop cancelled the transfer.")
                is ControlMsg.Done -> if (!m.ok) throw UserError("The laptop reported: ${m.message}")
                else -> {}
            }
        }
    }

    /**
     * Watches this session's control messages during the wait/transfer: a `Cancel` from the laptop cancels, a failed
     * `Done` records the laptop's reason and aborts our I/O, a good `Done` is handed to [done] if someone awaits it.
     */
    private suspend fun watchControl(inbox: ControlChannel.Inbox, s: Session, done: CompletableDeferred<ControlMsg.Done>?) {
        try {
            while (true) {
                when (val m = inbox.recv()) {
                    is ControlMsg.Cancel -> { s.cancelled = true; s.abortIo() }
                    is ControlMsg.Done -> {
                        done?.complete(m)
                        if (!m.ok) { s.remoteFailure = m.message; s.abortIo() }
                    }
                    else -> {}
                }
            }
        } catch (_: IOException) {
            // Bluetooth dropped: the Wi-Fi transfer may still complete.
        }
    }

    /**
     * Waits for the laptop to connect (we are the receiver). The first frame must authenticate with the session key, so
     * stray connections and port probes are dropped and the accept loop continues.
     */
    private suspend fun acceptConnection(server: ServerSocket, timeoutMs: Long, key: ByteArray, s: Session): SecureConn? {
        val end = System.currentTimeMillis() + timeoutMs
        return ioCancellable(onCancel = { server.close() }) {
            var result: SecureConn? = null
            while (result == null) {
                s.check()
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                server.soTimeout = minOf(left, 1000L).toInt()
                val sock = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                sock.tcpNoDelay = true
                sock.soTimeout = 10_000 // a real peer sends its first frame immediately
                val c = SecureConn(sock, key)
                try {
                    c.first = c.uploaderReader.read()
                    sock.soTimeout = 30_000
                    result = c
                } catch (_: IOException) { c.close() }
            }
            result
        }
    }

    /** One bounded connection attempt to the laptop (we are the TCP client when we upload). */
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

    /** Retries [connectTo] for up to [totalMs]: right after the laptop joins our network its address can lag a moment. */
    private suspend fun connectWithRetry(ip: String, port: Int, key: ByteArray, s: Session, totalMs: Long): SecureConn? {
        val end = System.currentTimeMillis() + totalMs
        while (true) {
            s.check()
            connectTo(ip, port, key, s)?.let { return it }
            if (System.currentTimeMillis() >= end) return null
            delay(500)
        }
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
        val remote = s.remoteFailure
        val userCancelled = s.cancelled || (e is CancellationException && remote == null)
        if (userCancelled) {
            withContext(NonCancellable) { runCatching { chan?.send(ControlMsg.Cancel(s.id)) } }
            ui.value = TransferUi(Phase.CANCELLED, sending, meta.name, meta.size, 0, 0, "Cancelled")
            prefs.addHistory(HistoryItem(System.currentTimeMillis(), sending, meta.name, meta.size, false, "Cancelled"))
            return
        }
        val msg = when {
            remote != null -> "The laptop reported: $remote"
            e is UserError -> e.message ?: "Failed"
            else -> e.message ?: e.javaClass.simpleName
        }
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
