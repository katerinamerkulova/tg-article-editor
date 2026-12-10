package org.channeleditor

import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream

/** Метаданные UTF-8 и JPEG в порядке статьи. Перед каждым блоком длина в байтах, big endian. */
internal class BotArticle(blocks: List<ContentBlock>, photo: (String) -> File) {
    private val files = blocks.filter { it.type == "photo" }.map { photo(it.name) }
    private val meta = EntryJson.content(blocks.map { it.copy(name = "") }).toString().toByteArray()
    val size = 4L + meta.size + files.sumOf { 4L + it.length() }

    init {
        require(blocks.isNotEmpty() && blocks.size <= 500) { "Разделите статью на части." }
        require(files.size <= 50 && files.all { it.isFile && it.length() in 1..10_000_000L }) {
            "Проверьте фото. Допускается до 50 изображений по 10 МБ."
        }
        require(meta.size <= 512 * 1024 && blocks.sumOf { it.text.codePointCount(0, it.text.length) } <= 32768) {
            "Сократите текст или разделите статью на части."
        }
    }

    fun write(stream: OutputStream) {
        val out = DataOutputStream(stream)
        out.writeInt(meta.size)
        out.write(meta)
        files.forEach { file ->
            val length = file.length()
            out.writeInt(length.toInt())
            check(file.inputStream().use { it.copyTo(out) } == length)
        }
        out.flush()
    }
}
