package com.voltless.companion.protocol

import org.json.JSONArray
import org.json.JSONObject

/** Constants fixed by the Linux implementation (src/protocol.rs, bluetooth.rs, transfer.rs, controller.rs). */
object Wire {
    const val SERVICE_UUID = "7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a01"
    const val TRANSFER_PORT = 51117

    /** Wi-Fi control channel port. Same value as `wifi_control::CONTROL_PORT` in the Linux daemon. */
    const val CONTROL_PORT = 51118

    /** mDNS/DNS-SD service type. Linux uses `_voltless-ctrl._tcp.local.`; Android's NSD strips the trailing dot/local. */
    const val SERVICE_TYPE = "_voltless-ctrl._tcp"

    /** `session_id` carried by Hello/HelloAck (same as `HANDSHAKE_SESSION` in protocol.rs). */
    const val HANDSHAKE_SESSION = "handshake"
    const val CHUNK = 64 * 1024
    const val TAG_LEN = 16
    const val MAX_LINE = 1 shl 20

    /** `Reject` reason: "I can't reach you and have no hotspot credentials; resend with them". Same string as REJECT_HOTSPOT_REQUIRED in protocol.rs. */
    const val REJECT_HOTSPOT_REQUIRED = "hotspot-required"
}

class ProtocolException(message: String) : Exception(message)

data class Endpoint(val ip: String, val port: Int)

/**
 * Mirrors Rust's externally tagged serde enum `ControlMsg`:  {"SendOffer":{...}}  — one JSON object per line.
 * Field names and types are identical to src/protocol.rs. `Option<T>` fields are JSON null (or absent).
 */
sealed class ControlMsg {
    abstract val sessionId: String

    /** Linux -> Android. [endpoint] is only a hint: the laptop's own Wi-Fi address. */
    class SendOffer(
        override val sessionId: String,
        val filename: String,
        val size: Long,
        val sha256: String,
        val key: ByteArray,
        val endpoint: Endpoint?,
    ) : ControlMsg()

    class Accept(override val sessionId: String) : ControlMsg()
    class Reject(override val sessionId: String, val reason: String) : ControlMsg()

    /** Android -> Linux: our receiving endpoint; [ssid]/[password] only when the laptop may need to join a hotspot. */
    class HotspotInfo(
        override val sessionId: String,
        val hotspotActive: Boolean,
        val ssid: String?,
        val password: String?,
        val endpoint: Endpoint,
    ) : ControlMsg()

    /** Android -> Linux: sent the instant we start switching the hotspot on, so the laptop starts scanning at once. */
    class HotspotStarting(override val sessionId: String) : ControlMsg()

    /** Android -> Linux: "I want to push a file to you." [endpoint] is only a hint: our own address on a network we are attached to. */
    class ReceiveRequest(
        override val sessionId: String,
        val filename: String,
        val size: Long,
        val sha256: String,
        val key: ByteArray,
        val hotspotActive: Boolean,
        val ssid: String?,
        val password: String?,
        val endpoint: Endpoint?,
    ) : ControlMsg()

    /** Linux -> Android: the laptop's listening endpoint. The key is NOT repeated here. */
    class ReceiveReady(override val sessionId: String, val endpoint: Endpoint) : ControlMsg()

    /** Either side -> other, first message on a new control channel (any transport). Mirrors `ControlMsg::Hello`. */
    class Hello(
        override val sessionId: String,
        val deviceId: String,
        val deviceName: String,
        val transports: List<String>,
        val btAddress: String?,
    ) : ControlMsg()

    /** Reply to [Hello]. `accepted = false` means the sender refuses the connection. Mirrors `ControlMsg::HelloAck`. */
    class HelloAck(
        override val sessionId: String,
        val deviceId: String,
        val deviceName: String,
        val accepted: Boolean,
        val btAddress: String?,
    ) : ControlMsg()

    class Cancel(override val sessionId: String) : ControlMsg()
    class Done(override val sessionId: String, val ok: Boolean, val message: String) : ControlMsg()

