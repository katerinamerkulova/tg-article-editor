package org.channeleditor

import android.graphics.Typeface
import android.text.style.*
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import org.json.JSONArray
import org.json.JSONObject

data class StyleEntity(val type: String, val start: Int, val end: Int)

data class ContentBlock(
    val type: String,
    val text: String = "",
    val styles: List<StyleEntity> = emptyList(),
    val name: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val heading: Boolean = false,
)

data class DiaryEntry(
    val id: Long,
    val day: String,
    val blocks: List<ContentBlock>,
    val createdAt: String,
    val updatedAt: String,
)

data class EntriesPage(val entries: List<DiaryEntry>, val nextBefore: String)

object EntryJson {
    fun entry(json: JSONObject): DiaryEntry {
        val content = json.getJSONObject("content")
        val blocks = mutableListOf<ContentBlock>()
        val array = content.getJSONArray("blocks")
        for (i in 0 until array.length()) {
            val block = array.getJSONObject(i)
            if (block.optString("type") == "photo") {
                blocks += ContentBlock(
                    type = "photo",
                    name = block.getString("name"),
                    width = block.getInt("width"),
                    height = block.getInt("height"),
                )
            } else {
                val styles = mutableListOf<StyleEntity>()
                val styleArray = block.optJSONArray("styles") ?: JSONArray()
                for (j in 0 until styleArray.length()) {
                    val style = styleArray.getJSONObject(j)
                    styles += StyleEntity(style.getString("type"), style.getInt("start"), style.getInt("end"))
                }
                blocks += ContentBlock("text", block.getString("text"), styles, heading = block.optBoolean("heading"))
            }
        }
        return DiaryEntry(
            id = json.getLong("id"),
            day = json.getString("day"),
            blocks = blocks,
            createdAt = json.optString("created_at"),
            updatedAt = json.optString("updated_at"),
        )
    }

    fun page(json: JSONObject): EntriesPage {
        val array = json.getJSONArray("entries")
        return EntriesPage(
            entries = (0 until array.length()).map { entry(array.getJSONObject(it)) },
            nextBefore = json.optString("next_before"),
        )
    }

    fun content(blocks: List<ContentBlock>): JSONObject {
        val array = JSONArray()
        blocks.forEach { block ->
            val item = JSONObject().put("type", block.type)
            if (block.type == "photo") {
                item.put("name", block.name).put("width", block.width).put("height", block.height)
            } else {
                item.put("text", block.text)
                if (block.heading) item.put("heading", true)
                val styles = JSONArray()
                block.styles.forEach {
                    styles.put(JSONObject().put("type", it.type).put("start", it.start).put("end", it.end))
                }
                item.put("styles", styles)
            }
            array.put(item)
        }
        return JSONObject().put("version", 1).put("blocks", array)
    }

    fun saveBody(day: String, blocks: List<ContentBlock>, sourceKey: String? = null, createdAt: String? = null): ByteArray =
        JSONObject().put("day", day).put("content", content(blocks))
            .apply {
                if (sourceKey != null) put("source_key", sourceKey)
                if (createdAt != null) put("created_at", createdAt)
            }
            .toString().toByteArray()
}

object ContentMapper {
    fun safeLink(url: String): Boolean = runCatching {
        val uri = java.net.URI(url)
        uri.scheme?.lowercase() in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null
    }.getOrDefault(false)

