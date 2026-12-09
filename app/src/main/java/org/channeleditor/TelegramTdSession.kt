package org.channeleditor

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Native wrapper from official TDLib Android JSONJava output, loaded only on explicit action. */
internal class TelegramTdSession private constructor(private val jni: Class<*>, private val id: Int) : DraftGateway {
    class UnknownOutcome : IllegalStateException("Нет ответа от Telegram. Проверьте черновик в канале перед повтором.")

    private val send = jni.getMethod("send", Int::class.javaPrimitiveType, String::class.java)
    private val receive = jni.getMethod("receive", Double::class.javaPrimitiveType)
    @Volatile private var connectionReady = false
    @Volatile private var authorization = ""
    override fun isOnline(): Boolean = connectionReady


    @Synchronized override fun request(query: JSONObject): JSONObject {
        val kind = query.optString("@type")
        require(kind in allowed) { "Операция Telegram недоступна." }
        val pointer = UUID.randomUUID().toString()
        query.put("@extra", pointer)
        try {
            send.invoke(null, id, query.toString())
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            while (System.nanoTime() < until) {
                val incoming = receive.invoke(null, 0.5) as? String ?: continue
                val result = JSONObject(incoming)
                if (result.optInt("@client_id") == id) observe(result)
                if (result.optString("@extra") != pointer) continue
                if (result.optString("@type") == "error") throw TelegramFailure(result.optInt("code"), safeError(kind, result))
                if (kind == "getAuthorizationState") authorization = result.optString("@type")
                result.remove("@extra")
                result.remove("@client_id")
                return result
            }
        } catch (_: java.lang.reflect.InvocationTargetException) {
            if (kind == "setChatDraftMessage") throw UnknownOutcome()
            throw IllegalStateException("Не удалось выполнить операцию Telegram.")
        } finally {
            query.remove("@extra")
        }
        if (kind == "setChatDraftMessage") throw UnknownOutcome()
        throw IllegalStateException("Telegram не ответил. Проверьте подключение и повторите.")
    }

    private fun observe(update: JSONObject) {
        when (update.optString("@type")) {
            "updateConnectionState" -> {
                connectionReady = update.optJSONObject("state")?.optString("@type") == "connectionStateReady"
            }
            "updateAuthorizationState" -> {
                authorization = update.optJSONObject("authorization_state")?.optString("@type").orEmpty()
            }
        }
    }

    /** Explicitly revokes only this diary client's Telegram authorization. */
    @Synchronized fun disconnect(c: Context) {
        if (authorization != "authorizationStateClosed") request(td("logOut"))
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (authorization != "authorizationStateClosed" && System.nanoTime() < until) {
            val update = try { receive.invoke(null, 0.5) as? String } catch (_: ReflectiveOperationException) { null }
            if (update == null) continue
            val obj = JSONObject(update)
            if (obj.optInt("@client_id") == id) observe(obj)
        }
        check(authorization == "authorizationStateClosed") {
            "Telegram не подтвердил отключение. Проверьте раздел «Устройства» или повторите позже."
        }
        TelegramPrivateSession.clear(c)
        clearCurrent(this)
    }

    private fun safeError(kind: String, result: JSONObject): String {
        val reason = when (result.optString("message")) {
            "PHONE_NUMBER_INVALID" -> "Telegram не принял номер телефона."
            "PHONE_CODE_INVALID", "PHONE_CODE_EXPIRED" -> "Код Telegram неверный или устарел."
            "PASSWORD_HASH_INVALID" -> "Пароль Telegram не подошёл."
            "API_ID_INVALID" -> "Telegram не принял API ID или API hash."
            "CHAT_ADMIN_REQUIRED", "CHAT_WRITE_FORBIDDEN" -> "Telegram не разрешил запись черновика для этого канала."
            "PREMIUM_ACCOUNT_REQUIRED" -> "Для статьи Telegram нужен Premium."
            else -> {
                val message = result.optString("message")
                val draftOperation = kind in setOf("getMe", "getChat", "getSupergroup", "getChats", "loadChats", "setChatDraftMessage")
                if (draftOperation && message.matches(Regex("[A-Za-z][A-Za-z _.,'!?()-]{0,159}"))) message
                else "Подробности скрыты, чтобы не показать личные данные."
            }
        }
        return "Telegram · $kind · код ${result.optInt("code")}\n$reason"
    }

    companion object {
        private const val wrapper = "org.drinkless.tdlib.JsonClient"
        private val allowed = setOf(
            "getAuthorizationState", "setTdlibParameters", "setAuthenticationPhoneNumber",
            "checkAuthenticationCode", "checkAuthenticationPassword", "getMe", "loadChats",
            "getChats", "getChat", "getSupergroup", "setChatDraftMessage", "logOut",
        )
        @Volatile private var current: TelegramTdSession? = null

        internal fun exists(): Boolean = current != null

        @Synchronized private fun clearCurrent(closed: TelegramTdSession) {
            if (current === closed) current = null
        }

        fun included(c: Context): Boolean = runCatching { Class.forName(wrapper, false, c.classLoader) }.isSuccess

        @Synchronized fun open(c: Context): TelegramTdSession {
            current?.let { return it }
            try {
                val jni = Class.forName(wrapper, true, c.classLoader)
                jni.getMethod("execute", String::class.java)
                    .invoke(null, td("setLogVerbosityLevel", "new_verbosity_level" to 0).toString())
                val id = jni.getMethod("createClientId").invoke(null) as Int
                return TelegramTdSession(jni, id).also { current = it }
            } catch (_: ReflectiveOperationException) {
                throw IllegalStateException("В этой сборке нет рабочей официальной библиотеки TDLib.")
            } catch (_: LinkageError) {
                throw IllegalStateException("Официальная библиотека TDLib не подходит к устройству.")
            }
        }
    }
}

