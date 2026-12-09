package org.channeleditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors

object PhotoStore {
    private val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun file(c: Context, name: String, cb: (Result<File>) -> Unit) {
        val app = c.applicationContext
        io.execute {
            val result = runCatching { fileSync(app, name) }
            main.post { cb(result) }
        }
    }

    private val filename = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.jpg", RegexOption.IGNORE_CASE)

    internal fun checkName(name: String): String = name.also {
        require(filename.matches(it)) { "Некорректное имя фото" }
    }

    private fun localFile(c: Context, name: String): File =
        File(File(c.applicationContext.filesDir, "diary-photos"), checkName(name))

    private fun validJpeg(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        if (!file.inputStream().use { it.read() == 0xff && it.read() == 0xd8 }) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth <= 4096 && bounds.outHeight <= 4096
    }

    fun fileSync(c: Context, name: String): File =
        localFile(c, name).takeIf { it.isFile && it.length() > 0 }
            ?: throw Api.ApiError("Фото недоступно на этом телефоне")

    internal fun removeUnlinked(c: Context, name: String) {
        cache.remove(name)
        localFile(c, name).delete()
    }

    internal fun legacyCached(c: Context, name: String): File? =
        File(File(c.applicationContext.cacheDir, "photos"), checkName(name))
            .takeIf { validJpeg(it) }

    internal fun persist(c: Context, source: File): File =
        source.inputStream().use { persist(c, source.name, it) }

    @Synchronized
    internal fun persist(c: Context, name: String, input: java.io.InputStream): File {
        val target = localFile(c, name)
        if (!target.parentFile!!.isDirectory && !target.parentFile!!.mkdirs()) {
            throw Api.ApiError("Не удалось создать папку для фотографий")
        }
        check(!target.exists()) { "Фото с таким именем уже сохранено" }
        val tmp = File.createTempFile("photo-", ".part", target.parentFile)
        try {
            java.io.FileOutputStream(tmp).use { output ->
                val buffer = ByteArray(8192)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 12 * 1024 * 1024L) { "Файл фото слишком большой" }
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            require(validJpeg(tmp)) { "Не удалось открыть JPEG" }
            if (!tmp.renameTo(target)) throw Api.ApiError("Не удалось сохранить фото на телефоне")
            return target
        } finally {
            tmp.delete()
        }
    }

    fun decodeLocal(file: File, cb: (Result<Bitmap>) -> Unit) {
        io.execute {
            val result = runCatching {
                BitmapFactory.decodeFile(file.absolutePath)
                    ?: throw IllegalArgumentException("Не удалось прочитать кадрированное фото")
            }
            main.post { cb(result) }
        }
    }

    fun bitmap(c: Context, name: String, requestWidth: Int = 1400, cb: (Result<Bitmap>) -> Unit) {
        cache.get(name)?.let { cb(Result.success(it)); return }
        file(c, name) { result ->
            result.onFailure { cb(Result.failure(it)) }
            result.onSuccess { photo ->
                io.execute {
                    val decoded = runCatching {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(photo.absolutePath, bounds)
                        val options = BitmapFactory.Options()
                        var sample = 1
                        while (bounds.outWidth / (sample * 2) >= requestWidth) sample *= 2
                        options.inSampleSize = sample
                        BitmapFactory.decodeFile(photo.absolutePath, options)
                            ?: throw IllegalArgumentException("Не удалось открыть фото")
                    }
                    decoded.onSuccess { cache.put(name, it) }
                    main.post { cb(decoded) }
                }
            }
        }
    }

    fun into(c: Context, name: String, view: ImageView) {
        view.tag = name
        view.setImageDrawable(null)
        bitmap(c, name, if (view.width > 0) view.width else 1080) { result ->
            if (view.tag != name) return@bitmap
            result.onSuccess { view.setImageBitmap(it) }
            result.onFailure { view.contentDescription = "Фото не загрузилось" }
        }
    }
}
