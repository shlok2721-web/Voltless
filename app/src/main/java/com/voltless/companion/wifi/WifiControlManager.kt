package com.voltless.companion.wifi

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.voltless.companion.bluetooth.ControlChannel
import com.voltless.companion.bluetooth.WifiRemote
import com.voltless.companion.core.Handshake
import com.voltless.companion.core.Prefs
import com.voltless.companion.protocol.Wire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

/**
 * Wi-Fi control link (parallels BtManager). The same newline-delimited JSON a Bluetooth [ControlChannel] carries runs
 * over a plain TCP socket on [Wire.CONTROL_PORT]; identity is authenticated by the same Hello/HelloAck [Handshake].
 *
 *  - LISTEN: a TCP server socket plus an NSD advertisement (`_voltless-ctrl._tcp`, TXT: id, name, transports), so the
 *    laptop can find and dial us.
 *  - CONNECT: last-known endpoint first (fast path), then NSD discovery by device ID; with nothing registered,
 *    bootstrap by accepting exactly one discovered laptop. Mirrors the Linux daemon's `ensure_link_any` Priority 1.
 */
class WifiControlManager(private val ctx: Context, private val prefs: Prefs, private val scope: CoroutineScope) {
    private val nsd: NsdManager? = ctx.getSystemService(NsdManager::class.java)
    private val wifi: WifiManager? = ctx.applicationContext.getSystemService(WifiManager::class.java)

    val listening = MutableStateFlow(false)
    var onIncoming: (suspend (ControlChannel) -> Unit)? = null

    private var serverJob: Job? = null
    @Volatile private var server: ServerSocket? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val resolveMutex = Mutex()

    private class Peer(val name: String, val id: String?, val host: InetAddress, val port: Int)

    // ------------------------------------------------------------------ listening

