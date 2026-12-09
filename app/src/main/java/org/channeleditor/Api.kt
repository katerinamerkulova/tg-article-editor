package org.channeleditor

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors

/** Local entry and photo operations. */
object Api {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    class ApiError(message: String) : Exception(message)

    fun listEntriesSync(c: Context, before: String = "") = LocalDiaryStore.get(c).page(before)
    fun downloadPhotoSync(c: Context, name: String): ByteArray = PhotoStore.fileSync(c, name).readBytes()
    fun importExistsSync(c: Context, sourceKey: String) = LocalDiaryStore.get(c).wasImported(sourceKey)
    fun uploadPhotoSync(c: Context, file: File) { PhotoStore.persist(c, file) }

    fun importEntrySync(c: Context, day: String, blocks: List<ContentBlock>, sourceKey: String, createdAt: String?): Boolean =
        LocalDiaryStore.get(c).import(day, blocks, sourceKey, createdAt)

    fun searchEntries(c: Context, query: String, cb: (Result<EntriesPage>) -> Unit) =
        execute(cb) { LocalDiaryStore.get(c).search(query) }

    fun listEntries(c: Context, before: String = "", cb: (Result<EntriesPage>) -> Unit) =
        execute(cb) { listEntriesSync(c, before) }

    fun getEntry(c: Context, id: Long, cb: (Result<DiaryEntry>) -> Unit) =
        execute(cb) { LocalDiaryStore.get(c).get(id) }

    fun saveEntry(c: Context, id: Long, day: String, blocks: List<ContentBlock>, cb: (Result<DiaryEntry>) -> Unit) =
        execute(cb) { LocalDiaryStore.get(c).save(id, day, blocks) }

    fun releasePhotos(c: Context, names: Set<String>) {
        val app = c.applicationContext
        io.execute { LocalDiaryStore.get(app).release(names) }
    }

    fun deleteEntry(c: Context, id: Long, cb: (Result<Boolean>) -> Unit) =
        execute(cb) {
            if (!LocalDiaryStore.get(c).delete(id)) throw ApiError("Запись не найдена")
            true
        }

    fun uploadPhoto(c: Context, file: File, cb: (Result<Boolean>) -> Unit) =
        execute(cb) { uploadPhotoSync(c, file); true }

    private fun <T> execute(cb: (Result<T>) -> Unit, work: () -> T) {
        io.execute {
            val result = runCatching { work() }
            main.post { cb(result) }
        }
    }
}
