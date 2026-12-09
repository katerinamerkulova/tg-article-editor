package org.channeleditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.roundToInt

object PhotoCompressor {
    private const val MAX_SIDE = 2048
    private const val TARGET_BYTES = 1500 * 1024
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    data class CompressedPhoto(val file: File, val width: Int, val height: Int)

    fun compressAsync(c: Context, uri: Uri, cb: (Result<CompressedPhoto>) -> Unit) {
        val app = c.applicationContext
        io.execute {
            val result = runCatching { compress(app, uri) }
            main.post { cb(result) }
        }
    }

    fun cropAsync(c: Context, name: String, selection: RectF, cb: (Result<CompressedPhoto>) -> Unit) {
        val app = c.applicationContext
        io.execute {
            val result = runCatching {
                val source = PhotoStore.fileSync(app, name)
                val decoded = BitmapFactory.decodeFile(source.absolutePath)
                    ?: throw IllegalArgumentException("Не удалось открыть оригинал фото")
                val cropped = try {
                    // Stored diary JPEGs have already been oriented by the compressor.
                    val left = (selection.left * decoded.width).roundToInt().coerceIn(0, decoded.width - 1)
                    val top = (selection.top * decoded.height).roundToInt().coerceIn(0, decoded.height - 1)
                    val right = (selection.right * decoded.width).roundToInt().coerceIn(left + 1, decoded.width)
                    val bottom = (selection.bottom * decoded.height).roundToInt().coerceIn(top + 1, decoded.height)
                    Bitmap.createBitmap(decoded, left, top, right - left, bottom - top)
                } catch (error: Exception) {
                    decoded.recycle()
                    throw error
                }
                if (cropped !== decoded) decoded.recycle()
                compressDecoded(app, cropped, ExifInterface.ORIENTATION_NORMAL)
            }
            main.post { cb(result) }
        }
    }

    private fun compress(c: Context, uri: Uri): CompressedPhoto {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsInput = c.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Не удалось открыть фото")
        boundsInput.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Неподдерживаемое фото")
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IllegalArgumentException("Не удалось прочитать фото")
        val orientation = c.contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        return compressDecoded(c, decoded, orientation)
    }

    fun compressBytesSync(c: Context, bytes: ByteArray): CompressedPhoto {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Неподдерживаемое фото")
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IllegalArgumentException("Не удалось прочитать фото")
        val orientation = ByteArrayInputStream(bytes).use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
        return compressDecoded(c, decoded, orientation)
    }

    private fun compressDecoded(c: Context, decoded: Bitmap, orientation: Int): CompressedPhoto {
        var bitmap = rotate(decoded, orientation)
        if (bitmap != decoded) decoded.recycle()
        val scale = minOf(MAX_SIDE.toFloat() / bitmap.width, MAX_SIDE.toFloat() / bitmap.height, 1f)
        if (scale < 1f) {
            val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
            bitmap.recycle()
            bitmap = scaled
        }
        val flattened = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(flattened).apply {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, 0f, 0f, null)
        }
        bitmap.recycle()
        bitmap = flattened

        var bytes = compressJpeg(bitmap)
        var attempts = 0
        while (bytes.size > TARGET_BYTES && attempts++ < 3) {
            val smaller = Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * 0.8f).toInt(), (bitmap.height * 0.8f).toInt(), true,
            )
            bitmap.recycle()
            bitmap = smaller
            bytes = compressJpeg(bitmap)
        }
        val dir = File(c.cacheDir, "uploads").apply { mkdirs() }
        val file = File(dir, "${UUID.randomUUID()}.jpg")
        file.writeBytes(bytes)
        val result = CompressedPhoto(file, bitmap.width, bitmap.height)
        bitmap.recycle()
        return result
    }

    private fun compressJpeg(bitmap: Bitmap): ByteArray {
        var quality = 88
        var bytes: ByteArray
        do {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            bytes = out.toByteArray()
            quality -= 5
        } while (bytes.size > TARGET_BYTES && quality >= 65)
        return bytes
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= MAX_SIDE) sample *= 2
        return sample
    }

    private fun rotate(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return source
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }
}
