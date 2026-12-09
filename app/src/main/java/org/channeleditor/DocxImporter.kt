package org.channeleditor

import android.content.Context
import android.net.Uri
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

object DocxImporter {
    private const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private data class InlinePhoto(val position: Int, val relationship: String)
    private data class Paragraph(
        val text: String,
        val styles: List<StyleEntity>,
        val photos: List<InlinePhoto>,
    )

    fun read(c: Context, uri: Uri): List<ImportDraft> {
        val doc = Saf.metadata(c, uri)
        val bytes = Saf.read(c, uri)
        val fileHash = sha256(bytes)
        val file = File(c.cacheDir, "import-$fileHash.docx")
        file.writeBytes(bytes)
        try {
            ZipFile(file).use { zip ->
                val relationships = parseRelationships(zip)
                val paragraphs = parseDocument(zip, relationships)
                val blocks = mutableListOf<ContentBlock>()
                val photos = mutableMapOf<String, ByteArray>()
                val drafts = mutableListOf<ImportDraft>()
                var day = DateParser.fileDay(doc.name, doc.lastModified)
                var segment = 0

                fun flush() {
                    if (blocks.none { it.type == "photo" || it.text.isNotBlank() }) return
                    val key = "docx:${sha256(fileHash + ":$day:$segment")}"
                    val createdAt = doc.lastModified.takeIf { it > 0 }
                        ?.let { java.time.Instant.ofEpochMilli(it).toString() }
                    drafts += ImportDraft(day, blocks.toList(), photos.toMap(), key, createdAt)
                    segment++
                    blocks.clear()
                    photos.clear()
                }

                var remaining = 32 * 1024 * 1024
                paragraphs.forEach { paragraph ->
                    val heading = DateParser.heading(paragraph.text)
                    if (heading != null && paragraph.photos.isEmpty()) {
                        flush()
                        day = heading
                        return@forEach
                    }
                    paragraphBlocks(paragraph, zip, blocks, photos, { input ->
                        Saf.limited(input, minOf(remaining, 12 * 1024 * 1024)).also { remaining -= it.size }
                    })
                }
                flush()
                return drafts
            }
        } finally {
            file.delete()
        }
    }

    private fun parseRelationships(zip: ZipFile): Map<String, String> {
        val entry = zip.getEntry("word/_rels/document.xml.rels")
            ?: throw IllegalArgumentException("В DOCX нет связей документа")
        val result = mutableMapOf<String, String>()
        val parser = parser()
        val xml = zip.getInputStream(entry).use { Saf.limited(it, 8 * 1024 * 1024) }
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(xml.inputStream(), "UTF-8")
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                var target = parser.getAttributeValue(null, "Target") ?: ""
                if (target.isNotEmpty()) {
                    target = target.replace('\\', '/').removePrefix("/")
                    if (!target.startsWith("word/")) target = "word/$target"
                    while (target.contains("../")) target = target.replace("../", "")
                    result[id] = target
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun parseDocument(zip: ZipFile, relationships: Map<String, String>): List<Paragraph> {
        val entry = zip.getEntry("word/document.xml")
            ?: throw IllegalArgumentException("Это не DOCX: отсутствует word/document.xml")
        val result = mutableListOf<Paragraph>()
        val parser = parser()
        val xml = zip.getInputStream(entry).use { Saf.limited(it, 8 * 1024 * 1024) }
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(xml.inputStream(), "UTF-8")
        val text = StringBuilder()
        val styles = mutableListOf<StyleEntity>()
        val photos = mutableListOf<InlinePhoto>()
        var inRun = false
        var inText = false
        var runStart = 0
        var runFlags = 0
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "p" -> {
                        text.clear(); styles.clear(); photos.clear()
                    }
                    "r" -> {
                        inRun = true; runStart = text.length; runFlags = 0
                    }
                    "t" -> inText = true
                    "tab" -> text.append('\t')
                    "br", "cr" -> text.append('\n')
                    "b" -> if (inRun) runFlags = runFlags or BOLD
                    "i" -> if (inRun) runFlags = runFlags or ITALIC
                    "strike" -> if (inRun) runFlags = runFlags or STRIKE
                    "u" -> if (inRun) runFlags = runFlags or UNDERLINE
                    "blip" -> {
                        val id = parser.getAttributeValue(R, "embed")
                        if (id in relationships) photos += InlinePhoto(text.length, relationships.getValue(id))
                    }
                    "imagedata" -> {
                        val id = parser.getAttributeValue(R, "id")
                        if (id in relationships) photos += InlinePhoto(text.length, relationships.getValue(id))
                    }
                }
                XmlPullParser.TEXT -> if (inText) text.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "t" -> inText = false
                    "r" -> {
                        if (runFlags != 0 && runStart < text.length) {
                            styleNames(runFlags).forEach { styles += StyleEntity(it, runStart, text.length) }
                        }
                        inRun = false
                    }
                    "p" -> result += Paragraph(text.toString(), styles.toList(), photos.toList())
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun paragraphBlocks(
        paragraph: Paragraph,
        zip: ZipFile,
        blocks: MutableList<ContentBlock>,
        photos: MutableMap<String, ByteArray>,
        readPhoto: (java.io.InputStream) -> ByteArray,
    ) {
        var cursor = 0
        paragraph.photos.sortedBy { it.position }.forEach { inline ->
            val position = inline.position.coerceIn(0, paragraph.text.length)
            addText(paragraph, cursor, position, blocks)
            val entry = zip.getEntry(inline.relationship)
            if (entry != null) {
                val name = "${UUID.randomUUID()}.jpg"
                zip.getInputStream(entry).use { photos[name] = readPhoto(it) }
                blocks += ContentBlock("photo", name = name, width = 1, height = 1)
            }
            cursor = position
        }
        addText(paragraph, cursor, paragraph.text.length, blocks)
    }

    private fun addText(paragraph: Paragraph, start: Int, end: Int, blocks: MutableList<ContentBlock>) {
        if (start >= end) return
        val value = paragraph.text.substring(start, end)
        if (value.isBlank()) return
        val styles = paragraph.styles.mapNotNull { style ->
            val from = maxOf(start, style.start)
            val to = minOf(end, style.end)
            if (from < to) StyleEntity(style.type, from - start, to - start) else null
        }
        blocks += ContentBlock("text", value + "\n", styles)
    }

    private fun parser(): XmlPullParser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()

    private fun styleNames(flags: Int): List<String> = buildList {
        if (flags and BOLD != 0) add("bold")
        if (flags and ITALIC != 0) add("italic")
        if (flags and STRIKE != 0) add("strike")
        if (flags and UNDERLINE != 0) add("underline")
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256(value: String): String = sha256(value.toByteArray())

    private const val BOLD = 1
    private const val ITALIC = 2
    private const val STRIKE = 4
    private const val UNDERLINE = 8
}
