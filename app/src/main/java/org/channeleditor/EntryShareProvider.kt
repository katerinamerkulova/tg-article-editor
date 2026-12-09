package org.channeleditor

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Read-only URI grants for individual temporary JPEG copies; not exported. */
class EntryShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun sharedFile(uri: Uri): File {
        val c = context ?: throw FileNotFoundException()
        val key = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        if (uri.scheme != "content" || uri.authority != authority(c) || !keyFormat.matches(key)) {
            throw FileNotFoundException()
        }
        val dir = directory(c).canonicalFile
        return File(dir, key).canonicalFile.takeIf { it.parentFile == dir && it.isFile }
            ?: throw FileNotFoundException()
    }

    override fun getType(uri: Uri): String? =
        try { sharedFile(uri); "image/jpeg" } catch (_: FileNotFoundException) { null }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Только чтение")
        return ParcelFileDescriptor.open(sharedFile(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = sharedFile(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> file.name
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                }
            })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    companion object {
        private val keyFormat = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.jpg")
        private fun authority(c: Context): String = "${c.packageName}.entryshare"
        internal fun directory(c: Context) = File(c.cacheDir, "entry-share")
        internal fun uri(c: Context, name: String): Uri =
            Uri.Builder().scheme("content").authority(authority(c)).appendPath(name).build()
    }
}
