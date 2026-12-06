package com.voltless.companion.clipboard

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.voltless.companion.bluetooth.BtManager
import com.voltless.companion.core.HistoryItem
import com.voltless.companion.core.Prefs
import com.voltless.companion.core.UserError
import com.voltless.companion.core.ioCancellable
import com.voltless.companion.hotspot.ShizukuBridge
import com.voltless.companion.hotspot.ShizukuStatus
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class ClipStatus(val text: String, val error: Boolean)

/**
 * Clipboard sync over its own Bluetooth RFCOMM service (see [ClipWire.SERVICE_UUID]); never Wi-Fi or the hotspot, and
 * independent of the file-transfer control channel. Mirrors `src/clipboard.rs` on the laptop.
 *
 *  - We both LISTEN (the laptop connects to us) and DIAL (we connect to it, on demand). Several links may briefly
 *    coexist if both sides dial at once; every link is read, sends go out on the newest.
 *  - Only the registered laptop is served: the device must be bonded and either its Bluetooth address or its
 *    persistent device ID (from the `ClipHello`) must match the registered one.
 *  - A clip is announced with `ClipMeta`, streamed as base64 `ClipChunk`s and confirmed with `ClipAck`.
 */
@SuppressLint("MissingPermission")
class ClipManager(
    private val ctx: Context,
    private val prefs: Prefs,
    private val bt: BtManager,
    private val scope: CoroutineScope,
) {
    private val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private val uuid: UUID = UUID.fromString(ClipWire.SERVICE_UUID)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Last outcome, for the Home card. Empty text means "show the default hint". */
    val status = MutableStateFlow(ClipStatus("", false))
    /** Name of the laptop while a clipboard link is up. */
    val linkedTo = MutableStateFlow<String?>(null)

    private val links = CopyOnWriteArrayList<Link>()
    private val sendLock = Mutex()
    private var serverJob: Job? = null
    @Volatile private var server: BluetoothServerSocket? = null
    private var watcherJob: Job? = null
    @Volatile private var lastPrivTimestamp = 0L
    /** When the privileged reader last returned real clipboard data (it may be "ready" yet unable to read). */
    @Volatile private var privReadOkAt = 0L

    @Volatile private var backoffUntil = 0L
    /** Set by Core: true while a file transfer owns the radios. Clipboard dials wait for it instead of competing. */
    @Volatile var transferBusy: () -> Boolean = { false }
    /** The newest clip that has not been handed to a live link yet. Only the newest matters, so one slot is enough. */
    @Volatile private var pendingOut: OutItem? = null
    private val retryScheduled = AtomicBoolean(false)
    /** Consecutive failed dials; drives the growing back-off and the give-up point. */
    @Volatile private var failures = 0
    /** Hash of the clip most recently sent or applied; stops echo loops. */
    @Volatile private var lastHash: String? = null
    @Volatile private var lastTimestamp = 0L
    @Volatile private var ignoreUntil = 0L
    @Volatile private var lastRetrySha: String? = null
    /** True while Voltless has window focus; then MainActivity's own listener handles copies and we stay out of the way. */
    @Volatile var appFocused = false
    private var changeListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private val launchReader = Runnable { launchFocusedReader() }

    private class OutItem(val payload: ClipPayload, val toast: Boolean)

    private inner class Link(val socket: BluetoothSocket, val device: BluetoothDevice) {
        val out = Channel<OutItem>(Channel.UNLIMITED)
        val ready = CompletableDeferred<Unit>()
        @Volatile var authorized = false
        @Volatile var closed = false
        @Volatile var unsent: OutItem? = null
        @Volatile var name: String = runCatching { device.name }.getOrNull() ?: "laptop"

        fun close() {
            closed = true
            runCatching { socket.close() }
            out.close()
        }
    }

    private class Incoming(
        val id: String, val kind: ClipKind, val mime: String, val size: Int,
        val sha256: String, val chunks: Int, val auto: Boolean,
    ) {
        val buf = ByteArrayOutputStream(size)
        var nextSeq = 0
    }

    // ------------------------------------------------------------------ listening

    fun startListening() {
        startBackgroundWatch()
        if (serverJob?.isActive == true) return
        val ad = adapter ?: return
        serverJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                if (!bt.hasPermission()) { delay(3000); continue }
                if (!bt.enabled.value) bt.enabled.first { it }
                val ss = try {
                    ad.listenUsingRfcommWithServiceRecord("Voltless Clipboard", uuid)
                } catch (e: IOException) {
                    try { ad.listenUsingInsecureRfcommWithServiceRecord("Voltless Clipboard", uuid) }
                    catch (e2: IOException) { Log.w(TAG, "clipboard listen failed: ${e2.message}"); delay(2000); continue }
                }
                server = ss
                try {
                    while (isActive) {
                        val sock = ss.accept()
                        val dev = sock.remoteDevice
                        if (dev.bondState != BluetoothDevice.BOND_BONDED) {
                            Log.w(TAG, "rejected clipboard RFCOMM from an unpaired device")
                            runCatching { sock.close() }
                            continue
                        }
                        val link = Link(sock, dev)
                        scope.launch { runLink(link) }
                    }
                } catch (_: IOException) {
                } finally {
                    runCatching { ss.close() }
                    server = null
                }
                if (isActive) delay(1500)
            }
        }
    }

    fun stopListening() {
        serverJob?.cancel(); serverJob = null
        runCatching { server?.close() }
        links.forEach { it.close() }
        stopBackgroundWatch()
    }

    // ------------------------------------------------------------------ background watch (privileged)

    /**
     * Polls this phone's own privileged server (see `getClipboardText` in IPrivService) for clipboard
     * changes so a copy made while Voltless is in the background is sent right away, instead of only
     * when the app regains focus or the notification button is tapped. Needs "Setup privilege" to have
     * been completed with root (plain shell/wireless-adb still can't read a clipboard that isn't
     * focus-gated in its favour, so `getClipboardText` keeps returning "FAILED: ..." and this just
     * keeps polling quietly; the existing onAppFocused() path still covers that case). Safe to call
     * repeatedly; a no-op once already running.
     */
    fun startBackgroundWatch() {
        registerChangeListener()
        if (watcherJob?.isActive == true) return
        watcherJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                val polling = prefs.clipSync.value && prefs.hasPeer() && ShizukuBridge.status.value == ShizukuStatus.READY
                if (polling) pollPrivilegedClipboard()
                delay(if (polling) PRIV_POLL_MS else PRIV_IDLE_POLL_MS)
            }
        }
    }

    fun stopBackgroundWatch() {
        watcherJob?.cancel(); watcherJob = null
        unregisterChangeListener()
    }

    // ------------------------------------------------------------------ background trigger (no privileged access)

    /**
     * Android still tells a background app THAT the clipboard changed (only reading it is blocked). So when it does,
     * briefly start the invisible [ClipboardSendActivity]: as the focused app it may read the clipboard, hands the
     * text to [onAppFocused] and closes. Starting an activity from the background is allowed because the app holds
     * "Display over other apps". This is how KDE Connect and Join sync in the background without root or Shizuku.
     */
    private fun registerChangeListener() {
        mainHandler.post {
            if (changeListener != null) return@post
            val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return@post
            val l = ClipboardManager.OnPrimaryClipChangedListener { onClipChangedInBackground() }
            changeListener = l
            cm.addPrimaryClipChangedListener(l)
        }
    }

    private fun unregisterChangeListener() {
        mainHandler.post {
            changeListener?.let { ctx.getSystemService(ClipboardManager::class.java)?.removePrimaryClipChangedListener(it) }
            changeListener = null
            mainHandler.removeCallbacks(launchReader)
        }
    }

    private fun onClipChangedInBackground() {
        Log.d(TAG, "clipboard changed (appFocused=$appFocused)")
        if (appFocused) return
        if (!prefs.clipSync.value || !prefs.hasPeer()) { Log.d(TAG, "ignored: sync off or no peer"); return }
        // Skip only if the privileged poller is genuinely reading clips; "ready" alone does not mean it can.
        if (System.currentTimeMillis() - privReadOkAt < 10_000) { Log.d(TAG, "ignored: privileged reader works"); return }
        if (System.currentTimeMillis() < ignoreUntil) { Log.d(TAG, "ignored: our own write"); return }
        val ts = ClipboardAccess.clipTimestamp(ctx)
        if (ts != 0L && ts == lastTimestamp) { Log.d(TAG, "ignored: already handled"); return }
        // Copying often fires several callbacks in a row: act once, shortly after the last.
        mainHandler.removeCallbacks(launchReader)
        mainHandler.postDelayed(launchReader, READER_DELAY_MS)
    }

    private fun launchFocusedReader() {
        if (appFocused) return
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isInteractive) return // screen off: nothing was copied by the user just now
        if (!Settings.canDrawOverlays(ctx)) {
            Log.w(TAG, "cannot start the reader: 'Display over other apps' is not allowed")
            setStatus("Allow “Display over other apps” for Voltless so copies in other apps sync in the background.", true)
            return
        }
        Log.d(TAG, "starting the clipboard reader")
        try {
            ctx.startActivity(
                Intent(ctx, ClipboardSendActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(ClipboardSendActivity.EXTRA_AUTO, true),
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not start the clipboard reader: ${e.message}")
        }
    }

    private suspend fun pollPrivilegedClipboard() {
        if (System.currentTimeMillis() < ignoreUntil) return // ours, just applied; don't bounce it right back
        val raw = ShizukuBridge.call(ctx) { it.getClipboardText() }
        if (raw.isEmpty() || raw.startsWith("FAILED")) return
        val obj = try { JSONObject(raw) } catch (_: Exception) { return }
        privReadOkAt = System.currentTimeMillis()
        val timestamp = obj.optLong("timestamp", 0L)
        if (timestamp != 0L && timestamp == lastPrivTimestamp) return
        lastPrivTimestamp = timestamp
        val text = obj.optString("text", "")
        if (text.isEmpty()) return
        val payload = try { ClipPayload.text(text, auto = true) } catch (_: IllegalArgumentException) { return }
        if (payload.sha256 == lastHash) return
        send(payload, manual = false, toast = false)
    }

    // ------------------------------------------------------------------ sending

    fun sendText(text: String, auto: Boolean = false, toast: Boolean = false) {
        val payload = try {
            ClipPayload.text(text, auto)
        } catch (e: IllegalArgumentException) {
            report("Not synced: ${e.message}", true, toast)
            return
        }
        send(payload, manual = !auto, toast = toast)
    }

    /** Reads the clipboard (the caller must be the focused app) and sends it. For the button / notification action. */
    fun sendCurrentClipboard(from: Context, toast: Boolean) {
        if (!prefs.hasPeer() && bt.bondedDevices().isEmpty()) {
            report("Choose your laptop in Settings first.", true, toast)
            return
        }
        when (val r = ClipboardAccess.read(from, auto = false)) {
            is ClipboardAccess.ReadResult.Ok -> send(r.payload, manual = true, toast = toast)
            ClipboardAccess.ReadResult.Empty -> report("The clipboard is empty.", true, toast)
            ClipboardAccess.ReadResult.Denied ->
                report("Android did not allow reading the clipboard. Open Voltless and try again.", true, toast)
            is ClipboardAccess.ReadResult.Error -> report(r.message, true, toast)
            ClipboardAccess.ReadResult.Skip -> {}
        }
    }

    /**
     * Called while Voltless is in the foreground (window focus gained, or the clipboard changed while open): if
     * auto-sync is on and the clipboard holds something new, send it. Reading is only possible while focused.
     */
    fun onAppFocused(from: Context): Boolean {
        if (!prefs.clipSync.value || !prefs.hasPeer()) return true
        val ts = ClipboardAccess.clipTimestamp(from)
        if (ts != 0L && ts == lastTimestamp) return true
        if (System.currentTimeMillis() < ignoreUntil) { lastTimestamp = ts; return true }
        when (val r = ClipboardAccess.read(from, auto = true)) {
            is ClipboardAccess.ReadResult.Ok -> {
                lastTimestamp = ts
                Log.d(TAG, "read ${r.payload.describe()} from the clipboard")
                if (r.payload.sha256 != lastHash) send(r.payload, manual = false, toast = false)
            }
            is ClipboardAccess.ReadResult.Error -> { lastTimestamp = ts; setStatus(r.message, true) }
            // Not focused yet: do not remember this clip as handled, the caller tries again in a moment.
            ClipboardAccess.ReadResult.Denied -> { Log.d(TAG, "clipboard read denied (no focus yet)"); return false }
            else -> lastTimestamp = ts
        }
        return true
    }

    private fun send(payload: ClipPayload, manual: Boolean, toast: Boolean) {
        lastHash = payload.sha256
        setStatus("Sending ${payload.describe()}…", false)
        scope.launch(Dispatchers.IO) { dispatch(payload, manual, toast) }
    }

    /**
     * Queues [payload] as the newest clip and tries to deliver it. A clip is never dropped just because the laptop was
     * unreachable for a moment: it stays queued and is retried with a growing pause (see [scheduleRetry]), or is sent
     * the instant a link comes up from either side.
     */
    private suspend fun dispatch(payload: ClipPayload, manual: Boolean, toast: Boolean) {
        pendingOut = OutItem(payload, toast)
        if (manual) failures = 0
        flushPending(manual)
    }

    /** Hands the pending clip to a live link, dialling one (never more than one dial at a time) if there is none. */
    private suspend fun flushPending(manual: Boolean): Unit = sendLock.withLock {
        val queued = pendingOut ?: return@withLock
        var link = liveLink()
        if (link == null) {
            // A file transfer is using the radios (Bluetooth control link, Wi-Fi/hotspot): wait for it rather than
            // adding a competing Bluetooth dial. The clip stays queued.
            if (transferBusy()) { scheduleRetry(TRANSFER_WAIT_MS); return@withLock }
            // Automatic syncs stay quiet for a while after the laptop proved unreachable; a manual one always tries.
            if (!manual && System.currentTimeMillis() < backoffUntil) { scheduleRetry(0); return@withLock }
            link = try {
                dial()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                backoffUntil = System.currentTimeMillis() + backoffFor(failures)
                if (failures >= MAX_FAILURES) {
                    pendingOut = null
                    failures = 0
                    report(e.message ?: "Could not reach the laptop over Bluetooth.", true, queued.toast)
                } else {
                    setStatus("Laptop not reachable yet, will retry…", true)
                    scheduleRetry(0)
                }
                return@withLock
            }
        }
        failures = 0
        backoffUntil = 0L
        // A newer clip may have replaced the one we started with while we were dialling: send the newest.
        val toSend = pendingOut ?: return@withLock
        pendingOut = null
        link.out.trySend(toSend)
        Unit
    }

    private fun backoffFor(n: Int): Long = minOf(60_000L, 6_000L shl (n - 1).coerceIn(0, 4))

    /** One retry timer at most; it fires after [minDelayMs] and never earlier than the current back-off allows. */
    private fun scheduleRetry(minDelayMs: Long) {
        if (pendingOut == null) return
        if (!retryScheduled.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            delay(maxOf(minDelayMs, backoffUntil - System.currentTimeMillis(), 1_000L))
            retryScheduled.set(false)
            flushPending(manual = false)
        }
    }

    private fun liveLink(): Link? = links.lastOrNull { it.authorized && !it.closed }

    /**
     * Opens a fresh RFCOMM link to the registered laptop (only when none is registered: each plausible paired one) and
     * waits for its Hello. The connect itself runs under [BtManager.exclusiveDial], so it never overlaps the file
     * transfer's own Bluetooth dial; waiting for the Hello happens outside that lock.
     */
    private suspend fun dial(): Link {
        if (!bt.hasPermission()) throw UserError("Bluetooth permission is required to sync the clipboard.")
        if (!bt.isEnabled) throw UserError("Bluetooth is turned off.")
        val registered = bt.registeredDevice()
        val candidates = if (registered != null && registered.bondState == BluetoothDevice.BOND_BONDED) {
            listOf(registered) // a known laptop is the only one worth calling
        } else buildList {
            registered?.let { add(it) }
            bt.bondedDevices().forEach { d -> if (none { it.address == d.address }) add(d) }
        }
        if (candidates.isEmpty()) throw UserError("No paired laptop found. Pair this phone with the laptop first.")

        var last: String? = null
        for (device in candidates) {
            for (attempt in 0..1) {
                var link: Link? = null
                try {
                    val opened = bt.exclusiveDial { openSocket(device, attempt) }
                    link = opened
                    withTimeoutOrNull(HELLO_TIMEOUT_MS) { opened.ready.await() }
                        ?: throw IOException("the laptop did not answer the clipboard handshake")
                    return opened
                } catch (e: CancellationException) {
                    link?.close()
                    throw e
                } catch (e: Exception) {
                    last = e.message
                    link?.close()
                    if (attempt == 0) delay(1_200)
                }
            }
        }
        throw UserError(
            "Clipboard: could not reach ${candidates.first().name ?: "the laptop"} over Bluetooth " +
                "(${last ?: "no response"}). Make sure Voltless is running on the laptop.",
        )
    }

    /** Connects one RFCOMM socket to the laptop's clipboard service and starts reading it. */
    private suspend fun openSocket(device: BluetoothDevice, attempt: Int): Link {
        runCatching { adapter?.cancelDiscovery() }
        val sock = if (attempt == 1) device.createInsecureRfcommSocketToServiceRecord(uuid)
                   else device.createRfcommSocketToServiceRecord(uuid)
        try {
            ioCancellable(onCancel = { sock.close() }) { sock.connect() }
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
        val link = Link(sock, device)
        scope.launch { runLink(link) }
        return link
    }

    // ------------------------------------------------------------------ one link

    private suspend fun runLink(link: Link) {
        links.add(link)
        try {
            coroutineScope {
                val output = link.socket.outputStream
                val writeLock = Any()
                val write: (ClipMsg) -> Unit = { msg ->
                    val bytes = (msg.toLine() + "\n").toByteArray(Charsets.UTF_8)
                    synchronized(writeLock) { output.write(bytes); output.flush() }
                }
                val acks = Channel<ClipMsg.Ack>(Channel.UNLIMITED)

                try {
                    withContext(Dispatchers.IO) {
                        write(ClipMsg.Hello(prefs.deviceId, Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android", ClipWire.VERSION))
                    }
                } catch (e: IOException) {
                    link.close()
                    return@coroutineScope
                }

                val watchdog = launch { delay(10_000); if (!link.authorized) link.close() }
                val writer = launch(Dispatchers.IO) {
                    try {
                        writerLoop(link, write, acks)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "clipboard writer stopped: ${e.message}")
                        setStatus("Clipboard link closed: ${e.message}", true)
                        link.close()
                    }
                }
                try {
                    readLoop(link, link.socket.inputStream, write, acks)
                } finally {
                    watchdog.cancel()
                    link.close()
                    writer.cancel()
                }
            }
        } finally {
            links.remove(link)
            // Wakes a dial() still waiting for the handshake (no-op if it already completed).
            link.ready.completeExceptionally(IOException("clipboard link closed"))
            if (links.none { it.authorized && !it.closed }) linkedTo.value = null
            link.unsent?.let { item -> retryOnce(item) }
        }
    }

    /** A clip was written but the link died before it was confirmed: try once more over a fresh link. */
    private fun retryOnce(item: OutItem) {
        if (lastRetrySha == item.payload.sha256) {
            report("Clipboard could not be delivered to the laptop.", true, item.toast)
            return
        }
        lastRetrySha = item.payload.sha256
        scope.launch(Dispatchers.IO) { dispatch(item.payload, manual = true, toast = item.toast) }
    }

    private suspend fun writerLoop(link: Link, write: (ClipMsg) -> Unit, acks: Channel<ClipMsg.Ack>) {
        link.ready.await() // nothing is sent until the laptop has proven to be the registered one
        for (first in link.out) {
            // Only the newest clip matters; skip any that queued up meanwhile.
            var item = first
            while (true) {
                val newer = link.out.tryReceive().getOrNull() ?: break
                item = newer
            }
            link.unsent = item

            val id = UUID.randomUUID().toString()
            writePayload(id, item.payload, write)

            val limitMs = 20_000L + item.payload.data.size / 30
            val ack = withTimeoutOrNull(limitMs) {
                var a = acks.receive()
                while (a.id != id) a = acks.receive()
                a
            } ?: throw IOException("no confirmation from the laptop")

            link.unsent = null
            if (ack.ok) {
                val text = if (ack.message.isEmpty()) "Sent ${item.payload.describe()} to ${link.name}" else "Laptop: ${ack.message}"
                report(text, false, item.toast)
            } else {
                report("The laptop did not accept the clipboard: ${ack.message}", true, item.toast)
            }
        }
    }

    private fun writePayload(id: String, p: ClipPayload, write: (ClipMsg) -> Unit) {
        val size = p.data.size
        val chunks = (size + ClipWire.CHUNK_BYTES - 1) / ClipWire.CHUNK_BYTES
        write(ClipMsg.Meta(id, p.kind.wire, p.mime, size.toLong(), p.sha256, chunks, p.auto))
        var seq = 0
        var off = 0
        while (off < size) {
            val len = minOf(ClipWire.CHUNK_BYTES, size - off)
            write(ClipMsg.Chunk(id, seq++, ClipMsg.encode(p.data, off, len)))
            off += len
        }
    }

    private suspend fun readLoop(
        link: Link, input: InputStream, write: (ClipMsg) -> Unit, acks: Channel<ClipMsg.Ack>,
    ) = withContext(Dispatchers.IO) {
        val line = ByteArrayOutputStream()
        val tmp = ByteArray(8192)
        var incoming: Incoming? = null
        var garbage = 0
        try {
            while (true) {
                val n = input.read(tmp)
                if (n < 0) break
                for (i in 0 until n) {
                    val b = tmp[i]
                    if (b != '\n'.code.toByte()) {
                        line.write(b.toInt())
                        if (line.size() > ClipWire.MAX_LINE) throw IOException("line too long")
                        continue
                    }
                    if (line.size() == 0) continue
                    val text = line.toString(Charsets.UTF_8.name())
                    line.reset()
                    val msg = try {
                        ClipMsg.parse(text).also { garbage = 0 }
                    } catch (e: ClipProtocolException) {
                        if (!text.trimStart().startsWith("{") && ++garbage >= 2) throw IOException("not a clipboard peer")
                        continue
                    }
                    incoming = handle(link, msg, incoming, write, acks)
                }
            }
        } catch (_: IOException) {
        }
    }

    private fun handle(
        link: Link, msg: ClipMsg, incoming: Incoming?, write: (ClipMsg) -> Unit, acks: Channel<ClipMsg.Ack>,
    ): Incoming? = when (msg) {
        is ClipMsg.Hello -> {
            if (!link.authorized) {
                val okAddr = prefs.deviceAddress.value?.equals(link.device.address, ignoreCase = true) == true
                val okId = prefs.peerId.value?.equals(msg.deviceId, ignoreCase = true) == true
                if (!okAddr && !okId) {
                    Log.w(TAG, "rejected clipboard link: ${link.device.address} / ${msg.deviceId} is not the registered laptop")
                    setStatus("Clipboard: ignored a connection from a laptop that is not the registered one.", true)
                    throw IOException("rejected a clipboard connection from an unregistered device")
                }
                if (msg.name.isNotBlank()) link.name = msg.name
                // Learn the persistent ID of a laptop we only knew by Bluetooth address, so later checks match either way.
                if (prefs.peerId.value == null) {
                    runCatching { UUID.fromString(msg.deviceId).toString() }.getOrNull()
                        ?.let { prefs.rememberPeer(it, link.name, null) }
                }
                link.authorized = true
                link.ready.complete(Unit)
                linkedTo.value = link.name
                // The laptop dialled us while a clip was waiting: send it now.
                if (pendingOut != null) scope.launch(Dispatchers.IO) { flushPending(manual = true) }
            }
            incoming
        }
        is ClipMsg.Meta -> if (link.authorized) startIncoming(msg, write) else incoming
        is ClipMsg.Chunk -> if (link.authorized) addChunk(link, incoming, msg, write) else incoming
        is ClipMsg.Ack -> { if (link.authorized) acks.trySend(msg); incoming }
    }

    private fun startIncoming(m: ClipMsg.Meta, write: (ClipMsg) -> Unit): Incoming? {
        fun nack(why: String): Incoming? { write(ClipMsg.Ack(m.id, false, why)); return null }
        val kind = ClipKind.of(m.kind) ?: return nack("unsupported clipboard type")
        val cap = if (kind == ClipKind.TEXT) ClipWire.MAX_TEXT_BYTES else ClipWire.MAX_IMAGE_BYTES
        if (m.size <= 0) return nack("empty clipboard")
        if (m.size > cap) {
            return nack(if (kind == ClipKind.TEXT) "text is larger than ${ClipWire.MAX_TEXT_BYTES / 1024} KB"
                        else "image is larger than ${ClipWire.MAX_IMAGE_BYTES / (1024 * 1024)} MB")
        }
        val mimeOk = if (kind == ClipKind.TEXT) m.mime == "text/plain" else m.mime == "image/png" || m.mime == "image/jpeg"
        if (!mimeOk) return nack("unsupported content type ${m.mime}")
        if (m.chunks <= 0 || m.chunks > ClipWire.MAX_CHUNKS || m.chunks.toLong() > m.size) return nack("invalid chunk count")
        if (m.sha256.length != 64 || !m.sha256.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return nack("invalid checksum")
        if (m.auto && !prefs.clipSync.value) {
            // Success with an explanation, so the laptop doesn't show an error for every copy. Its chunks are dropped.
            write(ClipMsg.Ack(m.id, true, "ignored, clipboard sync is off on the phone"))
            return null
        }
        return Incoming(m.id, kind, m.mime, m.size.toInt(), m.sha256.lowercase(), m.chunks, m.auto)
    }

    private fun addChunk(link: Link, inc: Incoming?, c: ClipMsg.Chunk, write: (ClipMsg) -> Unit): Incoming? {
        if (inc == null || inc.id != c.id) return inc
        val bytes = ClipMsg.decode(c.data)
        val why = when {
            bytes == null -> "corrupt chunk"
            c.seq != inc.nextSeq -> "chunk out of order"
            inc.buf.size() + bytes.size > inc.size -> "more data than announced"
            else -> null
        }
        if (bytes == null || why != null) {
            write(ClipMsg.Ack(inc.id, false, why ?: "corrupt chunk"))
            return null
        }
        inc.buf.write(bytes)
        inc.nextSeq++
        if (inc.nextSeq < inc.chunks) return inc
        finishIncoming(link, inc, write)
        return null
    }

    private fun finishIncoming(link: Link, inc: Incoming, write: (ClipMsg) -> Unit) {
        val data = inc.buf.toByteArray()
        fun fail(why: String) = write(ClipMsg.Ack(inc.id, false, why))
        if (data.size != inc.size) return fail("size mismatch")
        val payload = ClipPayload(inc.kind, inc.mime, data, inc.auto)
        if (payload.sha256 != inc.sha256) return fail("checksum mismatch")
        if (inc.kind == ClipKind.TEXT && !isUtf8(data)) return fail("text is not valid UTF-8")
        write(ClipMsg.Ack(inc.id, true, ""))
        val from = link.name
        scope.launch { onReceived(payload, from) }
    }

    private fun isUtf8(data: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(data))
        true
    } catch (_: CharacterCodingException) { false }

    // ------------------------------------------------------------------ receiving

    private suspend fun onReceived(p: ClipPayload, from: String) {
        try {
            withContext(Dispatchers.Main) {
                ClipboardAccess.apply(ctx, p)
                // Our own write must not bounce straight back to the laptop.
                lastHash = p.sha256
                ignoreUntil = System.currentTimeMillis() + 2_000
                lastTimestamp = ClipboardAccess.clipTimestamp(ctx)
            }
            prefs.addHistory(
                HistoryItem(
                    System.currentTimeMillis(), false,
                    if (p.kind == ClipKind.TEXT) "Clipboard text" else "Clipboard image",
                    p.data.size.toLong(), true, "From $from",
                ),
            )
            setStatus("Received ${p.describe()} from $from", false)
        } catch (e: Exception) {
            setStatus("Could not apply the received clipboard: ${e.message}", true)
        }
    }

    // ------------------------------------------------------------------ status

    private fun setStatus(text: String, error: Boolean) { status.value = ClipStatus(text, error) }

    private fun report(text: String, error: Boolean, toast: Boolean) {
        setStatus(text, error)
        if (toast) mainHandler.post { Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        const val TAG = "VoltlessClip"
        /** How long a freshly opened clipboard link may take to say Hello. */
        const val HELLO_TIMEOUT_MS = 10_000L
        /** Poll interval while a file transfer owns the radios and a clip is waiting. */
        const val TRANSFER_WAIT_MS = 3_000L
        /** Quiet time after the last clipboard-changed callback before the reader is started. */
        const val READER_DELAY_MS = 300L
        /** Failed dials in a row before a queued clip is given up on (back-off 6, 12, 24, 48 s in between). */
        const val MAX_FAILURES = 5
        /** How often to poll the privileged clipboard reader while sync is on and it's ready. Cheap: a single short
         * binder call returning at most a small JSON string, so sub-second polling is fine. */
        const val PRIV_POLL_MS = 700L
        /** Slower idle poll so re-checking "is privileged access ready yet" doesn't spin needlessly. */
        const val PRIV_IDLE_POLL_MS = 3_000L
    }
}
