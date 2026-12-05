package com.voltless.companion.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.voltless.companion.core.Handshake
import com.voltless.companion.core.Prefs
import com.voltless.companion.core.UserError
import com.voltless.companion.core.ioCancellable
import com.voltless.companion.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic RFCOMM control link. We both LISTEN (Linux connects to us) and CONNECT (we connect to Linux)
 * using the shared service UUID. Only the registered, bonded device is ever served or contacted.
 */
@SuppressLint("MissingPermission")
class BtManager(private val ctx: Context, private val prefs: Prefs, private val scope: CoroutineScope) {
    private val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private val uuid: UUID = UUID.fromString(Wire.SERVICE_UUID)

    val enabled = MutableStateFlow(adapter?.isEnabled == true)
    /** True while the registered device has an active Bluetooth (ACL) link to this phone. */
    val aclConnected = MutableStateFlow(false)
    val listening = MutableStateFlow(false)

    var onIncoming: (suspend (ControlChannel) -> Unit)? = null
    private var serverJob: Job? = null
    @Volatile private var server: BluetoothServerSocket? = null

    val isEnabled get() = adapter?.isEnabled == true
    val available get() = adapter != null

    fun hasPermission() = Build.VERSION.SDK_INT < 31 ||
        ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    init {
        val f = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(ctx, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        enabled.value = adapter?.isEnabled == true
                        if (!enabled.value) aclConnected.value = false
                    }
                    BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        val dev = if (Build.VERSION.SDK_INT >= 33)
                            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        if (dev != null && dev.address.equals(prefs.deviceAddress.value, ignoreCase = true))
                            aclConnected.value = i.action == BluetoothDevice.ACTION_ACL_CONNECTED
                    }
                }
            }
        }, f, ContextCompat.RECEIVER_EXPORTED) // system broadcasts
    }

    /** Best-effort probe of the ACL state (hidden API; falls back to the last broadcast). */
    fun refresh() {
        enabled.value = adapter?.isEnabled == true
        val dev = registeredDevice() ?: run { aclConnected.value = false; return }
        runCatching { aclConnected.value = dev.javaClass.getMethod("isConnected").invoke(dev) as Boolean }
    }

    /** True if [d] advertises the Voltless SPP service (strongest signal; from the cached SDP records). */
    private fun hasVoltlessService(d: BluetoothDevice): Boolean =
        d.uuids?.any { it.uuid == uuid } == true

    /**
     * Same two-signal logic as `is_plausible_phone` in the Linux daemon (mirrored for the laptop side):
     *  1. the device advertises our SERVICE_UUID -> trusted outright; otherwise
     *  2. its major device class is Computer or Phone and NOT Audio/Video, Peripheral, Wearable or Toy.
     * This stops an unrelated bonded device (a speaker, earbuds, a watch...) from being offered or picked.
     */
    fun isPlausibleLaptop(d: BluetoothDevice): Boolean {
        if (hasVoltlessService(d)) return true
        val major = d.bluetoothClass?.majorDeviceClass ?: return false
        return when (major) {
            BluetoothClass.Device.Major.AUDIO_VIDEO,
            BluetoothClass.Device.Major.PERIPHERAL,
            BluetoothClass.Device.Major.WEARABLE,
            BluetoothClass.Device.Major.TOY -> false
            BluetoothClass.Device.Major.COMPUTER, BluetoothClass.Device.Major.PHONE -> true
            else -> false
        }
    }

    /** Bonded devices that plausibly are the laptop, devices advertising our service first. */
    fun bondedDevices(): List<BluetoothDevice> {
        if (!hasPermission()) return emptyList()
        val all = adapter?.bondedDevices?.toList().orEmpty()
        // Best effort: refresh cached SDP records so a UUID match is seen next time even if absent now.
        all.forEach { d -> if (d.uuids == null) runCatching { d.fetchUuidsWithSdp() } }
        return all.filter { isPlausibleLaptop(it) }.sortedByDescending { hasVoltlessService(it) }
    }

    fun registeredDevice(): BluetoothDevice? {
        val addr = prefs.deviceAddress.value ?: return null
        if (!hasPermission()) return null
        return adapter?.bondedDevices?.firstOrNull { it.address.equals(addr, ignoreCase = true) }
            // A manually entered address that isn't (or is no longer) in the bonded list: connect() reports the pairing problem.
            ?: runCatching { adapter?.getRemoteDevice(addr.uppercase()) }.getOrNull()
    }

    /** Name of the bonded device with this address, if any (used to label a manually entered address). */
    fun nameOfBonded(addr: String): String? =
        if (!hasPermission()) null
        else adapter?.bondedDevices?.firstOrNull { it.address.equals(addr, ignoreCase = true) }?.name

    fun startListening() {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            while (isActive) {
                if (!hasPermission()) { delay(3000); continue }
                if (!enabled.value) { listening.value = false; enabled.first { it } }
                val ss = try {
                    adapter!!.listenUsingRfcommWithServiceRecord("Voltless", uuid)
                } catch (e: IOException) {
                    Log.w("Voltless", "secure listen failed: ${e.message}; trying insecure")
                    try { adapter!!.listenUsingInsecureRfcommWithServiceRecord("Voltless", uuid) }
                    catch (e2: IOException) { Log.w("Voltless", "listen failed: ${e2.message}"); delay(2000); continue }
                }
                server = ss
                listening.value = true
                try {
                    while (isActive) {
                        val sock = ss.accept()
                        val dev = sock.remoteDevice
                        // Pairing is the transport-level check; the Hello device-ID handshake below is the identity check.
                        // So a differing address no longer rejects by itself (the stored one is corrected after the handshake).
                        val ok = dev.bondState == BluetoothDevice.BOND_BONDED
                        if (!ok) { Log.w("Voltless", "rejected RFCOMM from unregistered device"); runCatching { sock.close() }; continue }
                        aclConnected.value = true
                        val ch = ControlChannel.forBluetooth(sock, dev, scope)
                        scope.launch {
                            try {
                                // Either side may have dialled, so both say Hello at once (see Handshake.mutual). A bonded
                                // laptop with a new ID replaces the remembered one.
                                val peer = Handshake.mutual(ch, prefs.deviceId)
                                prefs.rememberPeer(peer.id, peer.name, null)
                                if (!dev.address.equals(prefs.deviceAddress.value, ignoreCase = true)) prefs.updateDeviceAddress(dev.address)
                                onIncoming?.invoke(ch)
                            } catch (e: IOException) {
                                Log.w("Voltless", "Bluetooth handshake failed: ${e.message}")
                            } finally { ch.close() }
                        }
                    }
                } catch (_: IOException) {
                } finally {
                    listening.value = false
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
        listening.value = false
    }

    /**
     * Serialises every outgoing RFCOMM connect (file-transfer control link AND clipboard link). Android's Bluetooth stack
     * runs one SDP lookup / RFCOMM connect at a time: a second one started while the first is in flight makes both fail
     * ("read failed, socket might closed") or stall. After each dial we hold the lock for a short settle time so the
     * stack and the radio (which Wi-Fi shares on most phones) are quiet before the next request goes out.
     */
    private val dialLock = Mutex()

    suspend fun <T> exclusiveDial(block: suspend () -> T): T = dialLock.withLock {
        try {
            block()
        } finally {
            withContext(NonCancellable) { delay(DIAL_SETTLE_MS) }
        }
    }

    /** Opens a fresh RFCOMM channel to the registered device (with retries). One dial at a time (see [exclusiveDial]). */
    suspend fun connect(device: BluetoothDevice): ControlChannel = exclusiveDial { connectLocked(device) }

    private suspend fun connectLocked(device: BluetoothDevice): ControlChannel {
        if (!hasPermission()) throw UserError("Bluetooth permission is required.")
        if (!isEnabled) throw UserError("Bluetooth is turned off.")
        if (device.bondState != BluetoothDevice.BOND_BONDED) throw UserError("The laptop is no longer paired. Pair it again in Bluetooth settings.")
        var last: String? = null
        repeat(3) { attempt ->
            runCatching { adapter?.cancelDiscovery() }
            val sock = if (attempt == 1) device.createInsecureRfcommSocketToServiceRecord(uuid)
                       else device.createRfcommSocketToServiceRecord(uuid)
            try {
                ioCancellable(onCancel = { sock.close() }) { sock.connect() }
                aclConnected.value = true
                val ch = ControlChannel.forBluetooth(sock, device, scope)
                try {
                    val peer = Handshake.mutual(ch, prefs.deviceId)
                    prefs.rememberPeer(peer.id, peer.name, null)
                    if (!device.address.equals(prefs.deviceAddress.value, ignoreCase = true)) prefs.updateDeviceAddress(device.address)
                    return ch
                } catch (e: Throwable) {
                    ch.close()
                    if (e is CancellationException) throw e
                    throw IOException(e.message ?: "Bluetooth handshake with the laptop failed.")
                }
            } catch (e: IOException) {
                last = e.message
                runCatching { sock.close() }
                // Growing pause (1.5 s, then 3 s) instead of hammering a stack that has just refused us.
                if (attempt < 2) delay(1500L * (attempt + 1))
            }
        }
        throw UserError("Could not reach ${device.name ?: "the laptop"} over Bluetooth (${last ?: "no response"}). Make sure Voltless is running on the laptop.")
    }

    /**
     * Connects to the registered laptop, or - when none is registered (Wi-Fi-first setups never pick one) - to each
     * bonded device that plausibly is the laptop, Voltless-advertising ones first, until one answers as Voltless.
     * A registered, still-bonded laptop is the only device ever dialled: trying every other bonded phone/computer
     * after it just multiplies the Bluetooth traffic.
     */
    suspend fun connectAny(): ControlChannel {
        val registered = registeredDevice()
        val list = if (registered != null && registered.bondState == BluetoothDevice.BOND_BONDED) {
            listOf(registered)
        } else buildList {
            registered?.let { add(it) }
            bondedDevices().forEach { d -> if (none { it.address == d.address }) add(d) }
        }
        if (list.isEmpty()) throw UserError("No paired laptop found. Pair this phone with the laptop in Bluetooth settings.")
        var last: Exception? = null
        for (d in list) {
            try { return connect(d) } catch (e: CancellationException) { throw e } catch (e: Exception) { last = e }
        }
        throw last ?: UserError("Could not reach the laptop over Bluetooth.")
    }

    private companion object {
        /** Quiet time after every outgoing RFCOMM dial before the next one may start. */
        const val DIAL_SETTLE_MS = 400L
    }
}
