package org.channeleditor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val entries = mutableListOf<DiaryEntry>()
    private lateinit var feed: LinearLayout
    private lateinit var status: TextView
    private var loading = false
    private var nextBefore = ""
    private var query = ""
    private var generation = 0
    private val handler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        feed = findViewById(R.id.feed)
        status = findViewById(R.id.txtStatus)
        findViewById<Button>(R.id.btnNew).setOnClickListener {
            startActivity(Intent(this, EditorActivity::class.java))
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<EditText>(R.id.etSearch).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchRunnable?.let { handler.removeCallbacks(it) }
                val value = s?.toString()?.trim() ?: ""
                val task = Runnable {
                    query = value
                    refresh()
                }
                searchRunnable = task
                handler.postDelayed(task, if (value.isEmpty()) 0 else 350)
            }
        })
        status.setOnClickListener { refresh() }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        if (query.isEmpty()) load(false) else search()
    }

    private fun load(append: Boolean) {
        if (loading && append) return
        val request = ++generation
        loading = true
        status.visibility = View.VISIBLE
        status.text = "Загрузка статей..."
        Api.listEntries(this, if (append) nextBefore else "") { result ->
            if (request != generation) return@listEntries
            loading = false
            result.onSuccess { page ->
                if (!append) entries.clear()
                entries += page.entries
                nextBefore = page.nextBefore
                status.visibility = View.GONE
                render()
            }
            result.onFailure { showFailure(it, append) }
        }
    }

    private fun search() {
        val request = ++generation
        loading = true
        status.visibility = View.VISIBLE
        status.text = "Поиск по статьям..."
        Api.searchEntries(this, query) { result ->
            if (request != generation) return@searchEntries
            loading = false
            result.onSuccess { page ->
                entries.clear()
                entries += page.entries
                nextBefore = ""
                status.text = if (entries.isEmpty()) "Ничего не найдено" else "Найдено: ${entries.size}"
                status.visibility = View.VISIBLE
                render()
            }
            result.onFailure { showFailure(it, false) }
        }
    }

    private fun showFailure(error: Throwable, append: Boolean) {
        status.text = "${error.message ?: "Ошибка загрузки"}\nНажмите, чтобы повторить"
        status.visibility = View.VISIBLE
        if (!append && entries.isEmpty()) renderEmpty()
    }

    private fun render() {
        feed.removeAllViews()
        if (entries.isEmpty()) {
            renderEmpty()
            return
        }
        var previousDay = ""
        entries.forEach { entry ->
            if (entry.day != previousDay) {
                feed.addView(dayView(entry.day))
                previousDay = entry.day
            }
            feed.addView(entryView(entry))
        }
        if (nextBefore.isNotEmpty()) {
            val more = Button(this).apply {
                text = "Ещё статьи"
                isAllCaps = false
                setTextColor(getColor(R.color.primary_dark))
                setOnClickListener { load(true) }
            }
            feed.addView(more)
        }
    }

    private fun renderEmpty() {
        feed.removeAllViews()
        if (query.isNotEmpty()) return
        feed.addView(TextView(this).apply {
            text = "Первая статья\n\nДобавьте заголовок, текст и фотографии. Нажмите «В бот», чтобы получить статью в личке, или «Черновик», чтобы продолжить редактирование в канале.\n\nПубликацию вы подтверждаете в Telegram."
            gravity = Gravity.CENTER
            textSize = 17f
            setTextColor(getColor(R.color.text))
            setPadding(dp(20), dp(40), dp(20), dp(24))
        })
        feed.addView(Button(this).apply {
            text = "Написать статью"
            isAllCaps = false
            setOnClickListener { startActivity(Intent(this@MainActivity, EditorActivity::class.java)) }
        })
        feed.addView(Button(this).apply {
            text = "Открыть пример статьи"
            isAllCaps = false
            setOnClickListener { Demo.open(this@MainActivity, this) }
        })
    }

    private fun dayView(day: String): TextView = TextView(this).apply {
        text = dayFull(day)
        textSize = 16f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(getColor(R.color.text))
        setPadding(dp(8), dp(20), dp(8), dp(10))
    }

    private fun entryView(entry: DiaryEntry): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            isClickable = true
            isFocusable = true
            setOnClickListener { openEntry(entry.id) }
            setOnLongClickListener {
                confirmDelete(entry)
                true
            }
        }
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(12) }
        card.layoutParams = params
        entry.blocks.forEach { block ->
            if (block.type == "text") {
                val text = TextView(this).apply {
                    text = ContentMapper.text(block)
                    textSize = 16f
                    setLineSpacing(0f, 1.18f)
                    setTextColor(getColor(R.color.text))
                    setTextIsSelectable(false)
                    if (card.childCount > 0) setPadding(0, dp(12), 0, 0)
                }
                card.addView(text)
            } else {
                val width = resources.displayMetrics.widthPixels - dp(56)
                val height = (width.toFloat() * block.height / block.width).toInt().coerceAtMost(dp(560))
                val image = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    contentDescription = "Фото статьи"
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
                        .apply { topMargin = dp(12) }
                }
                card.addView(image)
                PhotoStore.into(this, block.name, image)
            }
        }
        val time = TextView(this).apply {
            text = entryTime(entry.createdAt) + if (entry.updatedAt != entry.createdAt) " · изменено" else ""
            gravity = Gravity.END
            textSize = 12f
            setTextColor(getColor(R.color.text_muted))
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(time)
        return card
    }

    private fun openEntry(id: Long) {
        startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_ID, id))
    }

    private fun confirmDelete(entry: DiaryEntry) {
        AlertDialog.Builder(this)
            .setTitle("Удалить статью?")
            .setMessage(dayShort(entry.day))
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                Api.deleteEntry(this, entry.id) { result ->
                    result.onSuccess {
                        entries.removeAll { it.id == entry.id }
                        render()
                        Toast.makeText(this, "Запись удалена", Toast.LENGTH_SHORT).show()
                    }
                    result.onFailure {
                        Toast.makeText(this, it.message ?: "Не удалось удалить", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }
}
