package org.channeleditor

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors

data class ImportDraft(
    val day: String,
    val blocks: List<ContentBlock>,
    val photos: Map<String, ByteArray>,
    val sourceKey: String,
    val createdAt: String? = null,
)

object ImportManager {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun telegram(c: Context, tree: Uri, progress: (String) -> Unit, cb: (Result<String>) -> Unit) {
        run(cb) {
            val files = Saf.treeFiles(c, tree)
            val result = files["result.json"]
                ?: files.entries.firstOrNull { it.key.endsWith("/result.json") }?.value
                ?: throw IllegalArgumentException("В выбранной папке нет result.json")
            val root = JSONObject(Saf.read(c, result.uri).toString(Charsets.UTF_8))
            val messages = mutableListOf<JSONObject>()
            root.optJSONArray("messages")?.let { array -> (0 until array.length()).forEach { messages += array.getJSONObject(it) } }
            val chats = root.optJSONArray("chats") ?: root.optJSONObject("chats")?.optJSONArray("list")
            chats?.let {
                for (i in 0 until it.length()) {
                    val chat = it.getJSONObject(i)
                    chat.put("_diary_chat_id", chat.optString("id", chat.optString("name", "chat")))
                    val array = chat.optJSONArray("messages") ?: continue
                    for (j in 0 until array.length()) messages += array.getJSONObject(j)
                }
            }
            val chatId = root.optString("id", root.optString("name", "chat"))
            val drafts = mutableListOf<ImportDraft>()
            messages.forEach { message ->
                if (message.optString("type", "message") != "message") return@forEach
                val id = message.optLong("id", 0)
                val day = message.optString("date").take(10).takeIf { DateParser.find(it) == it }
                    ?: DateParser.find(message.optString("date")) ?: LocalDate.now().toString()
                val createdAt = telegramTimestamp(message.optString("date"))
                val (text, styles) = telegramText(message)
                val blocks = mutableListOf<ContentBlock>()
                val photos = mutableMapOf<String, ByteArray>()
                val photoPath = message.optString("photo").ifEmpty {
                    if (message.optString("mime_type", "").startsWith("image/")) message.optString("file") else ""
                }
                if (photoPath.isNotEmpty()) {
                    val normalized = photoPath.replace('\\', '/').trimStart('/')
                    val doc = files[normalized] ?: files.entries.firstOrNull {
                        it.key.equals(normalized, ignoreCase = true)
                    }?.value
                    if (doc != null) {
                        val name = "${UUID.randomUUID()}.jpg"
                        photos[name] = Saf.read(c, doc.uri)
                        blocks += ContentBlock("photo", name = name, width = 1, height = 1)
                    }
                }
                if (text.isNotBlank()) blocks += ContentBlock("text", text, styles)
                if (blocks.isNotEmpty()) {
                    val sourceChat = message.optString("_diary_chat_id", chatId)
                    drafts += ImportDraft(day, blocks, photos, "telegram:${sha256("$sourceChat:$id")}", createdAt)
                }
            }
            persist(c, drafts, progress)
        }
    }

    fun googleDocs(c: Context, uris: List<Uri>, progress: (String) -> Unit, cb: (Result<String>) -> Unit) {
        run(cb) {
            val drafts = uris.flatMap { DocxImporter.read(c, it) }
            persist(c, drafts, progress)
        }
    }

    fun txt(c: Context, uris: List<Uri>, progress: (String) -> Unit, cb: (Result<String>) -> Unit) {
        run(cb) {
            val drafts = uris.map { uri ->
                val doc = Saf.metadata(c, uri)
                val bytes = Saf.read(c, uri)
                val text = decodeText(bytes)
                val day = DateParser.fileDay(doc.name, doc.lastModified)
                ImportDraft(
                    day = day,
                    blocks = listOf(ContentBlock("text", text)),
                    photos = emptyMap(),
                    sourceKey = "txt:${sha256(doc.name + "\u0000" + text)}",
                    createdAt = doc.lastModified.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).toString() },
                )
            }
            persist(c, drafts, progress)
        }
    }

    private fun run(cb: (Result<String>) -> Unit, work: () -> String) {
        io.execute {
            val result = runCatching { work() }
            main.post { cb(result) }
        }
    }

    private fun persist(c: Context, drafts: List<ImportDraft>, progress: (String) -> Unit): String {
        var imported = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        drafts.forEachIndexed { index, draft ->
            main.post { progress("Импорт ${index + 1}/${drafts.size}: ${draft.day}") }
            try {
                if (Api.importExistsSync(c, draft.sourceKey)) {
                    skipped++
                    return@forEachIndexed
                }
                val blocks = draft.blocks.map { block ->
                    if (block.type != "photo") return@map block
                    val bytes = draft.photos[block.name]
                        ?: throw IllegalArgumentException("Не найдено фото из источника")
                    val compressed = PhotoCompressor.compressBytesSync(c, bytes)
                    try {
                        Api.uploadPhotoSync(c, compressed.file)
                        block.copy(name = compressed.file.name, width = compressed.width, height = compressed.height)
                    } finally {
                        compressed.file.delete()
                    }
                }
                if (Api.importEntrySync(c, draft.day, blocks, draft.sourceKey, draft.createdAt)) imported++ else skipped++
            } catch (e: Api.ApiError) {
                throw e
            } catch (e: Exception) {
                errors += "${draft.day}: ${e.message ?: "ошибка"}"
            }
        }
        return buildString {
            append("Импортировано: $imported, уже были: $skipped")
            if (errors.isNotEmpty()) append(". Ошибок: ${errors.size}. ${errors.take(3).joinToString("; ")}")
        }
    }

    private fun telegramText(message: JSONObject): Pair<String, List<StyleEntity>> {
        val entities = message.optJSONArray("text_entities")
        if (entities != null) {
            val text = StringBuilder()
            val styles = mutableListOf<StyleEntity>()
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val part = entity.optString("text")
                val start = text.length
                text.append(part)
                val type = when (entity.optString("type")) {
                    "bold" -> "bold"
                    "italic" -> "italic"
                    "code", "pre" -> "mono"
                    "strikethrough" -> "strike"
                    "underline" -> "underline"
                    else -> ""
                }
                if (type.isNotEmpty() && part.isNotEmpty()) styles += StyleEntity(type, start, text.length)
            }
            return text.toString() to styles
        }
        return flattenText(message.opt("text")) to emptyList()
    }

    private fun flattenText(value: Any?): String = when (value) {
        is String -> value
        is JSONArray -> buildString {
            for (i in 0 until value.length()) {
                val item = value.get(i)
                if (item is JSONObject) append(item.optString("text")) else append(item.toString())
            }
        }
        else -> ""
    }

    private fun telegramTimestamp(value: String): String? = runCatching {
        Instant.parse(value).toString()
    }.recoverCatching {
        LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant().toString()
    }.getOrNull()

    private fun decodeText(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        String(bytes, Charset.forName("windows-1251"))
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
