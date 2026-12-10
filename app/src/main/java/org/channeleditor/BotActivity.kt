package org.channeleditor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.AtomicFile
import android.view.View
import android.view.WindowManager
import android.widget.*
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** Бот получает только явно подтверждённую статью. У приложения нет токена бота. */
class BotActivity : Activity() {
    private val link by lazy { AtomicFile(File(noBackupFilesDir, "bot-link.json")) }
    private val entry by lazy { intent.getLongExtra("article", 0) }
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private var busy = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val gap = (20 * resources.displayMetrics.density).toInt()
            setPadding(gap, gap, gap, gap)
        }
        setContentView(ScrollView(this).apply { addView(panel) })
        show()
    }

    private fun label(value: String, size: Float = 17f) = TextView(this).apply {
        text = value
        textSize = size
        setPadding(0, 15, 0, 24)
        panel.addView(this)
    }

    private fun action(name: String, run: () -> Unit) {
        panel.addView(Button(this).apply {
            text = name
            isAllCaps = false
            setOnClickListener { if (!busy) run() }
        })
    }

    private fun openBot(name: String) {
        if (!name.matches(Regex("[A-Za-z0-9_]{3,32}"))) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/$name"))) }
            .onFailure { status.text = "Откройте @$name в Telegram." }
    }

    private fun show() {
        panel.removeAllViews()
        label("Статья через бота", 24f)
        status = label("")
        val saved = runCatching { JSONObject(String(link.readFully(), Charsets.UTF_8)) }.getOrNull()
        if (saved == null) {
            status.text = "Откройте бота, нажмите «Запустить» или отправьте /start. Скопируйте код из ответа и вернитесь сюда. Код действует 5 минут."
            action("Открыть бота в Telegram") {
                task({ request("/status") }) {
                    if (it.optBoolean("ready")) {
                        status.text = "Отправьте /start боту @${it.getString("bot")}. Вставьте сюда только код редактора. Пароль и код входа Telegram не нужны."
                        openBot(it.getString("bot"))
                    } else status.text = "Бот пока не подключён к сервису. Попробуйте позже."
                }
            }
            val code = EditText(this).apply {
                hint = "Код редактора от бота"
                isSingleLine = true
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                panel.addView(this)
            }
            action("Подключить личный чат") {
                val value = code.text.toString().trim().lowercase()
                if (!value.matches(Regex("[a-f0-9]{14}"))) {
                    status.text = "Вставьте 14 символов из ответа бота на /start."
                    return@action
                }
                task({
                    val data = request("/pair", code = value)
                    val stream = link.startWrite()
                    try {
                        stream.write(data.toString().toByteArray())
                        link.finishWrite(stream)
                    } catch (e: Exception) { link.failWrite(stream); throw e }
                    data
                }) { show() }
            }
            label("Подключение не даёт доступ к каналам или личному аккаунту. Статья уйдёт только после подтверждения.", 15f)
        } else {
            val bot = saved.getString("bot")
            val chat = saved.getString("chat")
            val key = saved.getString("key")
            status.text = "Подключён личный чат с @$bot · ID $chat"
            if (entry > 0) {
                label("Редактор передаст текст и фотографии через сервер проекта в Telegram. Сервер обрабатывает статью в памяти. Бот пришлёт её вам в личку. В канал ничего автоматически не публикуется.")
                var pending: String? = null
                action("Передать статью боту") {
                    task({
                        val blocks = LocalDiaryStore.get(applicationContext).get(entry).blocks
                        blocks
                    }) { blocks ->
                        val title = blocks.firstOrNull { it.type == "text" }?.text?.take(80) ?: "Статья с фото"
                        AlertDialog.Builder(this).setTitle("Отправить в личный чат?")
                            .setMessage("«$title»\nФото: ${blocks.count { it.type == "photo" }}\nЛичный чат $chat с @$bot. Сверьте ID с ответом бота.\n\nТекст и фото пройдут через сервер проекта.")
                            .setNegativeButton("Отмена", null)
                            .setPositiveButton("Отправить") { _, _ ->
                                val id = pending ?: UUID.randomUUID().toString().also { pending = it }
                                task({ request("/send", key, blocks = blocks, id = id) }) {
                                    pending = null
                                    if (it.optBoolean("sent")) {
                                        status.text = "Статья в личном чате. Перешлите её в канал. При желании скройте имя отправителя в настройках пересылки."
                                        openBot(bot)
                                    }
                                }
                            }.show()
                    }
                }
                label("Для правок вернитесь в редактор и отправьте новую версию. Если нужен редактируемый черновик в канале, используйте кнопку «Черновик».", 15f)
            }
            action("Открыть чат с ботом") { openBot(bot) }
            action("Отключить этот телефон") {
                task({ request("/unlink", key) }) { link.delete(); show() }
            }
            label("Команда /stop в чате с ботом отключает все устройства. Уже полученные сообщения останутся в Telegram.", 14f)
        }
        action("Назад") { finish() }
    }

    private fun <T> task(work: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        status.text = "Связь с сервисом…"
        Thread {
            val result = runCatching(work)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                result.onSuccess(done).onFailure {
                    if (it is Expired) { link.delete(); show() }
                    status.text = (it as? Notice)?.message ?: "Нет подтверждения. Проверьте соединение и чат с ботом перед повтором."
                }
            }
        }.start()
    }

    private open class Notice(message: String) : Exception(message)
    private class Expired : Notice("Подключение истекло. Получите новый код через /start.")

    private fun request(path: String, key: String = "", code: String = "",
                        blocks: List<ContentBlock>? = null, id: String = ""): JSONObject {
        val c = URL("https://editor.35-209-136-184.sslip.io$path").openConnection() as HttpsURLConnection
        try {
            c.connectTimeout = 15000
            c.readTimeout = 100000
            c.instanceFollowRedirects = false
            c.useCaches = false
            if (key.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $key")
            if (path != "/status") {
                c.doOutput = true
                c.requestMethod = "POST"
                c.setRequestProperty("Content-Type", "application/octet-stream")
                if (blocks == null) {
                    val bytes = code.toByteArray()
                    c.setFixedLengthStreamingMode(bytes.size)
                    c.outputStream.use { it.write(bytes) }
                } else {
                    c.setRequestProperty("X-Request-Id", id)
                    val article = try { BotArticle(blocks) { PhotoStore.fileSync(this, it) } }
                        catch (e: IllegalArgumentException) { throw Notice(e.message ?: "Проверьте статью.") }
                    if (article.size > 24L*1024*1024) throw Notice("Общий предел 24 МБ. Разделите статью на части.")
                    c.setFixedLengthStreamingMode(article.size)
                    c.outputStream.buffered().use { article.write(it) }
                }
            }
            return when (c.responseCode) {
                200 -> JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                401 -> if (key.isEmpty()) throw Notice("Код неверный или уже использован. Получите новый через /start.") else throw Expired()
                403 -> throw Notice("Разблокируйте бота в Telegram и подключите его заново.")
                409 -> throw Notice("Эта попытка уже обработана. Проверьте чат. Для новой отправки откройте экран заново.")
                429 -> throw Notice("Сервис занят. Подождите минуту и проверьте чат.")
                400, 413, 422 -> throw Notice("Проверьте размер статьи, ссылки и фото. Если ошибка повторяется, попробуйте «Черновик».")
                else -> throw Notice("Нет подтверждения. Проверьте личный чат перед повтором.")
            }
        } finally { c.disconnect() }
    }
}