    fun startListening() {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val ss = try {
                    ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(Wire.CONTROL_PORT)) }
                } catch (e: IOException) { Log.w("Voltless", "Wi-Fi control listen failed: ${e.message}"); delay(3000); continue }
                server = ss
                listening.value = true
                advertise(ss.localPort)
                try {
                    while (isActive) {
                        val sock = ss.accept()
                        scope.launch(Dispatchers.IO) { serve(sock) }
                    }
                } catch (_: IOException) {
                } finally {
                    listening.value = false
                    unadvertise()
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
        unadvertise()
        listening.value = false
    }

    /** One incoming TCP connection: verify identity with the handshake, then hand the channel to the engine. */
    private suspend fun serve(sock: Socket) {
        runCatching { sock.tcpNoDelay = true }
        val ch = ControlChannel.forWifi(sock, WifiRemote("laptop", null), scope)
        try {
            val peer = Handshake.server(ch, prefs.deviceId, prefs.peerId.value)
            if (peer == null) { Log.w("Voltless", "rejected Wi-Fi peer: device id mismatch"); return }
            ch.remote = WifiRemote(peer.name, peer.id)
            prefs.rememberPeer(peer.id, peer.name, endpointOf(sock))
            onIncoming?.invoke(ch)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w("Voltless", "Wi-Fi handshake failed: ${e.message}")
        } finally {
            ch.close()
        }
    }

    private fun endpointOf(sock: Socket): String? =
        ((sock.remoteSocketAddress as? InetSocketAddress)?.address as? java.net.Inet4Address)?.hostAddress
            ?.let { "$it:${Wire.CONTROL_PORT}" }

    private fun acquireMulticast() {
        if (multicastLock?.isHeld == true) return
        multicastLock = runCatching {
            wifi?.createMulticastLock("voltless-nsd")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
    }

    private fun releaseMulticast() {
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
    }

    private fun advertise(port: Int) {
        val mgr = nsd ?: return
        unadvertise()
        acquireMulticast()
        val info = NsdServiceInfo().apply {
            serviceName = "Voltless-" + prefs.deviceId.take(8)
            serviceType = Wire.SERVICE_TYPE
            setPort(port)
            setAttribute("id", prefs.deviceId)
            setAttribute("name", android.os.Build.MODEL ?: "Android")
            setAttribute("transports", "wifi,bluetooth")
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w("Voltless", "NSD register failed: $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        registration = l
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { Log.w("Voltless", "NSD register error: ${it.message}") }
    }

    private fun unadvertise() {
        val l = registration
        registration = null
        if (l != null) runCatching { nsd?.unregisterService(l) }
        releaseMulticast()
    }

    // ------------------------------------------------------------------ connecting

    /**
     * Opens a verified Wi-Fi control channel to the laptop, or throws [IOException] if it can't be reached this way
     * (the caller then falls back to Bluetooth).
     */
    suspend fun connect(): ControlChannel {
        val expected = prefs.peerId.value

        // Fast path: the endpoint we last reached this laptop on. Only ever a first guess.
        if (expected != null) {
            val ep = prefs.peerEndpoint.value
            val host = ep?.substringBeforeLast(':', "")?.takeIf { it.isNotEmpty() }
            val port = ep?.substringAfterLast(':', "")?.toIntOrNull()
            if (host != null && port != null) {
                dial(host, port, expected, FAST_PATH_TIMEOUT_MS)?.let { return it }
            }
        }

        // Discovery: by device ID when registered; otherwise exactly one other laptop must be visible (bootstrap).
        val peers = discover(DISCOVERY_TIMEOUT_MS, expected)
        val candidates = if (expected != null) peers.filter { it.id.equals(expected, ignoreCase = true) }
        else peers.takeIf { it.size == 1 }.orEmpty()
        for (p in candidates) {
            val host = p.host.hostAddress ?: continue
            // Two tries with a pause: right after the laptop wakes or switches network its first SYN is often lost.
            repeat(DIAL_ATTEMPTS) { attempt ->
                dial(host, p.port, expected, DIAL_TIMEOUT_MS)?.let { return it }
                if (attempt < DIAL_ATTEMPTS - 1) delay(DIAL_RETRY_PAUSE_MS)
            }
        }
        throw IOException(if (candidates.isEmpty()) "laptop not found on Wi-Fi" else "could not connect to the laptop over Wi-Fi")
    }

    /** TCP connect + client handshake. Returns null on any failure (so the caller can try the next option). */
    private suspend fun dial(host: String, port: Int, expected: String?, timeoutMs: Long): ControlChannel? {
        val sock = Socket()
        return try {
            withContext(Dispatchers.IO) { sock.connect(InetSocketAddress(host, port), timeoutMs.toInt()) }
            runCatching { sock.tcpNoDelay = true }
            val ch = ControlChannel.forWifi(sock, WifiRemote("laptop", expected), scope)
            try {
                val peer = Handshake.client(ch, prefs.deviceId, expected)
                ch.remote = WifiRemote(peer.name, peer.id)
                prefs.rememberPeer(peer.id, peer.name, "$host:$port")
                ch
            } catch (e: Throwable) {
                ch.close()
                throw e
            }
        } catch (e: CancellationException) {
            runCatching { sock.close() }
            throw e
        } catch (e: Exception) {
            Log.w("Voltless", "Wi-Fi dial $host:$port failed: ${e.message}")
            runCatching { sock.close() }
            null
        }
    }

    /** Browses NSD for up to [timeoutMs] (returning early once [wantId] is found). Never includes this phone itself. */
    private suspend fun discover(timeoutMs: Long, wantId: String?): List<Peer> {
        val mgr = nsd ?: return emptyList()
        val found = CopyOnWriteArrayList<Peer>()
        val hit = CompletableDeferred<Unit>()
        acquireMulticast()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) { hit.complete(Unit) }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                scope.launch {
                    val p = resolveMutex.withLock { resolve(mgr, info) } ?: return@launch
                    if (p.id.equals(prefs.deviceId, ignoreCase = true)) return@launch // our own advertisement
                    found += p
                    if (wantId != null && p.id.equals(wantId, ignoreCase = true)) hit.complete(Unit)
                }
            }
        }
        try {
            mgr.discoverServices(Wire.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            releaseIfIdle()
            Log.w("Voltless", "NSD discovery failed: ${e.message}")
            return emptyList()
        }
        try {
            withTimeoutOrNull(timeoutMs) { if (wantId != null) hit.await() else delay(timeoutMs) }
        } finally {
            runCatching { mgr.stopServiceDiscovery(listener) }
            releaseIfIdle()
        }
        return found.toList()
    }

    /** The multicast lock is shared with the advertisement; only drop it when we are not advertising. */
    private fun releaseIfIdle() { if (registration == null) releaseMulticast() }

    /** Resolves one NSD result. Android runs one resolve at a time, so "already active" (3) is retried after a pause. */
    private suspend fun resolve(mgr: NsdManager, info: NsdServiceInfo): Peer? {
        repeat(3) { attempt ->
            var busy = false
            val p = resolveOnce(mgr, info) { busy = it }
            if (p != null || !busy) return p
            delay(300L * (attempt + 1))
        }
        return null
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveOnce(mgr: NsdManager, info: NsdServiceInfo, onBusy: (Boolean) -> Unit): Peer? =
        withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                mgr.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, code: Int) {
                        onBusy(code == NsdManager.FAILURE_ALREADY_ACTIVE)
                        if (cont.isActive) cont.resume(null)
                    }
                    override fun onServiceResolved(r: NsdServiceInfo) {
                        val attrs = r.attributes
                        val id = attrs["id"]?.toString(Charsets.UTF_8)
                        val name = attrs["name"]?.toString(Charsets.UTF_8) ?: r.serviceName
                        val host = r.host
                        if (cont.isActive) cont.resume(if (host == null) null else Peer(name, id, host, r.port))
                    }
                })
            }
        }

    private companion object {
        /** Last known endpoint: generous enough for a Wi-Fi radio waking from power save. */
        const val FAST_PATH_TIMEOUT_MS = 3_000L
        /** NSD browse; returns early the moment the registered laptop is found, so a long ceiling costs nothing. */
        const val DISCOVERY_TIMEOUT_MS = 6_000L
        const val DIAL_TIMEOUT_MS = 6_000L
        const val DIAL_ATTEMPTS = 2
        const val DIAL_RETRY_PAUSE_MS = 700L
        const val RESOLVE_TIMEOUT_MS = 3_000L
    }
}