    fun setLink(text: Editable, start: Int, end: Int, url: String) {
        require(url.isEmpty() || safeLink(url))
        text.getSpans(start, end, URLSpan::class.java).forEach {
            val a = text.getSpanStart(it)
            val b = text.getSpanEnd(it)
            text.removeSpan(it)
            if (a < start) text.setSpan(URLSpan(it.url), a, start, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (end < b) text.setSpan(URLSpan(it.url), end, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (url.isNotEmpty()) text.setSpan(URLSpan(url), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    val TYPES = listOf("subheading", "quote", "bold", "italic", "mono", "strike", "underline")

    fun text(block: ContentBlock): SpannableStringBuilder {
        val result = SpannableStringBuilder(block.text)
        block.styles.forEach { entity ->
            if (entity.type !in TYPES && !(entity.type.startsWith("url:") && safeLink(entity.type.drop(4)))) return@forEach
            if (entity.start < 0 || entity.end > result.length || entity.start >= entity.end) return@forEach
            result.setSpan(if (entity.type.startsWith("url:")) URLSpan(entity.type.drop(4)) else newSpan(entity.type), entity.start, entity.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return result
    }

    fun fromText(text: Spanned): ContentBlock? {
        val value = text.toString()
        if (value.isBlank()) return null
        val styles = mutableListOf<StyleEntity>()
        TYPES.forEach { type ->
            spans(text, type).forEach { span ->
                val start = text.getSpanStart(span)
                val end = text.getSpanEnd(span)
                if (start >= 0 && start < end) styles += StyleEntity(type, start, end)
            }
        }
        text.getSpans(0, text.length, URLSpan::class.java).filter { safeLink(it.url) }.forEach {
            styles += StyleEntity("url:" + it.url, text.getSpanStart(it), text.getSpanEnd(it))
        }
        return ContentBlock("text", value, styles)
    }

    fun toggleStyle(text: Editable, start: Int, end: Int, type: String) {
        if (start < 0 || end > text.length || start >= end || type !in TYPES) return
        if (covered(text, start, end, type)) removeStyle(text, start, end, type)
        else text.setSpan(newSpan(type), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun covered(text: Editable, start: Int, end: Int, type: String): Boolean {
        val spans = spans(text, type)
        var covered = start
        var advanced = true
        while (advanced && covered < end) {
            advanced = false
            spans.forEach { span ->
                val spanStart = text.getSpanStart(span)
                val spanEnd = text.getSpanEnd(span)
                if (spanStart <= covered && spanEnd > covered) {
                    covered = spanEnd
                    advanced = true
                }
            }
        }
        return covered >= end
    }

    fun clearStyle(text: Editable, start: Int, end: Int, type: String) = removeStyle(text, start, end, type)

    private fun removeStyle(text: Editable, start: Int, end: Int, type: String) {
        spans(text, type).forEach { span ->
            val spanStart = text.getSpanStart(span)
            val spanEnd = text.getSpanEnd(span)
            if (spanEnd <= start || spanStart >= end) return@forEach
            text.removeSpan(span)
            if (spanStart < start) text.setSpan(span, spanStart, start, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (spanEnd > end) text.setSpan(span, end, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun spans(text: Spanned, type: String): Array<out Any> = when (type) {
        "subheading" -> text.getSpans(0, text.length, RelativeSizeSpan::class.java)
        "quote" -> text.getSpans(0, text.length, QuoteSpan::class.java)
        "bold" -> text.getSpans(0, text.length, StyleSpan::class.java).filter { it.style == Typeface.BOLD }.toTypedArray()
        "italic" -> text.getSpans(0, text.length, StyleSpan::class.java).filter { it.style == Typeface.ITALIC }.toTypedArray()
        "mono" -> text.getSpans(0, text.length, TypefaceSpan::class.java).filter { it.typeface == Typeface.MONOSPACE }.toTypedArray()
        "strike" -> text.getSpans(0, text.length, StrikethroughSpan::class.java)
        else -> text.getSpans(0, text.length, UnderlineSpan::class.java)
    }

    private fun newSpan(type: String): Any = when (type) {
        "subheading" -> RelativeSizeSpan(1.35f)
        "quote" -> QuoteSpan(0xff087969.toInt())
        "bold" -> StyleSpan(Typeface.BOLD)
        "italic" -> StyleSpan(Typeface.ITALIC)
        "mono" -> TypefaceSpan("monospace")
        "strike" -> StrikethroughSpan()
        else -> UnderlineSpan()
    }
}
