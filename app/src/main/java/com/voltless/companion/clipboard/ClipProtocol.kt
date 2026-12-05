package com.voltless.companion.clipboard

import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Clipboard sync wire format. Mirrors `src/clipboard.rs` on the laptop: newline-delimited JSON in the same externally
 * tagged style as the file-transfer control channel, but on its own RFCOMM service so it always uses Bluetooth.
 */
object ClipWire {
    /** Must equal `CLIP_UUID` in clipboard.rs. */
    const val SERVICE_UUID = "7b1a9b5c-2b7e-4b9b-9b1a-7f3c1e2d4a02"

    const val MAX_TEXT_BYTES = 200 * 1024
    const val MAX_IMAGE_BYTES = 3 * 1024 * 1024

    /** Raw bytes per ClipChunk (about 16 KB after base64). */
    const val CHUNK_BYTES = 12 * 1024
    const val MAX_LINE = 64 * 1024
    const val MAX_CHUNKS = 4096
    const val VERSION = 1
}

enum class ClipKind(val wire: String) {
    TEXT("text"), IMAGE("image");

    companion object {
        fun of(wire: String): ClipKind? = entries.firstOrNull { it.wire == wire }
    }
}

/** One clipboard item, ready to send or just received. [auto] = produced by automatic sync rather than a button press. */
class ClipPayload(val kind: ClipKind, val mime: String, val data: ByteArray, val auto: Boolean) {
    val sha256: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    }

    fun describe(): String = "${if (kind == ClipKind.TEXT) "text" else "image"}, ${humanBytes(data.size)}"

    companion object {
        fun text(text: String, auto: Boolean): ClipPayload {
            val bytes = text.toByteArray(Charsets.UTF_8)
            require(bytes.isNotEmpty()) { "clipboard text is empty" }
            require(bytes.size <= ClipWire.MAX_TEXT_BYTES) {
                "text is too large (${bytes.size / 1024} KB, limit ${ClipWire.MAX_TEXT_BYTES / 1024} KB)"
            }
            return ClipPayload(ClipKind.TEXT, "text/plain", bytes, auto)
        }

        /** [mime] must be image/png or image/jpeg. */
        fun image(bytes: ByteArray, mime: String, auto: Boolean): ClipPayload {
            require(bytes.isNotEmpty()) { "clipboard image is empty" }
            require(bytes.size <= ClipWire.MAX_IMAGE_BYTES) {
                "image is too large (${"%.1f".format(bytes.size / (1024.0 * 1024.0))} MB, limit ${ClipWire.MAX_IMAGE_BYTES / (1024 * 1024)} MB)"
            }
            require(mime == "image/png" || mime == "image/jpeg") { "unsupported image type $mime" }
            return ClipPayload(ClipKind.IMAGE, mime, bytes, auto)
        }
    }
}

fun humanBytes(n: Int): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
    else -> "%.1f MB".format(n / (1024.0 * 1024.0))
}

class ClipProtocolException(message: String) : Exception(message)

sealed class ClipMsg {
    class Hello(val deviceId: String, val name: String, val version: Int) : ClipMsg()

    class Meta(
        val id: String, val kind: String, val mime: String, val size: Long,
        val sha256: String, val chunks: Int, val auto: Boolean,
    ) : ClipMsg()

    class Chunk(val id: String, val seq: Int, val data: String) : ClipMsg()

    class Ack(val id: String, val ok: Boolean, val message: String) : ClipMsg()

    fun toLine(): String {
        val (tag, body) = when (this) {
            is Hello -> "ClipHello" to JSONObject()
                .put("device_id", deviceId).put("name", name).put("version", version)
            is Meta -> "ClipMeta" to JSONObject()
                .put("id", id).put("kind", kind).put("mime", mime).put("size", size)
                .put("sha256", sha256).put("chunks", chunks).put("auto", auto)
            is Chunk -> "ClipChunk" to JSONObject()
                .put("id", id).put("seq", seq).put("data", data)
            is Ack -> "ClipAck" to JSONObject()
                .put("id", id).put("ok", ok).put("message", message)
        }
        return JSONObject().put(tag, body).toString()
    }

    companion object {
        fun parse(line: String): ClipMsg {
            val root = try { JSONObject(line) } catch (e: Exception) { throw ClipProtocolException("bad JSON") }
            if (root.length() != 1) throw ClipProtocolException("expected one tagged variant")
            val tag = root.keys().next()
            val b = root.optJSONObject(tag) ?: throw ClipProtocolException("variant body missing")
            try {
                return when (tag) {
                    "ClipHello" -> Hello(b.getString("device_id"), b.optString("name", ""), b.optInt("version", 1))
                    "ClipMeta" -> Meta(
                        b.getString("id"), b.getString("kind"), b.getString("mime"), b.getLong("size"),
                        b.getString("sha256"), b.getInt("chunks"), b.optBoolean("auto", false),
                    )
                    "ClipChunk" -> Chunk(b.getString("id"), b.getInt("seq"), b.getString("data"))
                    "ClipAck" -> Ack(b.getString("id"), b.getBoolean("ok"), b.optString("message", ""))
                    else -> throw ClipProtocolException("unknown message $tag")
                }
            } catch (e: ClipProtocolException) {
                throw e
            } catch (e: Exception) {
                throw ClipProtocolException("invalid $tag: ${e.message}")
            }
        }

        fun encode(bytes: ByteArray, offset: Int, length: Int): String =
            Base64.encodeToString(bytes, offset, length, Base64.NO_WRAP)

        fun decode(s: String): ByteArray? = try { Base64.decode(s, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { null }
    }
}
