package org.channeleditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.StaticLayout
import android.text.TextPaint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

object ExportManager {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun pdf(c: Context, destination: Uri, cb: (Result<String>) -> Unit) {
        val app = c.applicationContext
        io.execute {
            val result = runCatching {
                val entries = allEntries(app)
                PdfWriter(app).write(entries, destination)
                "PDF готов: записей ${entries.size}"
            }
            main.post { cb(result) }
        }
    }

    fun txt(c: Context, tree: Uri, cb: (Result<String>) -> Unit) {
        val app = c.applicationContext
        io.execute {
            val result = runCatching {
                val entries = allEntries(app)
                val resolver = app.contentResolver
                val rootTree = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree),
                )
                val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
                val rootName = "articles-export-$stamp"
                val root = createDocument(resolver, rootTree, DocumentsContract.Document.MIME_TYPE_DIR, rootName)
                entries.groupBy { it.day }.forEach { (day, dayEntries) ->
                    dayEntries.sortedWith(compareBy<DiaryEntry> { it.createdAt }.thenBy { it.id })
                        .forEachIndexed { index, entry ->
                            val number = String.format(Locale.US, "%02d", index + 1)
                            val folderName = "${day}_$number"
                            val folder = createDocument(
                                resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, folderName,
                            )
                            writeTxtEntry(app, folder, entry)
                        }
                }
                "Экспортировано записей: ${entries.size}. Папка: $rootName"
            }
            main.post { cb(result) }
        }
    }

    private fun allEntries(c: Context): List<DiaryEntry> {
        val result = mutableListOf<DiaryEntry>()
        var before = ""
        do {
            val page = Api.listEntriesSync(c, before)
            result += page.entries
            before = page.nextBefore
        } while (before.isNotEmpty())
        return result
    }

    private fun writeTxtEntry(c: Context, folder: Uri, entry: DiaryEntry) {
        val resolver = c.contentResolver
        val text = StringBuilder("${dayFull(entry.day)} ${entryTime(entry.createdAt)}\n\n")
        var photoIndex = 0
        entry.blocks.forEach { block ->
            if (block.type == "text") {
                text.append(block.text)
            } else {
                photoIndex++
                val photoName = String.format(Locale.US, "%02d.jpg", photoIndex)
                if (text.lastOrNull() != '\n') text.append('\n')
                text.append("[Фото: $photoName]\n")
                val photo = createDocument(resolver, folder, "image/jpeg", photoName)
                resolver.openOutputStream(photo, "w")?.use {
                    it.write(Api.downloadPhotoSync(c, block.name))
                } ?: throw IllegalStateException("Не удалось записать $photoName")
            }
            if (text.lastOrNull() != '\n') text.append('\n')
            text.append('\n')
        }
        val txt = createDocument(resolver, folder, "text/plain", "entry.txt")
        resolver.openOutputStream(txt, "w")?.use { it.write(text.toString().toByteArray()) }
            ?: throw IllegalStateException("Не удалось записать entry.txt")
    }

    private fun createDocument(resolver: android.content.ContentResolver, parent: Uri, mime: String, name: String): Uri =
        DocumentsContract.createDocument(resolver, parent, mime, name)
            ?: throw IllegalStateException("Не удалось создать $name")

    private class PdfWriter(private val context: Context) {
        private val document = PdfDocument()
        private val width = 1240
        private val height = 1754
        private val margin = 72
        private val contentWidth = width - margin * 2
        private val contentBottom = height - margin - 30
        private var page: PdfDocument.Page? = null
        private var pageNumber = 0
        private var y = margin

        private val titlePaint = textPaint(52f, Typeface.BOLD)
        private val dayPaint = textPaint(35f, Typeface.BOLD)
        private val bodyPaint = textPaint(31f, Typeface.NORMAL)
        private val mutedPaint = textPaint(24f, Typeface.NORMAL).apply { color = 0xFF7D8B99.toInt() }

        fun write(entries: List<DiaryEntry>, destination: Uri) {
            try {
                startPage()
                drawText("Редактор для ТГ", titlePaint, 24)
                drawText("Экспорт ${SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date())}", mutedPaint, 34)
                var previousDay = ""
                entries.forEach { entry ->
                    if (entry.day != previousDay) {
                        if (previousDay.isNotEmpty()) y += 24
                        drawText(dayFull(entry.day), dayPaint, 26)
                        previousDay = entry.day
                    }
                    entry.blocks.forEach { block ->
                        if (block.type == "text") {
                            drawText(ContentMapper.text(block), bodyPaint, 18)
                        } else {
                            drawPhoto(block)
                        }
                    }
                    drawText(entryTime(entry.createdAt), mutedPaint, 16)
                    ensureSpace(18)
                    page?.canvas?.drawLine(margin.toFloat(), y.toFloat(), (width - margin).toFloat(), y.toFloat(), mutedPaint)
                    y += 30
                }
                finishPage()
                context.contentResolver.openOutputStream(destination, "w")?.use { document.writeTo(it) }
                    ?: throw IllegalStateException("Не удалось открыть PDF для записи")
            } finally {
                page?.let { document.finishPage(it) }
                page = null
                document.close()
            }
        }

        private fun drawText(text: CharSequence, paint: TextPaint, spacing: Int) {
            if (text.isEmpty()) return
            var start = 0
            while (start < text.length) {
                val layout = StaticLayout.Builder.obtain(text, start, text.length, paint, contentWidth)
                    .setIncludePad(false)
                    .build()
                var lines = 0
                while (lines < layout.lineCount && layout.getLineBottom(lines) <= contentBottom - y) lines++
                if (lines == 0) {
                    startPage()
                    continue
                }
                val blockHeight = layout.getLineBottom(lines - 1)
                val canvas = page?.canvas ?: throw IllegalStateException("Нет страницы PDF")
                canvas.save()
                canvas.clipRect(margin, y, margin + contentWidth, y + blockHeight)
                canvas.translate(margin.toFloat(), y.toFloat())
                layout.draw(canvas)
                canvas.restore()
                y += blockHeight + spacing
                val next = layout.getLineEnd(lines - 1)
                if (next <= start) throw IllegalStateException("Не удалось разбить текст на страницы")
                start = next
            }
        }

        private fun drawPhoto(block: ContentBlock) {
            val bytes = Api.downloadPhotoSync(context, block.name)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalStateException("Не удалось открыть фото для PDF")
            var scale = minOf(
                contentWidth.toFloat() / bitmap.width,
                (contentBottom - margin - 20).toFloat() / bitmap.height,
            )
            var photoHeight = (bitmap.height * scale).toInt()
            if (y + photoHeight > contentBottom && y > margin) {
                startPage()
            }
            scale = minOf(contentWidth.toFloat() / bitmap.width, (contentBottom - y - 20).toFloat() / bitmap.height)
            photoHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
            val photoWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val canvas = page?.canvas ?: throw IllegalStateException("Нет страницы PDF")
            canvas.drawBitmap(bitmap, null, RectF(margin.toFloat(), y.toFloat(), (margin + photoWidth).toFloat(), (y + photoHeight).toFloat()), null)
            bitmap.recycle()
            y += photoHeight + 20
        }

        private fun ensureSpace(required: Int) {
            if (y + required > contentBottom) startPage()
        }

        private fun startPage() {
            finishPage()
            pageNumber++
            val info = PdfDocument.PageInfo.Builder(width, height, pageNumber).create()
            page = document.startPage(info)
            y = margin
        }

        private fun finishPage() {
            page?.let {
                it.canvas.drawText(
                    pageNumber.toString(), (width - margin - 20).toFloat(), (height - 34).toFloat(), mutedPaint,
                )
                document.finishPage(it)
            }
            page = null
        }

        private fun textPaint(size: Float, style: Int): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            color = 0xFF17212B.toInt()
            typeface = Typeface.create(Typeface.DEFAULT, style)
        }
    }
}
