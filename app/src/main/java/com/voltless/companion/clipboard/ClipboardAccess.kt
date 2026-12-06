package com.voltless.companion.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Reads the system clipboard into a [ClipPayload] and writes a received one back.
 *
 * Android only lets an app READ the clipboard while it is the focused app (or the default keyboard); writing is allowed
 * any time. That is why sending from the phone happens while Voltless is open, from the notification button (which
 * opens a transparent, briefly focused activity), or through Share, while receiving works in the background.
 *
 * With a privileged server set up (see ShizukuBridge / IPrivService.getClipboardText), ClipManager's background
 * watcher reads the clipboard through that instead, which isn't subject to the focus restriction, so copies made
 * anywhere on the phone are picked up without the user ever opening Voltless. This class is unaffected either way:
 * it stays the focus-gated fallback and the one path used for writing.
 *
 * Supported: plain text (up to 200 KB), a single small text file (treated as text) and images (up to 3 MB; PNG/JPEG
 * as-is, anything else, or anything larger, is re-encoded as JPEG). Video and other files are refused.
 */
object ClipboardAccess {
    sealed class ReadResult {
        class Ok(val payload: ClipPayload) : ReadResult()
        /** Nothing on the clipboard. */
        object Empty : ReadResult()
        /** Something is on the clipboard but Android refused to hand it over (we are not focused yet). */
        object Denied : ReadResult()
        /** Deliberately not synced (sensitive content, or unsupported content during automatic sync). */
        object Skip : ReadResult()
        class Error(val message: String) : ReadResult()
    }

    /** Largest source image we are willing to decode before shrinking it. */
    private const val MAX_SOURCE_IMAGE = 20 * 1024 * 1024
    private const val SENSITIVE_EXTRA = "android.content.extra.IS_SENSITIVE" // ClipDescription.EXTRA_IS_SENSITIVE, API 33

    fun read(ctx: Context, auto: Boolean): ReadResult {
        val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return ReadResult.Empty
        val desc = cm.primaryClipDescription ?: return ReadResult.Empty
        if (auto && isSensitive(desc)) return ReadResult.Skip
        val clip = try {
            cm.primaryClip
        } catch (e: SecurityException) {
            return ReadResult.Denied
        } ?: return if (desc.mimeTypeCount > 0) ReadResult.Denied else ReadResult.Empty
        if (clip.itemCount == 0) return ReadResult.Empty
        val item = clip.getItemAt(0)

        val text = item.text
        if (!text.isNullOrEmpty()) {
            return try {
                ReadResult.Ok(ClipPayload.text(text.toString(), auto))
            } catch (e: IllegalArgumentException) {
                ReadResult.Error("Not synced: ${e.message}")
            }
        }
        val uri = item.uri ?: return ReadResult.Empty
        return readUri(ctx.contentResolver, uri, desc, auto)
    }

    private fun isSensitive(desc: ClipDescription): Boolean =
        desc.extras?.getBoolean(SENSITIVE_EXTRA, false) == true

    private fun readUri(cr: ContentResolver, uri: Uri, desc: ClipDescription, auto: Boolean): ReadResult {
        val mime = (cr.getType(uri) ?: if (desc.mimeTypeCount > 0) desc.getMimeType(0) else null)
            ?.lowercase().orEmpty()
        return when {
            mime.startsWith("image/") -> readImage(cr, uri, auto)
            mime.startsWith("text/") -> readTextFile(cr, uri, auto)
            auto -> ReadResult.Skip
            else -> ReadResult.Error(
                "Only text and images can be synced (this is ${mime.ifEmpty { "a file" }}). Video and files are not supported.",
            )
        }
    }

    private fun readTextFile(cr: ContentResolver, uri: Uri, auto: Boolean): ReadResult {
        val bytes: ByteArray?
        try {
            val stream = cr.openInputStream(uri) ?: return ReadResult.Error("Could not open the copied file.")
            bytes = stream.use { readLimited(it, ClipWire.MAX_TEXT_BYTES) }
        } catch (e: Exception) {
            return ReadResult.Error("Could not read the copied file: ${e.message}")
        }
        if (bytes == null) {
            return ReadResult.Error("That file is too large to sync (limit ${ClipWire.MAX_TEXT_BYTES / 1024} KB for text files).")
        }
        val decoded = try {
            if (bytes.contains(0)) throw CharacterCodingException()
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            return if (auto) ReadResult.Skip else ReadResult.Error("Only UTF-8 text files can be synced.")
        }
        return try {
            ReadResult.Ok(ClipPayload.text(decoded, auto))
        } catch (e: IllegalArgumentException) {
            ReadResult.Error("Not synced: ${e.message}")
        }
    }

