package org.channeleditor

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun td(type: String, vararg fields: Pair<String, Any>): JSONObject =
    JSONObject().put("@type", type).apply { fields.forEach { (key, value) -> put(key, value) } }

internal object TelegramArticle {
    private val styles = linkedMapOf(
        "bold" to "richTextBold", "italic" to "richTextItalic", "mono" to "richTextFixed",
        "strike" to "richTextStrikethrough", "underline" to "richTextUnderline",
    )

    private val dateFormat = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru"))

    // Use fixed Russian abbreviations: locale data can put periods after short weekday names.
    private val shortWeekdays = listOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")

    fun input(day: String, blocks: List<ContentBlock>, photo: (String) -> File): JSONObject {
        val date = LocalDate.parse(day)
        val title = "${date.format(dateFormat)} (${shortWeekdays[date.dayOfWeek.value - 1]})"
        val pages = JSONArray().put(td("inputPageBlockSectionHeading",
            "text" to td("richTextPlain", "text" to title), "size" to 1))
        blocks.forEach { b ->
            when (b.type) {
                "text" -> if (b.text.isNotBlank()) appendParagraphs(pages, b.text, b.styles)
                "photo" -> {
                    val file = photo(b.name)
                    require(file.isFile && file.length() in 1..10_000_000L &&
                        b.width > 0 && b.height > 0 &&
                        b.width.toLong() + b.height <= 10_000 &&
                        maxOf(b.width, b.height).toLong() <= minOf(b.width, b.height).toLong() * 20L) {
                        "Фото недоступно или не подходит по размеру для статьи Telegram."
                    }
                    val definition = td(
                        "inputPhoto", "photo" to td("inputFileLocal", "path" to file.absolutePath),
                        "added_sticker_file_ids" to JSONArray(), "width" to b.width, "height" to b.height,
                    )
                    pages.put(td("inputPageBlockPhoto", "photo" to definition, "has_spoiler" to false))
                }
                else -> throw IllegalArgumentException("Тип блока статьи не поддерживается.")
            }
        }
        require(pages.length() > 1) { "Напишите текст или добавьте фото." }
        return td("inputRichMessage", "source" to td("richMessageSourceBlocks", "blocks" to pages),
            "is_rtl" to false, "detect_automatic_blocks" to false)
    }

    private val lineBreak = Regex("\r\n|[\n\r]")

    private fun appendParagraphs(pages: JSONArray, text: String, ranges: List<StyleEntity>) {
        // Style positions use UTF-16 offsets in the original text, not the normalized line endings.
        val valid = validStyles(text, ranges)
        fun append(start: Int, end: Int) {
            val clipped = valid.mapNotNull { range ->
                val from = maxOf(range.start, start)
                val to = minOf(range.end, end)
                if (from < to) range.copy(start = from - start, end = to - start) else null
            }
            pages.put(td("inputPageBlockParagraph", "text" to rich(text.substring(start, end), clipped)))
        }

        var start = 0
        lineBreak.findAll(text).forEach { separator ->
            append(start, separator.range.first)
            start = separator.range.last + 1
        }
        append(start, text.length)
    }

    private fun validStyles(text: String, ranges: List<StyleEntity>): List<StyleEntity> {
        fun isBoundary(i: Int) = i == 0 || i == text.length || !(text[i - 1].isHighSurrogate() && text[i].isLowSurrogate())
        return ranges.filter {
            it.type in styles && it.start >= 0 && it.end <= text.length && it.start < it.end &&
                isBoundary(it.start) && isBoundary(it.end)
        }
    }

    private fun rich(text: String, valid: List<StyleEntity>): JSONObject {
        if (valid.isEmpty()) return td("richTextPlain", "text" to text)
        val boundaries = (listOf(0, text.length) + valid.flatMap { listOf(it.start, it.end) }).distinct().sorted()
        val pieces = boundaries.zipWithNext().map { (start, end) ->
            var node = td("richTextPlain", "text" to text.substring(start, end))
            styles.forEach { (k, tag) ->
                if (valid.any { it.type == k && it.start <= start && end <= it.end }) node = td(tag, "text" to node)
            }
            node
        }
        return if (pieces.size == 1) pieces.single() else td("richTexts", "texts" to JSONArray(pieces))
    }
}

/** Only discovery, rights and draft updates; deliberately no publish method. */
internal interface DraftGateway {
    fun request(query: JSONObject): JSONObject
    fun isOnline(): Boolean
}