internal object TelegramPrivateSession {
    private const val keyAlias = "diary-telegram-tdlib-db-key-v1"
    private const val setupAlias = "diary-telegram-tdlib-app-setup-v1"
    internal class AppSetup(val id: Int, val hash: String)

    private fun directory(c: Context) = File(c.noBackupFilesDir, "telegram-article-v1")
    private fun setupFile(c: Context) = AtomicFile(File(directory(c), "app-setup.enc"))
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun hasLocalSetup(c: Context): Boolean = directory(c).isDirectory

    @Synchronized fun readSetup(c: Context): AppSetup? {
        val file = setupFile(c)
        if (!file.baseFile.isFile) return null
        val key = keyStore().getKey(setupAlias, null) as? SecretKey
            ?: error("Не удалось открыть сохранённые реквизиты Telegram.")
        val plain = decrypt(key, file.readFully())
        try {
            val data = JSONObject(String(plain, Charsets.UTF_8))
            return validSetup(data.getInt("id"), data.getString("hash"))
        } finally { plain.fill(0) }
    }

    @Synchronized fun remember(c: Context, setup: AppSetup) {
        validSetup(setup.id, setup.hash)
        directory(c).mkdirs()
        val key = keyStore().getKey(setupAlias, null) as? SecretKey ?: generateKey(setupAlias)
        val plain = JSONObject().put("id", setup.id).put("hash", setup.hash).toString().toByteArray(Charsets.UTF_8)
        try { wrap(setupFile(c), key, plain) } finally { plain.fill(0) }
    }

    fun validSetupOrNull(id: Int, hash: String): AppSetup? = runCatching { validSetup(id, hash) }.getOrNull()

    fun validSetup(id: Int, hash: String): AppSetup {
        require(id > 0 && hash.matches(Regex("[a-fA-F0-9]{32}"))) {
            "Введите API ID и API hash своего приложения Telegram."
        }
        return AppSetup(id, hash)
    }

    @Synchronized fun clear(c: Context) {
        val root = directory(c)
        // Do not touch the diary's own data, or any official Telegram application.
        check(!root.exists() || root.deleteRecursively()) { "Не удалось удалить локальные данные подключения Telegram." }
        val scratch = File(c.noBackupFilesDir, "telegram-article-outgoing")
        check(!scratch.exists() || scratch.deleteRecursively()) { "Не удалось удалить временные копии черновика." }
        val store = keyStore()
        store.deleteEntry(keyAlias)
        store.deleteEntry(setupAlias)
    }

    private fun generateKey(alias: String): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()

    private fun decrypt(key: SecretKey, blob: ByteArray): ByteArray {
        check(blob.size > 28) { "Не удалось открыть сохранённые реквизиты Telegram." }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            doFinal(blob.copyOfRange(12, blob.size))
        }
    }

    private fun wrap(file: AtomicFile, key: SecretKey, plain: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == 12)
        val wrapped = cipher.iv + cipher.doFinal(plain)
        val stream = file.startWrite()
        try {
            stream.write(wrapped)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    /** The database/session is excluded from backup; its key is wrapped by Android Keystore. */
    fun parameters(c: Context, identifier: Int, hash: String): JSONObject {
        validSetup(identifier, hash)
        val root = directory(c).apply { mkdirs() }
        val database = File(root, "database").apply { mkdirs() }
        val files = File(root, "files").apply { mkdirs() }
        val key = databaseSecret(root)
        try {
            val encoded = Base64.encodeToString(key, Base64.NO_WRAP)
            return td(
                "setTdlibParameters", "use_test_dc" to false,
                "database_directory" to database.absolutePath, "files_directory" to files.absolutePath,
                "database_encryption_key" to encoded, "use_file_database" to true,
                "use_chat_info_database" to true, "use_message_database" to false, "use_secret_chats" to false,
                "api_id" to identifier, "api_hash" to hash,
                "system_language_code" to "ru", "device_model" to "Android",
                "system_version" to Build.VERSION.RELEASE, "application_version" to "Редактор для ТГ",
            )
        } finally {
            key.fill(0)
        }
    }

    @Synchronized private fun databaseSecret(root: File): ByteArray {
        val store = keyStore()
        val keyFile = AtomicFile(File(root, "key.enc"))
        val existing = keyFile.baseFile.isFile
        val key = (store.getKey(keyAlias, null) as? SecretKey) ?: run {
            check(!existing) { "Не удалось открыть сессию Telegram на этом телефоне." }
            generateKey(keyAlias)
        }
        if (existing) return decrypt(key, keyFile.readFully()).also {
            check(it.size == 32) { "Не удалось открыть сессию Telegram." }
        }
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        try {
            wrap(keyFile, key, secret)
            return secret
        } catch (e: Exception) {
            secret.fill(0)
            throw e
        }
    }
}