    private fun readImage(cr: ContentResolver, uri: Uri, auto: Boolean): ReadResult {
        val bytes: ByteArray?
        try {
            val stream = cr.openInputStream(uri) ?: return ReadResult.Error("Could not open the copied image.")
            bytes = stream.use { readLimited(it, MAX_SOURCE_IMAGE) }
        } catch (e: Exception) {
            return ReadResult.Error("Could not read the copied image: ${e.message}")
        }
        if (bytes == null) return ReadResult.Error("That image is too large to sync.")

        val sniffed = sniffMime(bytes)
        try {
            if (sniffed != null && bytes.size <= ClipWire.MAX_IMAGE_BYTES) {
                return ReadResult.Ok(ClipPayload.image(bytes, sniffed, auto))
            }
            val jpeg = fitJpeg(bytes, ClipWire.MAX_IMAGE_BYTES)
                ?: return ReadResult.Error("That image could not be shrunk below ${ClipWire.MAX_IMAGE_BYTES / (1024 * 1024)} MB.")
            return ReadResult.Ok(ClipPayload.image(jpeg, "image/jpeg", auto))
        } catch (e: IllegalArgumentException) {
            return ReadResult.Error("Not synced: ${e.message}")
        } catch (e: OutOfMemoryError) {
            return ReadResult.Error("That image is too large to process.")
        }
    }

    /** Reads at most [limit] bytes; null if the stream holds more. */
    private fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun sniffMime(b: ByteArray): String? = when {
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() -> "image/png"
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
        else -> null
    }

    private fun exifRotation(bytes: ByteArray): Int = runCatching {
        when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)

    /**
     * Re-encodes any decodable image as JPEG no larger than [max] bytes: first by lowering quality, then by shrinking.
     * Transparency is flattened onto white.
     */
    private fun fitJpeg(bytes: ByteArray, max: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val rotation = exifRotation(bytes)
        var maxSide = 2560

        repeat(4) {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null

            var bmp = decoded
            val longest = maxOf(bmp.width, bmp.height)
            if (longest > maxSide || rotation != 0) {
                val m = Matrix()
                if (longest > maxSide) { val s = maxSide.toFloat() / longest; m.postScale(s, s) }
                if (rotation != 0) m.postRotate(rotation.toFloat())
                val t = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (t !== bmp) bmp.recycle()
                bmp = t
            }
            val flat = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
            Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(bmp, 0f, 0f, null) }
            bmp.recycle()

            for (q in intArrayOf(85, 70, 55)) {
                val out = ByteArrayOutputStream()
                flat.compress(Bitmap.CompressFormat.JPEG, q, out)
                if (out.size() <= max) { flat.recycle(); return out.toByteArray() }
            }
            flat.recycle()
            maxSide = maxSide * 3 / 4
        }
        return null
    }

    // ------------------------------------------------------------------ writing

    /** Puts [p] on the system clipboard. Call on the main thread. */
    fun apply(ctx: Context, p: ClipPayload) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
            ?: throw IllegalStateException("no clipboard service")
        val clip = when (p.kind) {
            ClipKind.TEXT -> ClipData.newPlainText("Voltless", String(p.data, Charsets.UTF_8))
            ClipKind.IMAGE -> ClipData.newUri(ctx.contentResolver, "Voltless image", writeImage(ctx, p))
        }
        cm.setPrimaryClip(clip)
    }

    /** Current clip's timestamp (0 if unknown); used to notice changes without reading the content. */
    fun clipTimestamp(ctx: Context): Long {
        val d = ctx.getSystemService(ClipboardManager::class.java)?.primaryClipDescription ?: return 0L
        return d.timestamp
    }

    private fun writeImage(ctx: Context, p: ClipPayload): Uri {
        val dir = File(ctx.cacheDir, "clip").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        val ext = if (p.mime == "image/png") "png" else "jpg"
        val file = File(dir, "clip_${p.sha256.take(12)}.$ext")
        file.writeBytes(p.data)
        return FileProvider.getUriForFile(ctx, "${ctx.packageName}.clipfiles", file)
    }
}