internal class TelegramArticleDraft(private val telegram: DraftGateway) {
    internal data class Channel(val id: Long, val supergroupId: Long, val title: String, val hasDraft: Boolean)
    internal data class Review internal constructor(val accountId: Long, val channel: Channel)

    fun channels(): List<Channel> {
        personalAccount()
        val chatIds = linkedSetOf<Long>()
        listOf("chatListMain", "chatListArchive").forEach { kind ->
            runCatching { call(td("loadChats", "chat_list" to td(kind), "limit" to 60), "ok") }
            val list = call(td("getChats", "chat_list" to td(kind), "limit" to 60), "chats").getJSONArray("chat_ids")
            for (i in 0 until list.length()) chatIds += list.getLong(i)
        }
        return chatIds.mapNotNull { id -> runCatching { channel(id) }.getOrNull() }
    }

    fun savedReview(id: Long, accountId: Long): Review {
        check(personalAccount() == accountId) { "Аккаунт Telegram изменился. Выберите канал заново." }
        val target = resolveSavedChannel({ channel(id) }) { list ->
            call(td("loadChats", "chat_list" to td(list), "limit" to 100), "ok")
        }
        check(!target.hasDraft) { "В канале уже есть черновик. Редактор его не заменит." }
        return Review(accountId, target)
    }

    fun review(id: Long): Review = review(id, requireEmpty = true)

    fun review(id: Long, requireEmpty: Boolean): Review {
        val account = personalAccount()
        val target = channel(id)
        check(!requireEmpty || !target.hasDraft) { "В канале уже есть черновик. Откройте его в Telegram; Редактор его не заменит." }
        return Review(account, target)
    }

    /** Called only by the explicit confirmation button, not by opening the editor or target review. */
    fun save(review: Review, article: JSONObject) {
        require(article.optString("@type") == "inputRichMessage")
        check(personalAccount() == review.accountId) { "Аккаунт Telegram изменился. Выберите канал заново." }
        // Re-read after preparing attachments; an observed existing draft never gets replaced.
        val current = channel(review.channel.id)
        check(telegram.isOnline()) { "Нет связи с Telegram. Черновик не передан." }
        check(current == review.channel && !current.hasDraft) {
            "Канал или его черновик изменился. Редактор ничего не заменил."
        }
        call(td("setChatDraftMessage", "chat_id" to current.id, "draft_message" to td(
            "draftMessage", "date" to 0, "effect_id" to 0,
            "content" to td("draftMessageContentInputRichMessage", "message" to article),
        )), "ok")
    }

    fun verifyLocal(review: Review): Boolean {
        val chat = call(td("getChat", "chat_id" to review.channel.id), "chat")
        return chat.optJSONObject("draft_message")?.optJSONObject("content")?.optString("@type") ==
            "draftMessageContentRichMessage"
    }

    private fun personalAccount(): Long {
        val user = call(td("getMe"), "user")
        check(user.optJSONObject("type")?.optString("@type") == "userTypeRegular") {
            "Нужен личный аккаунт Telegram, а не бот."
        }
        check(user.optBoolean("is_premium")) { "Для редактора статей нужен Telegram Premium." }
        return user.getLong("id")
    }

    private fun channel(id: Long): Channel {
        val chat = call(td("getChat", "chat_id" to id), "chat")
        check(chat.getLong("id") == id)
        val type = chat.getJSONObject("type")
        check(type.optString("@type") == "chatTypeSupergroup" && type.optBoolean("is_channel")) {
            "Выберите канал Telegram, а не чат или группу."
        }
        val group = call(td("getSupergroup", "supergroup_id" to type.getLong("supergroup_id")), "supergroup")
        check(group.optBoolean("is_channel")) { "Telegram не подтвердил тип канала." }
        val status = group.getJSONObject("status")
        val canPost = when (status.optString("@type")) {
            "chatMemberStatusCreator" -> status.optBoolean("is_member")
            "chatMemberStatusAdministrator" -> status.optJSONObject("rights")?.optBoolean("can_post_messages") == true
            else -> false
        }
        check(canPost) { "У вашего аккаунта нет права публиковать в этом канале." }
        val title = chat.optString("title").trim()
        check(title.isNotEmpty()) { "Не удалось подтвердить название канала." }
        return Channel(id, type.getLong("supergroup_id"), title, !chat.isNull("draft_message"))
    }

    private fun call(query: JSONObject, expect: String): JSONObject {
        val result = telegram.request(query)
        check(result.optString("@type") == expect) { "Telegram не подтвердил операцию." }
        return result
    }
}
