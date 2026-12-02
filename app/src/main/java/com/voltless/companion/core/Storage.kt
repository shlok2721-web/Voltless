package com.voltless.companion.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.OutputStream

/** Destination for an incoming file. No broad storage permission: SAF tree if chosen, else Downloads/Voltless via MediaStore. */
class IncomingFile(private val ctx: Context, val uri: Uri, val out: OutputStream, private val pendingMediaStore: Boolean) {
    fun commit() {
        out.close()
        if (pendingMediaStore) {
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
    }

    fun discard() {
        runCatching { out.close() }
        runCatching {
            if (pendingMediaStore) ctx.contentResolver.delete(uri, null, null)
            else DocumentsContract.deleteDocument(ctx.contentResolver, uri)
        }
    }
}

object Storage {
    private fun mime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun create(ctx: Context, treeUri: String?, name: String): IncomingFile {
        val resolver = ctx.contentResolver
        if (treeUri != null) {
            val tree = Uri.parse(treeUri)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val doc = try { DocumentsContract.createDocument(resolver, parent, mime(name), name) } catch (e: Exception) { null }
            if (doc != null) {
                val out = resolver.openOutputStream(doc, "w") ?: throw IOException("Cannot open the chosen save folder")
                return IncomingFile(ctx, doc, out, false)
            }
            // Folder permission lost or folder removed: fall through to the default location.
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Voltless")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Cannot create a file in Downloads")
        val out = resolver.openOutputStream(uri, "w") ?: throw IOException("Cannot open the new file")
        return IncomingFile(ctx, uri, out, true)
    }
}
