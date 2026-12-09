package org.channeleditor

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

object Prefs {
    private const val FILE = "settings"
    private val telegramTargetLock = Any()

    // Не переносим канал через Android Backup и не храним данные входа.
    internal data class TelegramTarget(val accountId: Long, val channelId: Long, val title: String)

    private fun telegramTargetFile(c: Context) =
        AtomicFile(File(c.noBackupFilesDir, "telegram-draft-channel.json"))

    internal fun telegramTarget(c: Context): TelegramTarget? = synchronized(telegramTargetLock) {
        try {
            val record = JSONObject(telegramTargetFile(c).readFully().toString(Charsets.UTF_8))
            val accountId = record.getLong("accountId")
            val channelId = record.getLong("channelId")
            val title = record.getString("title")
            if (accountId > 0 && channelId != 0L && title.isNotBlank()) TelegramTarget(accountId, channelId, title)
            else null
        } catch (_: FileNotFoundException) {
            null
        } catch (_: org.json.JSONException) {
            null
        }
    }

    internal fun rememberTelegramTarget(c: Context, target: TelegramTarget) = synchronized(telegramTargetLock) {
        require(target.accountId > 0 && target.channelId != 0L && target.title.isNotBlank())
        val record = JSONObject().put("accountId", target.accountId)
            .put("channelId", target.channelId).put("title", target.title)
        val file = telegramTargetFile(c)
        val stream = file.startWrite()
        try {
            stream.write(record.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    internal fun clearTelegramTarget(c: Context) = synchronized(telegramTargetLock) {
        telegramTargetFile(c).delete()
    }

    private fun p(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun apiUrl(c: Context): String =
        (p(c).getString("api_url", "") ?: "").trim().trimEnd('/')

    fun apiToken(c: Context): String =
        p(c).getString("api_token", "") ?: ""
}
