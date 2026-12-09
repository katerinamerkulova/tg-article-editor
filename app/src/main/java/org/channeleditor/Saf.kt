package org.channeleditor

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns

object Saf {
    data class Doc(val uri: Uri, val name: String, val mime: String, val lastModified: Long)

    fun metadata(c: Context, uri: Uri): Doc {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        c.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                return Doc(
                    uri = uri,
                    name = cursor.getString(0) ?: "document",
                    mime = cursor.getString(1) ?: "",
                    lastModified = if (cursor.isNull(2)) 0 else cursor.getLong(2),
                )
            }
        }
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) return Doc(uri, cursor.getString(0) ?: "document", "", 0)
        }
        return Doc(uri, uri.lastPathSegment?.substringAfterLast('/') ?: "document", "", 0)
    }

    fun limited(input: java.io.InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            require(n <= limit - out.size()) { "Файл слишком большой для импорта. Разделите его на части." }
            out.write(buffer, 0, n)
        }
    }

    fun read(c: Context, uri: Uri): ByteArray = c.contentResolver.openInputStream(uri)?.use { limited(it, 32 * 1024 * 1024) }
        ?: throw IllegalArgumentException("Не удалось открыть $uri")

    fun treeFiles(c: Context, tree: Uri): Map<String, Doc> {
        val result = mutableMapOf<String, Doc>()
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val pending = mutableListOf("" to root)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        while (pending.isNotEmpty()) {
            val (base, directory) = pending.removeAt(pending.lastIndex)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getDocumentId(directory),
            )
            c.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: ""
                    val modified = if (cursor.isNull(3)) 0 else cursor.getLong(3)
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val path = if (base.isEmpty()) name else "$base/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) pending += path to uri
                    else result[path] = Doc(uri, name, mime, modified)
                }
            }
        }
        return result
    }
}
