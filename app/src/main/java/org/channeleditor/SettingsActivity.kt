package org.channeleditor

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<EditText>(R.id.etUrl).setText(Prefs.apiUrl(this))
        findViewById<EditText>(R.id.etToken).setText(Prefs.apiToken(this))
        val recovery = findViewById<View>(R.id.legacyRecoveryPanel)
        if (intent.getBooleanExtra(EXTRA_SHOW_RECOVERY, false)) recovery.visibility = View.VISIBLE
        findViewById<Button>(R.id.btnShowRecovery).setOnClickListener {
            recovery.visibility = if (recovery.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        findViewById<Button>(R.id.btnImportVm).setOnClickListener { importFromOldServer() }
        findViewById<Button>(R.id.btnChooseTelegramChannel).setOnClickListener {
            TelegramArticleActivity.configure(this)
        }
        findViewById<Button>(R.id.btnForgetTelegramChannel).setOnClickListener { refreshTelegramChannel(clear = true) }
        findViewById<Button>(R.id.btnExportPdf).setOnClickListener {
            val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = "application/pdf"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_TITLE, "diary-$stamp.pdf")
            }, REQUEST_PDF)
        }
        findViewById<Button>(R.id.btnExportTxt).setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_TXT)
        }
        findViewById<Button>(R.id.btnImportTelegram).setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_TELEGRAM)
        }
        findViewById<Button>(R.id.btnImportDocx).setOnClickListener {
            startActivityForResult(openDocuments("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/zip"), REQUEST_DOCX)
        }
        findViewById<Button>(R.id.btnImportTxt).setOnClickListener {
            startActivityForResult(openDocuments("text/plain"), REQUEST_IMPORT_TXT)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTelegramChannel()
    }

    private fun refreshTelegramChannel(clear: Boolean = false) {
        val label = findViewById<TextView>(R.id.txtTelegramChannel)
        val choose = findViewById<Button>(R.id.btnChooseTelegramChannel)
        val forget = findViewById<Button>(R.id.btnForgetTelegramChannel)
        if (clear) {
            choose.isEnabled = false
            forget.isEnabled = false
        }
        val app = applicationContext
        channelTasks.execute {
            val result = runCatching {
                if (clear) Prefs.clearTelegramTarget(app)
                Prefs.telegramTarget(app)
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                choose.isEnabled = true
                forget.isEnabled = true
                result.onSuccess { channel ->
                    label.text = if (channel == null) "Канал для черновиков не выбран."
                        else "Канал для черновиков: «${channel.title}»"
                    choose.text = if (channel == null) "Выбрать любой канал" else "Изменить канал"
                    forget.visibility = if (channel == null) View.GONE else View.VISIBLE
                }.onFailure {
                    label.text = "Не удалось обновить настройки канала."
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val status = findViewById<TextView>(R.id.txtStatus)
        setActionButtons(false)
        val progress: (String) -> Unit = { status.text = it }
        val callback: (Result<String>) -> Unit = { result ->
            setActionButtons(true)
            result.onSuccess { status.text = it }
            result.onFailure { status.text = it.message ?: "Операция не удалась" }
        }
        when (requestCode) {
            REQUEST_PDF -> ExportManager.pdf(this, data.data ?: return, callback)
            REQUEST_TXT -> ExportManager.txt(this, data.data ?: return, callback)
            REQUEST_TELEGRAM -> ImportManager.telegram(this, data.data ?: return, progress, callback)
            REQUEST_DOCX -> ImportManager.googleDocs(this, selectedUris(data), progress, callback)
            REQUEST_IMPORT_TXT -> ImportManager.txt(this, selectedUris(data), progress, callback)
            else -> setActionButtons(true)
        }
    }

    private fun openDocuments(vararg mimeTypes: String): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        type = "*/*"
        addCategory(Intent.CATEGORY_OPENABLE)
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
    }

    private fun selectedUris(data: Intent): List<android.net.Uri> {
        val result = mutableListOf<android.net.Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) result += clip.getItemAt(i).uri
        } ?: data.data?.let { result += it }
        return result
    }

    private fun setActionButtons(enabled: Boolean) {
        listOf(R.id.btnExportPdf, R.id.btnExportTxt, R.id.btnImportTelegram, R.id.btnImportDocx, R.id.btnImportTxt, R.id.btnImportVm)
            .forEach { findViewById<Button>(it).isEnabled = enabled }
    }

    private fun importFromOldServer() {
        val url = findViewById<EditText>(R.id.etUrl).text.toString().trim()
        val token = findViewById<EditText>(R.id.etToken).text.toString().trim()
        val status = findViewById<TextView>(R.id.txtStatus)
        if (url.isBlank() || token.isBlank()) {
            status.text = "Для переноса нужны прежние HTTPS-адрес и токен. Для новых записей они не нужны."
            return
        }
        setActionButtons(false)
        status.text = "Читаю записи на прежнем сервере…"
        LegacyVmImport.run(this, url, token, { message ->
            if (!isDestroyed) status.text = message
        }) { result ->
            if (isDestroyed) return@run
            setActionButtons(true)
            result.onSuccess { status.text = it.message() }
            result.onFailure { status.text = it.message ?: "Не удалось прочитать старые записи." }
        }
    }

    companion object {
        private val channelTasks = Executors.newSingleThreadExecutor()
        const val EXTRA_SHOW_RECOVERY = "show_legacy_recovery"
        private const val REQUEST_PDF = 61
        private const val REQUEST_TXT = 62
        private const val REQUEST_TELEGRAM = 63
        private const val REQUEST_DOCX = 64
        private const val REQUEST_IMPORT_TXT = 65
    }
}
