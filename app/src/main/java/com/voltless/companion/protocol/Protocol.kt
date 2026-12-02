package com.voltless.companion.protocol

import org.json.JSONArray
import org.json.JSONObject

/** Constants fixed by the Linux reference implementation (src/protocol.rs, bluetooth.rs, transfer.rs). */
object Wire {
    const val SERVICE_UUID = "7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a01"
    const val TRANSFER_PORT = 51117
    const val CHUNK = 64 * 1024
    const val TAG_LEN = 16
    const val MAX_LINE = 1 shl 20
}

class ProtocolException(message: String) : Exception(message)

data class Endpoint(val ip: String?, val port: Int)

/**
 * Mirrors Rust's externally tagged serde enum:  {"SendOffer":{...}}  — one JSON object per line.
 * Field names and types are identical to ControlMsg in src/protocol.rs.
 */
sealed class ControlMsg {
    abstract val sessionId: String

    class SendOffer(
        override val sessionId: String,
        val filename: String,
        val size: Long,
        val sha256: String,
        val endpoint: Endpoint,
        val key: ByteArray,
    ) : ControlMsg()

    class Accept(override val sessionId: String) : ControlMsg()
    class Reject(override val sessionId: String, val reason: String) : ControlMsg()
    class HotspotInfo(
        override val sessionId: String,
        val ssid: String,
        val password: String,
        val endpoint: Endpoint,
    ) : ControlMsg()

    class ReceiveRequest(override val sessionId: String) : ControlMsg()
    class ReceiveReady(override val sessionId: String, val endpoint: Endpoint, val key: ByteArray) : ControlMsg()
    class Cancel(override val sessionId: String) : ControlMsg()
    class Done(override val sessionId: String, val ok: Boolean, val message: String) : ControlMsg()

    fun toLine(): String {
        val (tag, body) = when (this) {
            is SendOffer -> "SendOffer" to JSONObject()
                .put("session_id", sessionId).put("filename", filename).put("size", size)
                .put("sha256", sha256).put("endpoint", endpoint.toJson()).put("key", keyJson(key))
            is Accept -> "Accept" to JSONObject().put("session_id", sessionId)
            is Reject -> "Reject" to JSONObject().put("session_id", sessionId).put("reason", reason)
            is HotspotInfo -> "HotspotInfo" to JSONObject()
                .put("session_id", sessionId).put("ssid", ssid).put("password", password)
                .put("endpoint", endpoint.toJson())
            is ReceiveRequest -> "ReceiveRequest" to JSONObject().put("session_id", sessionId)
            is ReceiveReady -> "ReceiveReady" to JSONObject()
                .put("session_id", sessionId).put("endpoint", endpoint.toJson()).put("key", keyJson(key))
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
                        endpointOf(b.getJSONObject("endpoint")), keyOf(b.getJSONArray("key")),
                    )
                    "Accept" -> Accept(sid)
                    "Reject" -> Reject(sid, b.getString("reason"))
                    "HotspotInfo" -> HotspotInfo(
                        sid, b.getString("ssid"), b.getString("password"), endpointOf(b.getJSONObject("endpoint")),
                    )
                    "ReceiveRequest" -> ReceiveRequest(sid)
                    "ReceiveReady" -> ReceiveReady(sid, endpointOf(b.getJSONObject("endpoint")), keyOf(b.getJSONArray("key")))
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

        private fun endpointOf(o: JSONObject) =
            Endpoint(if (o.isNull("ip")) null else o.getString("ip"), o.getInt("port"))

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

private fun Endpoint.toJson() = JSONObject().put("ip", ip ?: JSONObject.NULL).put("port", port)
