package org.channeleditor

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/** Explicit, read-only recovery of previously created VM entries. Not used by the normal diary. */
internal object LegacyVmImport {
    private const val PAGE_SIZE = 200
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    internal interface Source {
        fun page(before: String): EntriesPage
        fun <T> photo(name: String, read: (InputStream) -> T): T
    }

    internal data class Summary(val added: Int, val skipped: Int, val failed: Int,
                                val limitedDays: Int, val interrupted: Boolean) {
        fun message(): String = buildString {
            append("Перенесено: $added. Уже были: $skipped.")
            if (failed > 0) append(" Не перенесено записей: $failed. Можно безопасно повторить импорт.")
            if (limitedDays > 0) append(" По $limitedDays датам сервер вернул максимум записей; проверьте полноту.")
            if (interrupted) append(" Связь прервалась. Перенесённое сохранено, можно повторить импорт.")
        }
    }

    fun run(c: Context, url: String, token: String, progress: (String) -> Unit, cb: (Result<Summary>) -> Unit) {
        val app = c.applicationContext
        worker.execute {
            val result = runCatching {
                val endpoint = normalize(url)
                require(token.trim().isNotEmpty()) { "Для восстановления старых записей нужен прежний токен." }
                val namespace = MessageDigest.getInstance("SHA-256").digest(endpoint.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val rememberedEndpoint = runCatching { normalize(Prefs.apiUrl(app)) }.getOrNull()
                transfer(app, HttpsSource(endpoint, token.trim()), namespace, rememberedEndpoint == endpoint) {
                    main.post { progress(it) }
                }
            }
            main.post { cb(result) }
        }
    }

    internal fun normalize(raw: String): String {
        val url = runCatching { URI(raw.trim()) }.getOrNull()
        require(url != null && url.scheme.equals("https", ignoreCase = true) && url.host != null &&
            url.rawQuery == null && url.rawFragment == null && url.rawUserInfo == null) {
            "Введите прежний HTTPS-адрес сервера без параметров."
        }
        val port = if (url.port == 443) -1 else url.port
        return URI("https", null, url.host.lowercase(Locale.ROOT), port, url.path.trimEnd('/'), null, null)
            .normalize().toASCIIString()
    }

    internal fun transfer(c: Context, source: Source, namespace: String,
                          useLegacyCache: Boolean, progress: (String) -> Unit): Summary {
        require(namespace.isNotBlank())
        val db = LocalDiaryStore.get(c)
        var added = 0
        var skipped = 0
        var failed = 0
        var interrupted = false
        var before = ""
        val datesAtLimit = mutableSetOf<String>()
        val seen = mutableSetOf<Long>()

        fun insert(entry: DiaryEntry) {
            if (!seen.add(entry.id)) return
            val key = "legacy-vm:$namespace:${entry.id}"
            if (db.wasImported(key)) {
                skipped++
                return
            }
            val saved = mutableListOf<File>()
            val names = mutableMapOf<String, String>()
            try {
                val blocks = entry.blocks.map { block ->
                    if (block.type != "photo") block else block.copy(name = names.getOrPut(block.name) {
                        val original = PhotoStore.checkName(block.name)
                        val name = "${UUID.randomUUID()}.jpg"
                        val cached = if (useLegacyCache) PhotoStore.legacyCached(c, original) else null
                        val photo = if (cached != null) {
                            cached.inputStream().use { PhotoStore.persist(c, name, it) }
                        } else {
                            source.photo(original) { PhotoStore.persist(c, name, it) }
                        }
                        saved += photo
                        photo.name
                    })
                }
                if (db.import(entry.day, blocks, key, entry.createdAt, entry.updatedAt)) added++
                else {
                    saved.forEach { it.delete() }
                    skipped++
                }
            } catch (_: Exception) {
                // Incomplete entries are retryable and never lose a photo silently.
                saved.forEach { it.delete() }
                failed++
            }
        }

        while (true) {
            val page = try { source.page(before) } catch (e: Exception) {
                if (before.isEmpty() && seen.isEmpty()) throw e
                interrupted = true
                break
            }
            page.entries.forEach(::insert)
            val boundary = page.nextBefore
            if (boundary.isBlank()) break
            val day = try { LocalDate.parse(boundary) } catch (_: Exception) {
                interrupted = true
                break
            }
            if (before.isNotEmpty() && boundary >= before) {
                interrupted = true
                break
            }
            // Old VM API pages by date only. Query the entire boundary day again so it
            // cannot be truncated by rows from newer dates in the primary page.
            try {
                val edge = source.page(day.plusDays(1).toString())
                val sameDay = edge.entries.filter { it.day == boundary }
                sameDay.forEach(::insert)
                if (sameDay.size >= PAGE_SIZE) datesAtLimit += boundary
            } catch (_: Exception) {
                interrupted = true
                break
            }
            progress("Перенесено: $added. Уже были: $skipped. Ошибок: $failed.")
            before = boundary
        }
        return Summary(added, skipped, failed, datesAtLimit.size, interrupted)
    }

    private class HttpsSource(private val endpoint: String, private val token: String) : Source {
        override fun page(before: String): EntriesPage {
            val cursor = if (before.isEmpty()) "" else "&before=${Uri.encode(before)}"
            return get("/entries?limit=$PAGE_SIZE$cursor") { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    require(total <= 24 * 1024 * 1024L) { "Страница старых записей слишком большая." }
                    out.write(buf, 0, n)
                }
                EntryJson.page(JSONObject(out.toString(Charsets.UTF_8.name())))
            }
        }

        override fun <T> photo(name: String, read: (InputStream) -> T): T =
            get("/photos/${Uri.encode(PhotoStore.checkName(name))}", read)

        private fun <T> get(path: String, read: (InputStream) -> T): T {
            val conn = (URL(endpoint + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 25_000
                setRequestProperty("X-Token", token)
            }
            try {
                when (val code = conn.responseCode) {
                    200 -> return conn.inputStream.use(read)
                    401, 403 -> throw Api.ApiError("Старый сервер не принял токен.")
                    404 -> throw Api.ApiError("На старом сервере не найден файл или адрес.")
                    in 300..399 -> throw Api.ApiError("Укажите конечный HTTPS-адрес старого сервера.")
                    else -> throw Api.ApiError("Старый сервер недоступен (HTTP $code).")
                }
            } catch (_: java.io.IOException) {
                throw Api.ApiError("Не удалось прочитать данные со старого сервера.")
            } finally {
                conn.disconnect()
            }
        }
    }
}
