package com.voltless.companion.core

import android.os.Build
import com.voltless.companion.bluetooth.ControlChannel
import com.voltless.companion.protocol.ControlMsg
import com.voltless.companion.protocol.Wire
import java.io.IOException
import java.util.UUID

/** What a successful handshake tells us about the laptop. */
class PeerIdentity(val id: String, val name: String, val btAddress: String?)

/**
 * The `Hello`/`HelloAck` identity exchange, run identically on a fresh Wi-Fi or Bluetooth control channel. Mirrors
 * `client_handshake` / `server_handshake` in the Linux daemon's controller.rs, with the same accept/reject rules:
 *  - `expected` is the registered laptop's persistent device ID, or null in the one-time bootstrap case;
 *  - with an expected ID, a different peer ID is refused; with none, any well-formed peer is accepted.
 *
 * Hello/HelloAck carry the constant handshake session id, so they are not routed to any transfer session; they land
 * in the channel's [ControlChannel.idle] inbox, which nothing else reads until the handshake has finished.
 */
object Handshake {
    const val TIMEOUT_MS = 5_000L

    private val selfName: String get() = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"

    /** Dialer's half: send Hello, expect an accepting HelloAck whose device ID matches [expected]. */
    suspend fun client(ch: ControlChannel, selfId: String, expected: String?): PeerIdentity {
        ch.send(ControlMsg.Hello(Wire.HANDSHAKE_SESSION, selfId, selfName, listOf("wifi", "bluetooth"), null))
        val reply = ch.idle.recv(TIMEOUT_MS)
        if (reply !is ControlMsg.HelloAck) throw IOException("expected HelloAck from the laptop")
        if (!reply.accepted) throw IOException("The laptop refused the connection (unrecognized device)")
        val peerId = normalize(reply.deviceId)
        if (expected != null && !peerId.equals(expected, ignoreCase = true)) {
            throw IOException("Connected to the wrong device: expected $expected, got $peerId (${reply.deviceName})")
        }
        return PeerIdentity(peerId, reply.deviceName, reply.btAddress)
    }

    /**
     * Acceptor's half: wait for Hello, reply with HelloAck. Returns null for a deliberate rejection (ID mismatch),
     * which has already been communicated to the peer; the caller should drop the connection.
     */
    suspend fun server(ch: ControlChannel, selfId: String, expected: String?): PeerIdentity? {
        val msg = ch.idle.recv(TIMEOUT_MS)
        if (msg !is ControlMsg.Hello) throw IOException("expected Hello as the first message")
        val peerId = normalize(msg.deviceId)
        val accepted = expected == null || peerId.equals(expected, ignoreCase = true)
        ch.send(ControlMsg.HelloAck(Wire.HANDSHAKE_SESSION, selfId, selfName, accepted, null))
        return if (accepted) PeerIdentity(peerId, msg.deviceName, msg.btAddress) else null
    }

    private fun normalize(id: String): String = try {
        UUID.fromString(id).toString()
    } catch (_: IllegalArgumentException) {
        throw IOException("the laptop sent a malformed device id")
    }

    /**
     * Handshake for Bluetooth channels, where either side may have opened the socket. Both ends send Hello at once and
     * answer the other's Hello with HelloAck, so it works no matter who dialled. Bonding already authenticated the
     * link, so a laptop with a different persistent ID than the one remembered is adopted, never refused (the app was
     * reinstalled or its data cleared). Mirrors `bluetooth_handshake` in the Linux daemon.
     */
    suspend fun mutual(ch: ControlChannel, selfId: String): PeerIdentity {
        ch.send(ControlMsg.Hello(Wire.HANDSHAKE_SESSION, selfId, selfName, listOf("wifi", "bluetooth"), null))
        val overall = System.currentTimeMillis() + TIMEOUT_MS
        var limit = overall
        var ack: PeerIdentity? = null
        var hello: PeerIdentity? = null
        while (!(ack != null && hello != null)) {
            val left = limit - System.currentTimeMillis()
            val msg = if (left <= 0) null else ch.idle.recvOrNull(left)
            if (msg == null) {
                if (ack != null || hello != null) break
                throw IOException("timed out waiting for the laptop's HelloAck")
            }
            when (msg) {
                is ControlMsg.Hello -> {
                    val id = normalize(msg.deviceId)
                    ch.send(ControlMsg.HelloAck(Wire.HANDSHAKE_SESSION, selfId, selfName, true, null))
                    hello = PeerIdentity(id, msg.deviceName, msg.btAddress)
                }
                is ControlMsg.HelloAck -> {
                    if (!msg.accepted) throw IOException("The laptop refused the connection")
                    ack = PeerIdentity(normalize(msg.deviceId), msg.deviceName, msg.btAddress)
                    limit = minOf(limit, System.currentTimeMillis() + 1_500)
                }
                else -> {}
            }
        }
        return ack ?: hello ?: throw IOException("handshake produced no laptop identity")
    }
}
