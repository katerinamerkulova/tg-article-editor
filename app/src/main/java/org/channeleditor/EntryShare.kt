package org.channeleditor

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Prepares a draft for the Android Sharesheet, never sends it. */
internal object EntryShare {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val safePhoto = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.jpg", RegexOption.IGNORE_CASE)

    fun text(blocks: List<ContentBlock>): String =
        blocks.asSequence().filter { it.type == "text" }.map { it.text }
            .filter { it.isNotBlank() }.joinToString("\n\n")

    fun prepare(context: Context, text: String, names: List<String>, callback: (Result<Intent>) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                val created = mutableListOf<File>()
                try {
                    val photos = if (names.isEmpty()) emptyList() else {
                        val dir = EntryShareProvider.directory(app).apply { mkdirs() }
                        val old = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                        dir.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
                        val copied = mutableMapOf<String, Uri>()
                        names.map { name -> copied.getOrPut(name) {
                            require(safePhoto.matches(name)) { "Некорректное имя фото" }
                            // The editor already uploads new photos before they can be shared.
                            val pending = File(File(app.cacheDir, "uploads"), name)
                            val source = if (pending.isFile && pending.length() > 0) pending
                                else PhotoStore.fileSync(app, name)
                            val target = File(dir, "${UUID.randomUUID()}.jpg")
                            created += target
                            source.copyTo(target)
                            EntryShareProvider.uri(app, target.name)
                        } }
                    }
                    payload(text, photos)
                } catch (e: Exception) {
                    created.forEach { it.delete() }
                    throw e
                }
            }
            main.post { callback(result) }
        }
    }

    fun payload(text: String, photos: List<Uri>): Intent {
        require(text.isNotBlank() || photos.isNotEmpty())
        return Intent(if (photos.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
            type = if (photos.isEmpty()) "text/plain" else "image/jpeg"
            if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
            if (photos.isNotEmpty()) {
                if (photos.size == 1) putExtra(Intent.EXTRA_STREAM, photos.first())
                else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(photos))
                clipData = ClipData("Фото записи", arrayOf("image/jpeg"), ClipData.Item(photos.first())).apply {
                    photos.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }
}