    fun toLine(): String {
        val (tag, body) = when (this) {
            is SendOffer -> "SendOffer" to JSONObject()
                .put("session_id", sessionId).put("filename", filename).put("size", size)
                .put("sha256", sha256).put("key", keyJson(key))
                .also { if (endpoint != null) it.put("endpoint", endpoint.toJson()) }
            is Hello -> "Hello" to JSONObject()
                .put("session_id", sessionId).put("device_id", deviceId).put("device_name", deviceName)
                .put("transports", JSONArray(transports))
                .also { if (btAddress != null) it.put("bt_address", btAddress) }
            is HelloAck -> "HelloAck" to JSONObject()
                .put("session_id", sessionId).put("device_id", deviceId).put("device_name", deviceName)
                .put("accepted", accepted)
                .also { if (btAddress != null) it.put("bt_address", btAddress) }
            is HotspotStarting -> "HotspotStarting" to JSONObject().put("session_id", sessionId)
            is Accept -> "Accept" to JSONObject().put("session_id", sessionId)
            is Reject -> "Reject" to JSONObject().put("session_id", sessionId).put("reason", reason)
            is HotspotInfo -> "HotspotInfo" to JSONObject()
                .put("session_id", sessionId).put("hotspot_active", hotspotActive)
                .put("ssid", ssid ?: JSONObject.NULL).put("password", password ?: JSONObject.NULL)
                .put("endpoint", endpoint.toJson())
            is ReceiveRequest -> "ReceiveRequest" to JSONObject()
                .put("session_id", sessionId).put("filename", filename).put("size", size)
                .put("sha256", sha256).put("key", keyJson(key)).put("hotspot_active", hotspotActive)
                .put("ssid", ssid ?: JSONObject.NULL).put("password", password ?: JSONObject.NULL)
                .also { if (endpoint != null) it.put("endpoint", endpoint.toJson()) }
            is ReceiveReady -> "ReceiveReady" to JSONObject()
                .put("session_id", sessionId).put("endpoint", endpoint.toJson())
            is Cancel -> "Cancel" to JSONObject().put("session_id", sessionId)
            is Done -> "Done" to JSONObject()
                .put("session_id", sessionId).put("ok", ok).put("message", message)
        }
        return JSONObject().put(tag, body).toString()
    }

    companion object {
        fun parse(line: String): ControlMsg {
            val root = try { JSONObject(line) } catch (e: Exception) { throw ProtocolException("bad JSON") }
            if (root.length() != 1) throw ProtocolException("expected one tagged variant")
            val tag = root.keys().next()
            val b = root.optJSONObject(tag) ?: throw ProtocolException("variant body missing")
            try {
                val sid = b.getString("session_id")
                return when (tag) {
                    "SendOffer" -> SendOffer(
                        sid, b.getString("filename"), b.getLong("size"), b.getString("sha256"),
                        keyOf(b.getJSONArray("key")), optEndpoint(b),
                    )
                    "Hello" -> Hello(
                        sid, b.getString("device_id"), b.getString("device_name"),
                        b.optJSONArray("transports")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                        optString(b, "bt_address"),
                    )
                    "HelloAck" -> HelloAck(
                        sid, b.getString("device_id"), b.getString("device_name"),
                        b.getBoolean("accepted"), optString(b, "bt_address"),
                    )
                    "HotspotStarting" -> HotspotStarting(sid)
                    "Accept" -> Accept(sid)
                    "Reject" -> Reject(sid, b.getString("reason"))
                    "HotspotInfo" -> HotspotInfo(
                        sid, b.optBoolean("hotspot_active", false), optString(b, "ssid"), optString(b, "password"),
                        endpointOf(b.getJSONObject("endpoint")),
                    )
                    "ReceiveRequest" -> ReceiveRequest(
                        sid, b.getString("filename"), b.getLong("size"), b.getString("sha256"),
                        keyOf(b.getJSONArray("key")), b.optBoolean("hotspot_active", false),
                        optString(b, "ssid"), optString(b, "password"), optEndpoint(b),
                    )
                    "ReceiveReady" -> ReceiveReady(sid, endpointOf(b.getJSONObject("endpoint")))
                    "Cancel" -> Cancel(sid)
                    "Done" -> Done(sid, b.getBoolean("ok"), b.getString("message"))
                    else -> throw ProtocolException("unknown message $tag")
                }
            } catch (e: ProtocolException) {
                throw e
            } catch (e: Exception) {
                throw ProtocolException("invalid $tag: ${e.message}")
            }
        }

        /** JSON null and a missing key both mean "absent" (org.json's optString would turn null into "null"). */
        private fun optString(o: JSONObject, name: String): String? = if (o.isNull(name)) null else o.getString(name)

        private fun optEndpoint(o: JSONObject): Endpoint? = o.optJSONObject("endpoint")?.let { endpointOf(it) }

        private fun endpointOf(o: JSONObject) = Endpoint(o.getString("ip"), o.getInt("port"))

        private fun keyOf(a: JSONArray): ByteArray {
            if (a.length() != 32) throw ProtocolException("key must be 32 bytes")
            return ByteArray(32) { i ->
                val v = a.getInt(i)
                if (v !in 0..255) throw ProtocolException("key byte out of range")
                v.toByte()
            }
        }

        private fun keyJson(key: ByteArray): JSONArray {
            val a = JSONArray()
            for (b in key) a.put(b.toInt() and 0xff)
            return a
        }
    }
}

private fun Endpoint.toJson() = JSONObject().put("ip", ip).put("port", port)
