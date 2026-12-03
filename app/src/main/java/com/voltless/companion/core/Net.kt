package com.voltless.companion.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Interface inspection. Nothing here is hard-coded: addresses are read from the live system. */
object Net {
    private val AP_NAME = Regex("^(ap\\d*|swlan\\d*|softap\\d*|wlan\\d+)$")
    private val IGNORE = Regex("^(lo|rmnet.*|ccmni.*|v4-.*|tun.*|p2p.*|bt-pan|rndis.*|usb.*|eth.*|dummy.*|ifb.*|tap.*|wg.*|ppp.*)$")

    @Suppress("DEPRECATION")
    private fun clientWifiInterfaces(ctx: Context): Set<String> {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return emptySet()
        return cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) cm.getLinkProperties(n)?.interfaceName else null
        }.toSet()
    }

    private fun ifaces(): List<NetworkInterface> =
        try { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() } catch (_: Exception) { emptyList() }

    private fun NetworkInterface.privateV4(): Inet4Address? =
        interfaceAddresses.map { it.address }.filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }

    /** Address of this phone's own Wi-Fi access point interface, or null if no hotspot is running. */
    fun hotspotAddress(ctx: Context): Inet4Address? {
        val client = clientWifiInterfaces(ctx)
        for (ni in ifaces()) {
            if (!runCatching { ni.isUp }.getOrDefault(false) || ni.name in client || !AP_NAME.matches(ni.name)) continue
            ni.privateV4()?.let { return it }
        }
        return null
    }

    /** Address on the Wi-Fi network this phone is currently a client of (if any). */
    fun wifiClientAddress(ctx: Context): Inet4Address? {
        val client = clientWifiInterfaces(ctx)
        return ifaces().filter { it.name in client && runCatching { it.isUp }.getOrDefault(false) }
            .firstNotNullOfOrNull { it.privateV4() }
    }

    /** IP we advertise as our endpoint: the hotspot if running, else (optionally) the current Wi-Fi address. */
    fun preferredEndpointIp(ctx: Context, reuseWifi: Boolean): String? =
        hotspotAddress(ctx)?.hostAddress ?: if (reuseWifi) wifiClientAddress(ctx)?.hostAddress else null

    private val IPV4_LITERAL = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /**
     * This phone's own IPv4 address on the subnet that contains [ip] (hotspot or Wi-Fi), or null if [ip] is not on a
     * network we are directly attached to. Only IPv4 literals are accepted, so an untrusted peer can never make this
     * trigger a DNS lookup.
     */
    fun localAddressOnSubnetOf(ip: String): String? {
        if (!IPV4_LITERAL.matches(ip)) return null
        val target = try { InetAddress.getByName(ip) as? Inet4Address } catch (_: Exception) { null } ?: return null
        val t = target.address.fold(0) { a, b -> (a shl 8) or (b.toInt() and 0xff) }
        for (ni in ifaces()) {
            if (IGNORE.matches(ni.name) || !runCatching { ni.isUp }.getOrDefault(false)) continue
            for (ia in ni.interfaceAddresses) {
                val a = ia.address as? Inet4Address ?: continue
                val p = ia.networkPrefixLength.toInt()
                if (p !in 1..32) continue
                val mask = if (p == 32) -1 else (-1 shl (32 - p))
                val m = a.address.fold(0) { x, b -> (x shl 8) or (b.toInt() and 0xff) }
                if ((m and mask) == (t and mask)) return a.hostAddress
            }
        }
        return null
    }

    /** True if [ip] lies inside a subnet this phone is directly attached to (hotspot or Wi-Fi). */
    fun isOnLocalSubnet(ip: String): Boolean = localAddressOnSubnetOf(ip) != null
}
