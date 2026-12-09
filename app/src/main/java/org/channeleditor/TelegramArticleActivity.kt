package org.channeleditor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Separate, expressly enabled personal-account draft flow; never opens a chat itself on startup. */
class TelegramArticleActivity : Activity() {
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private var draft: Selection? = null
    private var configureOnly = false
    private var shortcut: Prefs.TelegramTarget? = null
    private var session: TelegramTdSession? = null
    private var pendingSetup: TelegramPrivateSession.AppSetup? = null
    private lateinit var disconnectButton: Button
    private var busy = false
    private val controls = mutableListOf<View>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        configureOnly = intent.getBooleanExtra("configure", false)
        draft = if (configureOnly) null else
            selection.getAndSet(null)?.takeIf { it.id == intent.getStringExtra("selection") }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val gap = (20 * resources.displayMetrics.density).toInt()
            setPadding(gap, gap, gap, gap)
        }
        setContentView(ScrollView(this).apply { addView(panel) })
        status = TextView(this).apply { textSize = 17f }
        panel.addView(status)
        disconnectButton = Button(this).apply {
            text = "Отключить Telegram в Редакторе"
            isAllCaps = false
            visibility = if (TelegramTdSession.included(this@TelegramArticleActivity) &&
                (TelegramTdSession.exists() || TelegramPrivateSession.hasLocalSetup(this@TelegramArticleActivity))) View.VISIBLE else View.GONE
            setOnClickListener { if (!busy) confirmDisconnect() }
        }
        panel.addView(disconnectButton)
        panel.addView(Button(this).apply {
            text = if (configureOnly) "Назад к настройкам" else "Назад к записи"
            setOnClickListener { finish() }
        })
        val target = draft?.target
        when {
            draft == null && !configureOnly -> status.text = "Черновик в редакторе больше не открыт. Вернитесь к записи."
            !TelegramTdSession.included(this) ->
                status.text = "В этой сборке нет официальной библиотеки TDLib. Ничего не отправлено."
            target != null -> {
                shortcut = target
                startConnection()
            }
            else -> showStart()
        }
    }

    private fun showStart() {
        status.text = if (configureOnly) "Подключите Telegram, чтобы выбрать канал для будущих черновиков. Текст и фото не передаются."
        else "Черновик статьи в Telegram\n\nНужен ваш личный аккаунт с Telegram Premium и право публикации в выбранном канале. При входе статья остаётся на телефоне."
        action("Подключить мой аккаунт") { startConnection() }
    }

    private fun startConnection() = task({ initialState() }, ::auth)

    private fun initialState(): org.json.JSONObject {
        val active = TelegramTdSession.open(applicationContext).also { session = it }
        val state = active.request(td("getAuthorizationState"))
        if (state.optString("@type") != "authorizationStateWaitTdlibParameters") return state
        val setup = TelegramPrivateSession.readSetup(applicationContext)
            ?: TelegramPrivateSession.validSetupOrNull(BuildConfig.TG_ID, BuildConfig.TG_HASH)
            ?: return state
        return applyParameters(active, setup)
    }

    private fun applyParameters(active: TelegramTdSession, setup: TelegramPrivateSession.AppSetup): org.json.JSONObject {
        val params = TelegramPrivateSession.parameters(applicationContext, setup.id, setup.hash)
        try { active.request(params) } finally {
            params.remove("api_hash")
            params.remove("database_encryption_key")
        }
        return active.request(td("getAuthorizationState"))
    }

    private fun confirmDisconnect() {
        AlertDialog.Builder(this)
            .setTitle("Отключить Telegram в Редакторе?")
            .setMessage("Это завершит только подключение Редактора. Официальное приложение Telegram, посты и сохранённые в Telegram черновики не изменятся.")
            .setPositiveButton("Отключить") { _, _ ->
                task({
                    val state = initialState()
                    val active = connected()
                    if (state.optString("@type") == "authorizationStateWaitTdlibParameters") {
                        error("Введите свои API-реквизиты для открытия прежнего подключения, затем нажмите «Отключить». Или завершите сессию в «Устройствах» Telegram.")
                    }
                    active.disconnect(applicationContext)
                    Prefs.clearTelegramTarget(applicationContext)
                }) {
                    session = null
                    pendingSetup = null
                    shortcut = null
                    clearControls()
                    disconnectButton.visibility = View.GONE
                    showStart()
                    status.text = "Подключение Редактора отключено. Официальное приложение Telegram не изменилось."
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    override fun onDestroy() {
        pendingSetup = null
        super.onDestroy()
    }

    private fun auth(state: org.json.JSONObject) {
        clearControls()
        val type = state.optString("@type")
        // A new sign-in needs a fresh target selection, not a delayed automatic transfer.
        if (type != "authorizationStateReady") shortcut = null
        when (type) {
            "authorizationStateWaitTdlibParameters" -> {
                status.text = "В этой тестовой версии нужно один раз получить два ключа. Откройте сайт Telegram, выберите API development tools и перенесите сюда App api_id и App api_hash."
                action("Открыть сайт Telegram") {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://my.telegram.org/apps"))) }
                    catch (_: android.content.ActivityNotFoundException) { status.text = "Откройте my.telegram.org/apps в браузере." }
                }
                val id = input("API ID", InputType.TYPE_CLASS_NUMBER)
                val hash = input("API hash", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
                val remember = CheckBox(this).apply {
                    text = "Запомнить ключи на этом телефоне"
                    isChecked = true
                    isSaveEnabled = false
                    controls += this
                    panel.addView(this)
                }
                action("Продолжить") {
                    val setup = TelegramPrivateSession.validSetupOrNull(id.text.toString().toIntOrNull() ?: 0, hash.text.toString().trim())
                    if (setup == null) {
                        status.text = "Введите действительный API ID и API hash своего приложения Telegram."
                        return@action
                    }
                    pendingSetup = if (remember.isChecked) setup else null
                    hash.text.clear()
                    task({ applyParameters(connected(), setup) }, ::auth)
                }
            }
            "authorizationStateWaitPhoneNumber" -> {
                status.text = "Введите номер своего Telegram. Код входа будет запрошен только после нажатия кнопки."
                val number = input("Номер с кодом страны", InputType.TYPE_CLASS_PHONE)
                action("Запросить код") { authRequest { td("setAuthenticationPhoneNumber", "phone_number" to number.text.toString().trim()) } }
            }
            "authorizationStateWaitCode" -> {
                status.text = "Введите код входа Telegram только здесь."
                val code = input("Код входа", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
                action("Проверить код") {
                    val value = code.text.toString().trim()
                    code.text.clear()
                    authRequest { td("checkAuthenticationCode", "code" to value) }
                }
            }
            "authorizationStateWaitPassword" -> {
                status.text = "Введите пароль двухэтапной проверки Telegram только здесь."
                val password = input("Пароль Telegram", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
                action("Проверить пароль") {
                    val value = password.text.toString()
                    password.text.clear()
                    authRequest { td("checkAuthenticationPassword", "password" to value) }
                }
            }
            "authorizationStateReady" -> {
                disconnectButton.visibility = View.VISIBLE
                val setup = pendingSetup
                pendingSetup = null
                if (setup == null) ready() else task({
                    runCatching { TelegramPrivateSession.remember(applicationContext, setup) }.isSuccess
                }) { stored ->
                    ready(if (stored) "" else " API-реквизиты не удалось безопасно сохранить; при следующем подключении потребуется ввод.")
                }
            }
            else -> {
                status.text = "Telegram ждёт дополнительное действие для входа. Сейчас доступен стандартный вход по номеру, коду и паролю."
                action("Обновить состояние входа") { task({ connected().request(td("getAuthorizationState")) }, ::auth) }
            }
        }
    }

    private fun ready(info: String = "") {
        val expected = shortcut
        shortcut = null
        if (expected == null) {
            listChannels(info)
            return
        }
        // The editor captured the previously opted-in channel at the explicit draft tap.
        // Revalidate it before any upload.
        clearControls()
        action("Выбрать другой канал") { listChannels() }
        task({
            check(Prefs.telegramTarget(applicationContext) == expected) { "Канал в настройках изменился. Выберите его заново." }
            val review = TelegramArticleDraft(connected()).savedReview(expected.channelId, expected.accountId)
            check(review.accountId == expected.accountId && review.channel.title == expected.title) {
                "Аккаунт или название канала изменились. Выберите канал заново."
            }
            review to transmit(review)
        }) { (review, verified) -> showResult(review, verified) }
    }

    private fun authRequest(make: () -> org.json.JSONObject) {
        task({
            val active = connected()
            val request = make()
            try { active.request(request) } finally {
                listOf("api_hash", "database_encryption_key", "phone_number", "code", "password").forEach(request::remove)
            }
            active.request(td("getAuthorizationState"))
        }, ::auth)
    }

    private fun listChannels(info: String = "") {
        clearControls()
        action("Показать доступные каналы") { listChannels() }
        task({ TelegramArticleDraft(connected()).channels() }) { channels ->
            if (channels.isEmpty()) {
                status.text = "Не нашёл канал, в котором этот аккаунт может публиковать. Проверьте права в Telegram.$info"
                return@task
            }
            status.text = "Выберите канал.$info"
            AlertDialog.Builder(this).setTitle("Канал для черновика")
                .setItems(channels.map { if (it.hasDraft && !configureOnly) "${it.title} (уже есть черновик)" else it.title }.toTypedArray()) { _, index ->
                    val channel = channels[index]
                    task({ TelegramArticleDraft(connected()).review(channel.id, requireEmpty = !configureOnly) }) { review ->
                        if (configureOnly) {
                            AlertDialog.Builder(this)
                                .setTitle("Запомнить «${review.channel.title}»?")
                                .setMessage("На кнопке «Черновик» в редакторе текст и фото будут сохраняться в этот канал. Заголовок берётся из даты справа вверху. Пост не публикуется.")
                                .setPositiveButton("Запомнить канал") { _, _ ->
                                    task({ remember(review) }) { finish() }
                                }
                                .setNegativeButton("Отмена", null).show()
                        } else confirm(review)
                    }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    private fun confirm(review: TelegramArticleDraft.Review) {
        val n = draft?.blocks?.count { it.type == "photo" } ?: return
        val saveChannel = CheckBox(this).apply {
            text = "Запомнить этот канал после сохранения"
            setPadding(this@TelegramArticleActivity.dp(20), 0, this@TelegramArticleActivity.dp(20), 0)
        }
        AlertDialog.Builder(this)
            .setTitle("Черновик в «${review.channel.title}»?")
            .setMessage("Текст и фото ($n) будут переданы Telegram как черновик. Пост не будет отправлен. " +
                "Не редактируйте другой черновик этого канала одновременно. Если запомните канал, в следующий раз достаточно кнопки «Черновик».")
            .setView(saveChannel)
            .setPositiveButton("Сохранить черновик") { _, _ ->
                val saveTarget = saveChannel.isChecked
                task({
                    val verified = transmit(review)
                    val remembered = !verified || !saveTarget || runCatching { remember(review) }.isSuccess
                    verified to remembered
                }) { (verified, remembered) ->
                    showResult(review, verified)
                    if (!remembered) status.append(" Канал не удалось запомнить.")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun remember(review: TelegramArticleDraft.Review) {
        Prefs.rememberTelegramTarget(applicationContext, Prefs.TelegramTarget(review.accountId, review.channel.id, review.channel.title))
    }

    private fun transmit(review: TelegramArticleDraft.Review): Boolean {
        val current = draft ?: error("Черновик больше не открыт.")
        val outgoing = TelegramArticleDraft(connected())
        val outgoingDir = File(noBackupFilesDir, "telegram-article-outgoing")
        val expired = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1_000L
        outgoingDir.listFiles()?.filter { it.lastModified() < expired && it.isDirectory }
            ?.forEach { it.deleteRecursively() }
        val copyDir = File(outgoingDir, UUID.randomUUID().toString())
        val copies = mutableMapOf<String, File>()
        var writing = false
        try {
            val data = TelegramArticle.input(current.day.toString(), current.blocks) { name -> copies.getOrPut(name) {
                if (!copyDir.isDirectory && !copyDir.mkdirs()) error("Не удалось подготовить копию фото.")
                PhotoStore.fileSync(applicationContext, name).copyTo(File(copyDir, "${UUID.randomUUID()}.jpg"))
            } }
            writing = true
            outgoing.save(review, data)
            return runCatching { outgoing.verifyLocal(review) }.getOrDefault(false)
        } finally {
            // После передачи TDLib ещё может загружать временные фото.
            if (!writing) copyDir.deleteRecursively()
        }
    }

    private fun showResult(review: TelegramArticleDraft.Review, verified: Boolean) {
        clearControls()
        status.text = if (verified) "TDLib приняла черновик. Проверьте статью и фото в «${review.channel.title}». Пост не отправлен."
            else "Проверьте черновик в «${review.channel.title}» в Telegram. Редактор не смог подтвердить появление статьи и не отправлял пост."
        action("Открыть Telegram") { openTelegram(review) }
    }

    private fun openTelegram(review: TelegramArticleDraft.Review) {
        val link = Uri.Builder().scheme("tg").authority("openmessage")
            .appendQueryParameter("chat_id", review.channel.supergroupId.toString())
            .appendQueryParameter("account_user_id", review.accountId.toString()).build()
        for (pkg in listOf("org.telegram.messenger", "org.telegram.messenger.web")) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, link).setPackage(pkg))
                return
            } catch (_: android.content.ActivityNotFoundException) {
                // Older clients may not implement this optional handoff.
            }
            try {
                startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg))
                return
            } catch (_: android.content.ActivityNotFoundException) {}
        }
        status.text = "Откройте официальное приложение Telegram и выберите канал «${review.channel.title}» вручную."
    }

    private fun connected(): TelegramTdSession = session ?: error("Сначала подключите свой Telegram.")
    private fun action(label: String, effect: () -> Unit) {
        val button = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { if (!busy) effect() }
        }
        controls += button
        panel.addView(button)
    }
    private fun input(label: String, keyboard: Int): EditText = EditText(this).apply {
        hint = label
        inputType = keyboard
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        controls += this
        panel.addView(this)
    }
    private fun clearControls() { controls.forEach(panel::removeView); controls.clear() }

    private fun <T> task(work: () -> T, then: (T) -> Unit) {
        if (busy) return
        busy = true
        controls.forEach { it.isEnabled = false }
        status.text = "Связь с Telegram…"
        tasks.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                controls.forEach { it.isEnabled = true }
                result.onSuccess(then)
                result.onFailure {
                    status.text = if (it is IllegalArgumentException || it is IllegalStateException)
                        it.message ?: "Не удалось выполнить операцию. Проверьте Telegram."
                        else "Не удалось выполнить операцию. Проверьте Telegram."
                }
            }
        }
    }

    companion object {
        private data class Selection(val id: String, val day: LocalDate, val blocks: List<ContentBlock>, val target: Prefs.TelegramTarget?)
        private val selection = AtomicReference<Selection?>()
        private val tasks = Executors.newSingleThreadExecutor()

        internal fun configure(c: Context) {
            c.startActivity(Intent(c, TelegramArticleActivity::class.java).putExtra("configure", true))
        }

        internal fun show(c: Context, day: String, blocks: List<ContentBlock>, target: Prefs.TelegramTarget?) {
            val id = UUID.randomUUID().toString()
            selection.set(Selection(id, LocalDate.parse(day), blocks.toList(), target))
            c.startActivity(Intent(c, TelegramArticleActivity::class.java).putExtra("selection", id))
        }
    }
}
