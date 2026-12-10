package org.channeleditor

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.LocalDate
import java.util.Calendar
import java.util.concurrent.atomic.AtomicInteger

class EditorActivity : Activity() {
    private sealed interface Row {
        data class Text(
            var text: Editable,
            var selectionStart: Int = 0,
            var selectionEnd: Int = 0,
            var view: SelectionEditText? = null,
        ) : Row

        data class Photo(
            val name: String, val width: Int, val height: Int, val bitmap: Bitmap,
            val canCrop: Boolean = true,
        ) : Row
    }

    private class SelectionEditText(context: Context) : EditText(context) {
        var selectionListener: ((Int, Int) -> Unit)? = null
        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            selectionListener?.invoke(selStart, selEnd)
        }
    }

    private lateinit var container: LinearLayout
    private lateinit var draftButton: Button
    private lateinit var saveButton: Button
    private var draftTarget: Prefs.TelegramTarget? = null
    private lateinit var attach: Button
    private lateinit var compression: TextView
    private lateinit var status: TextView
    private val rows = mutableListOf<Row>()
    private var activeTextRow = 0
    private var entryId = 0L
    private var day = LocalDate.now().toString()
    private var populated = false
    private lateinit var heading: EditText
    private data class Revision(val title: String, val date: String, val parts: List<ContentBlock>)
    private val past = ArrayDeque<Revision>()
    private val future = ArrayDeque<Revision>()
    private val pictures = mutableMapOf<String, Row.Photo>()
    private val held = mutableSetOf<String>()
    private var baseline: Revision? = null
    private var restoring = false
    private val checkpoint = Runnable { record() }

    private fun snapshot() = Revision(heading.text.toString(), day, rows.map {
        when (it) {
            is Row.Text -> ContentMapper.fromText(it.text) ?: ContentBlock("text", it.text.toString())
            is Row.Photo -> {
                pictures[it.name] = it
                if (held.add(it.name)) LocalDiaryStore.get(applicationContext).retain(it.name)
                ContentBlock("photo", name = it.name, width = it.width, height = it.height)
            }
        }
    })

    private fun record(reset: Boolean = false) {
        timer.removeCallbacks(checkpoint)
        if (!populated || restoring || isDestroyed || isFinishing) return
        val now = snapshot()
        val previous = baseline
        if (!reset && previous != null && previous != now) {
            past.addLast(previous)
            if (past.size > 40) past.removeFirst()
            future.clear()
        }
        baseline = now
        val used = (past + future + now).flatMap { it.parts }.filter { it.type == "photo" }.map { it.name }.toSet()
        val expired = held - used
        if (expired.isNotEmpty()) {
            pictures.keys.removeAll(expired)
            held.removeAll(expired)
            Api.releasePhotos(applicationContext, expired)
        }
        showStats()
    }

    private fun changed(typing: Boolean = false) {
        if (!populated || restoring) return
        dirty = true
        timer.removeCallbacks(checkpoint)
        if (typing) {
            findViewById<Button>(R.id.undo).isEnabled = true
            findViewById<Button>(R.id.redo).isEnabled = false
            timer.postDelayed(checkpoint, 400)
        } else record()
    }

    private fun showStats() {
        findViewById<Button>(R.id.undo).isEnabled = past.isNotEmpty()
        findViewById<Button>(R.id.redo).isEnabled = future.isNotEmpty()
        val rev = baseline ?: return
        findViewById<TextView>(R.id.stats).text = ArticleStats.label(rev.title + "\n" + rev.parts.joinToString("\n") { it.text })
    }

    private fun rewind(back: Boolean) {
        if (!populated || pendingPhotos > 0) return
        record()
        val source = if (back) past else future
        if (source.isEmpty()) return
        (if (back) future else past).addLast(baseline!!)
        val rev = source.removeLast()
        restoring = true
        heading.setText(rev.title)
        day = rev.date
        updateDate()
        rows.clear()
        rev.parts.forEach { block ->
            rows += if (block.type == "photo") pictures.getValue(block.name) else Row.Text(ContentMapper.text(block))
        }
        activeTextRow = rows.indexOfFirst { it is Row.Text }.coerceAtLeast(0)
        renderRows()
        restoring = false
        baseline = rev
        showStats()
        dirty = true
        status.text = if (back) "Изменение отменено" else "Изменение повторено"
    }

    private val timer = android.os.Handler(android.os.Looper.getMainLooper())
    private val autosave = Runnable {
        if (dirty && !isFinishing && !isDestroyed && !saving && !sharing && pendingPhotos == 0)
            save(automatic = true)
    }
    private var dirty = false
        set(value) {
            field = value
            timer.removeCallbacks(autosave)
            if (value) timer.postDelayed(autosave, 1000)
        }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong(EXTRA_ID, entryId)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        if (!isFinishing) autosave.run()
        super.onPause()
    }

    override fun onDestroy() {
        timer.removeCallbacks(autosave)
        timer.removeCallbacks(checkpoint)
        Api.releasePhotos(applicationContext, held.toSet())
        super.onDestroy()
    }

    private var saving = false
    private var sharing = false
    private var pendingPhotos = 0
    private var pickStart = 0
    private var pickEnd = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)
        entryId = savedInstanceState?.getLong(EXTRA_ID) ?: intent.getLongExtra(EXTRA_ID, 0)
        container = findViewById(R.id.editorContainer)
        draftButton = findViewById(R.id.btnSend)
        saveButton = findViewById(R.id.btnSaveEntry)
        attach = findViewById(R.id.btnAttach)
        compression = findViewById(R.id.txtCompression)
        status = findViewById(R.id.txtEditorStatus)
        findViewById<TextView>(R.id.txtTitle).text = if (entryId == 0L) "Новая статья" else "Статья"
        findViewById<Button>(R.id.btnBack).setOnClickListener { onBackPressed() }
        findViewById<Button>(R.id.btnDelete).setOnClickListener { confirmDelete() }
        findViewById<Button>(R.id.btnDate).setOnClickListener { chooseDate() }
        findViewById<Button>(R.id.undo).setOnClickListener { rewind(true) }
        findViewById<Button>(R.id.redo).setOnClickListener { rewind(false) }
        heading = findViewById(R.id.articleHeading)
        heading.isEnabled = entryId == 0L
        heading.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { if (populated) changed(typing = true) }
        })
        attach.setOnClickListener { choosePhotos() }
        saveButton.setOnClickListener { save() }
        findViewById<Button>(R.id.btnBot).setOnClickListener { save(openBot = true) }
        draftButton.setOnClickListener { save(openDraft = true) }
        draftButton.setOnLongClickListener { shareEntry(); true }
        findViewById<Button>(R.id.btnPreview).setOnClickListener { preview() }
        findViewById<Button>(R.id.btnSubheading).setOnClickListener { formatParagraph("subheading") }
        findViewById<Button>(R.id.btnQuote).setOnClickListener { formatParagraph("quote") }
        findViewById<Button>(R.id.btnLink).setOnClickListener { link() }
        bindStyle(R.id.btnBold, "bold")
        bindStyle(R.id.btnItalic, "italic")
        bindStyle(R.id.btnMono, "mono")
        bindStyle(R.id.btnStrike, "strike")
        bindStyle(R.id.btnUnderline, "underline")
        updateDate()
        if (entryId == 0L) {
            populated = true
            rows += Row.Text(SpannableStringBuilder())
            renderRows()
            record(true)
            heading.requestFocus()
            updateButtons()
        } else {
            status.text = "Загрузка статьи..."
            loadEntry()
        }
    }

    private fun loadEntry() {
        Api.getEntry(this, entryId) { result ->
            result.onFailure {
                status.text = it.message ?: "Не удалось загрузить статью"
                compression.text = "Закройте и попробуйте ещё раз"
            }
            result.onSuccess { entry ->
                day = entry.day
                updateDate()
                val photos = entry.blocks.filter { it.type == "photo" }
                if (photos.isEmpty()) {
                    populate(entry, emptyMap())
                    return@onSuccess
                }
                val left = AtomicInteger(photos.size)
                val bitmaps = mutableMapOf<String, Bitmap>()
                var failed = false
                photos.forEach { block ->
                    PhotoStore.bitmap(this, block.name) { photo ->
                        photo.onSuccess { bitmaps[block.name] = it }
                        photo.onFailure { failed = true }
                        if (left.decrementAndGet() == 0) {
                            populate(entry, bitmaps)
                            if (failed) Toast.makeText(this, "Некоторые фото недоступны на этом телефоне", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun populate(entry: DiaryEntry, bitmaps: Map<String, Bitmap>) {
        rows.clear()
        val title = entry.blocks.firstOrNull()?.takeIf { it.heading && it.type == "text" }
        heading.setText(title?.text.orEmpty())
        heading.isEnabled = true
        entry.blocks.drop(if (title == null) 0 else 1).forEach { block ->
            if (block.type == "text") rows += Row.Text(ContentMapper.text(block))
            else rows += Row.Photo(
                name = block.name,
                width = block.width,
                height = block.height,
                bitmap = bitmaps[block.name] ?: placeholder(),
                canCrop = block.name in bitmaps,
            )
        }
        if (rows.isEmpty() || rows.last() !is Row.Text) rows += Row.Text(SpannableStringBuilder())
        activeTextRow = rows.indexOfLast { it is Row.Text }.coerceAtLeast(0)
        populated = true
        dirty = false
        findViewById<Button>(R.id.btnDelete).visibility = View.VISIBLE
        status.text = "Выделите текст и нажмите стиль. Фото встанет в позицию курсора."
        compression.text = "JPEG до 2048 px"
        renderRows()
        record(true)
        updateButtons()
    }

    private fun placeholder(): Bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.LTGRAY)
    }

    private fun renderRows(focusIndex: Int = -1, cursor: Int = -1) {
        container.removeAllViews()
        rows.forEachIndexed { index, row ->
            when (row) {
                is Row.Text -> addTextRow(row, index)
                is Row.Photo -> {
                    addPhotoRow(row, index)
                    val nextPhoto = rows.getOrNull(index + 1) as? Row.Photo
                    if (nextPhoto != null) addInterPhotoTextButton(row, nextPhoto)
                }
            }
        }
        if (focusIndex >= 0) {
            val row = rows.getOrNull(focusIndex) as? Row.Text
            row?.view?.post {
                row.view?.requestFocus()
                val position = cursor.coerceIn(0, row.text.length)
                row.view?.setSelection(position)
            }
        }
    }

    private fun addTextRow(row: Row.Text, index: Int) {
        val edit = SelectionEditText(this).apply {
            textSize = 17f
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.text_muted))
            hint = when {
                index == 0 -> "Начните писать статью…"
                rows.getOrNull(index - 1) is Row.Photo && rows.getOrNull(index + 1) is Row.Photo ->
                    "Текст между фото"
                else -> ""
            }
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            minHeight = if (rows.size == 1) dp(300) else dp(64)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        edit.setText(row.text, TextView.BufferType.EDITABLE)
        row.text = edit.text
        row.view = edit
        edit.selectionListener = { start, end ->
            row.selectionStart = start
            row.selectionEnd = end
            activeTextRow = index
        }
        edit.setOnFocusChangeListener { _, focused ->
            if (focused) activeTextRow = index
        }
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                row.text = s ?: SpannableStringBuilder()
                if (populated) changed(typing = true)
            }
        })
        container.addView(edit)
    }

    private fun addInterPhotoTextButton(previous: Row.Photo, next: Row.Photo) {
        container.addView(Button(this).apply {
            text = "+ Текст между фото"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER_HORIZONTAL }
            setOnClickListener {
                if (saving) return@setOnClickListener
                if (pendingPhotos > 0) {
                    Toast.makeText(this@EditorActivity, "Дождитесь сохранения фото", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val nextIndex = rows.indexOfFirst { it === next }
                if (nextIndex <= 0 || rows[nextIndex - 1] !== previous) return@setOnClickListener
                rows.add(nextIndex, Row.Text(SpannableStringBuilder()))
                activeTextRow = nextIndex
                renderRows(nextIndex, 0)
                val edit = (rows[nextIndex] as Row.Text).view ?: return@setOnClickListener
                edit.post {
                    if (edit.isFocused) {
                        val input = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        input.showSoftInput(edit, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }
        })
    }

    private fun addPhotoRow(row: Row.Photo, index: Int) {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        val availableWidth = resources.displayMetrics.widthPixels - dp(72)
        val imageHeight = (availableWidth.toFloat() * row.height / row.width).toInt()
            .coerceAtMost(dp(480)).coerceAtLeast(dp(80))
        val image = ImageView(this).apply {
            setImageBitmap(row.bitmap)
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = if (row.canCrop) "Фото статьи. Кадрировать" else "Фото статьи"
            if (row.canCrop) setOnClickListener { chooseCrop(row) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, imageHeight)
        }
        val frame = FrameLayout(this)
        frame.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, imageHeight))
        val delete = Button(this).apply {
            text = "×"
            contentDescription = "Удалить фото"
            textSize = 24f
            setPadding(0, 0, 0, 0)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_photo_delete)
            setOnClickListener {
                if (saving || rows.getOrNull(index) !== row) return@setOnClickListener
                AlertDialog.Builder(this@EditorActivity)
                    .setTitle("Удалить фото из статьи?")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить") { _, _ ->
                        val currentIndex = rows.indexOfFirst { it === row }
                        if (!saving && currentIndex >= 0) deletePhoto(currentIndex)
                    }
                    .show()
            }
        }
        frame.addView(delete, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(4)
            marginEnd = dp(4)
        })
        wrapper.addView(frame)
        val moves = LinearLayout(this)
        listOf(-1 to "↑ Выше", 1 to "↓ Ниже").forEach { (step, label) ->
            moves.addView(Button(this).apply {
                text = label
                isAllCaps = false
                isEnabled = index + step in rows.indices
                setOnClickListener { if (rows.getOrNull(index) === row) movePhoto(index, step) }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        wrapper.addView(moves)
        container.addView(wrapper)
    }

    private fun chooseCrop(row: Row.Photo) {
        if (saving || pendingPhotos > 0) return
        val preview = CropPreview(this, row.bitmap)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@EditorActivity).apply {
                text = "Потяните за угол рамки или сдвиньте её. Можно выбрать квадрат."
                setPadding(dp(20), 0, dp(20), dp(6))
            })
            val height = minOf(dp(360), (resources.displayMetrics.heightPixels * 0.43f).toInt())
            addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
            addView(LinearLayout(this@EditorActivity).apply {
                gravity = Gravity.CENTER
                addView(Button(this@EditorActivity).apply {
                    text = "Квадрат"
                    setOnClickListener { preview.square() }
                })
                addView(Button(this@EditorActivity).apply {
                    text = "Сбросить"
                    setOnClickListener { preview.reset() }
                })
            })
        }
        AlertDialog.Builder(this)
            .setTitle("Кадрировать фото")
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Применить") { _, _ ->
                val crop = preview.crop()
                if (crop != RectF(0f, 0f, 1f, 1f)) cropPhoto(row, crop)
            }
            .show()
    }

    private fun cropPhoto(row: Row.Photo, crop: RectF) {
        if (saving || pendingPhotos > 0 || rows.none { it === row }) return
        pendingPhotos++
        updateButtons()
        compression.text = "Кадрирование фото…"
        PhotoCompressor.cropAsync(this, row.name, crop) { compressed ->
            if (isDestroyed) return@cropAsync
            compressed.onFailure {
                pendingPhotos--
                compression.text = it.message ?: "Не удалось кадрировать фото"
                updateButtons()
            }
            compressed.onSuccess { photo ->
                PhotoStore.decodeLocal(photo.file) { preview ->
                    if (isDestroyed) return@decodeLocal
                    preview.onFailure {
                        pendingPhotos--
                        compression.text = it.message ?: "Не удалось подготовить фото"
                        updateButtons()
                    }
                    preview.onSuccess { bitmap ->
                        Api.uploadPhoto(this, photo.file) { uploaded ->
                            if (isDestroyed) return@uploadPhoto
                            pendingPhotos--
                            uploaded.onFailure { compression.text = it.message ?: "Не удалось сохранить фото на телефоне" }
                            uploaded.onSuccess {
                                val index = rows.indexOfFirst { it === row }
                                if (index >= 0) {
                                    rows[index] = Row.Photo(photo.file.name, photo.width, photo.height, bitmap)
                                    changed()
                                    renderRows(activeTextRow.coerceAtLeast(0))
                                    compression.text = "Фото кадрировано"
                                }
                            }
                            updateButtons()
                        }
                    }
                }
            }
        }
    }

    private fun preview() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }
        fun paragraph(value: CharSequence, size: Float) {
            if (value.isBlank()) return
            page.addView(TextView(this).apply {
                text = value
                textSize = size
                setTextColor(getColor(R.color.text))
                setLineSpacing(0f, 1.18f)
                setPadding(0, dp(8), 0, dp(8))
            })
        }
        paragraph(heading.text.toString(), 25f)
        rows.forEach { row ->
            when (row) {
                is Row.Text -> paragraph(SpannableStringBuilder(row.text), 17f)
                is Row.Photo -> page.addView(ImageView(this).apply {
                    setImageBitmap(row.bitmap)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        if (page.childCount == 0) paragraph("Добавьте текст или фото.", 17f)
        AlertDialog.Builder(this).setTitle("Предпросмотр на телефоне")
            .setView(ScrollView(this).apply { addView(page) })
            .setPositiveButton("К редактированию", null).show()
    }

    private fun formatParagraph(kind: String) {
        record()
        val row = rows.getOrNull(activeTextRow) as? Row.Text ?: return
        val t = row.text
        val pos = minOf(row.selectionStart, row.selectionEnd).coerceIn(0, t.length)
        val a = t.lastIndexOf('\n', pos - 1) + 1
        val last = (maxOf(row.selectionStart, row.selectionEnd) - 1).coerceIn(pos, t.length)
        val b = t.indexOf('\n', last).let { if (it < 0) t.length else it }
        if (a == b) {
            status.text = "Поставьте курсор в нужный абзац."
            return
        }
        val other = if (kind == "quote") "subheading" else "quote"
        ContentMapper.clearStyle(t, a, b, other)
        ContentMapper.toggleStyle(t, a, b, kind)
        changed()
    }

    private fun link() {
        record()
        val row = rows.getOrNull(activeTextRow) as? Row.Text ?: return
        val a = minOf(row.selectionStart, row.selectionEnd)
        val b = maxOf(row.selectionStart, row.selectionEnd)
        if (a < 0 || a >= b || b > row.text.length) {
            status.text = "Выделите слова, которые станут ссылкой."
            return
        }
        val field = EditText(this).apply {
            hint = "https://example.org"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(row.text.getSpans(a, b, android.text.style.URLSpan::class.java).firstOrNull()?.url.orEmpty())
        }
        val dialog = AlertDialog.Builder(this).setTitle("Ссылка").setView(field)
            .setNegativeButton("Отмена", null)
            .setNeutralButton("Убрать") { _, _ -> ContentMapper.setLink(row.text, a, b, ""); changed() }
            .setPositiveButton("Готово", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val url = field.text.toString().trim()
            if (!ContentMapper.safeLink(url)) field.error = "Введите полный адрес с https:// или http://"
            else {
                ContentMapper.setLink(row.text, a, b, url)
                changed()
                dialog.dismiss()
            }
        }
    }

    private fun movePhoto(index: Int, step: Int) {
        record()
        if (pendingPhotos > 0 || index + step !in rows.indices || rows[index] !is Row.Photo) return
        val adjacent = rows[index + step] as? Row.Text
        if (adjacent != null && adjacent.text.isBlank()) {
            status.text = "В этом направлении пока нет текста."
            return
        }
        java.util.Collections.swap(rows, index, index + step)
        if (rows.last() is Row.Photo) rows += Row.Text(SpannableStringBuilder())
        activeTextRow = rows.indexOfFirst { it is Row.Text }
        changed()
        renderRows()
        container.post {
            val view = container.getChildAt(index + step) ?: return@post
            view.requestRectangleOnScreen(android.graphics.Rect(0, 0, view.width, dp(80)))
        }
    }

    private fun bindStyle(buttonId: Int, type: String) {
        findViewById<Button>(buttonId).setOnClickListener {
            record()
            val row = rows.getOrNull(activeTextRow) as? Row.Text ?: return@setOnClickListener
            val start = minOf(row.selectionStart, row.selectionEnd)
            val end = maxOf(row.selectionStart, row.selectionEnd)
            if (start < 0 || end > row.text.length || start == end) {
                Toast.makeText(this, "Сначала выделите текст", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ContentMapper.toggleStyle(row.text, start, end, type)
            row.view?.setSelection(start, end)
            row.view?.invalidate()
            changed()
        }
    }

    private fun chooseDate() {
        record()
        if (!populated || saving) return
        val date = LocalDate.parse(day)
        DatePickerDialog(this, { _, year, month, dayOfMonth ->
            val value = LocalDate.of(year, month + 1, dayOfMonth).toString()
            if (value != day) {
                day = value
                changed()
                updateDate()
            }
        }, date.year, date.monthValue - 1, date.dayOfMonth).apply {
            datePicker.firstDayOfWeek = Calendar.MONDAY
        }.show()
    }

    override fun onResume() {
        super.onResume()
        draftTarget = runCatching { Prefs.telegramTarget(this) }.getOrNull()
        draftButton.contentDescription = draftTarget?.let { "Черновик Telegram в «${it.title}»" }
            ?: "Создать черновик статьи в Telegram"
        draftButton.tooltipText = "Долгое нажатие: обычная отправка"
    }

    private fun updateDate() {
        findViewById<Button>(R.id.btnDate).text = dayShort(day)
    }

    private fun choosePhotos() {
        record()
        val row = rows.getOrNull(activeTextRow) as? Row.Text ?: return
        pickStart = row.selectionStart.coerceIn(0, row.text.length)
        pickEnd = row.selectionEnd.coerceIn(0, row.text.length)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                type = "image/*"
                putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit())
            }
        } else {
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        startActivityForResult(intent, REQUEST_PHOTOS)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PHOTOS || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<android.net.Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) uris += clip.getItemAt(i).uri
        } ?: data.data?.let { uris += it }
        if (uris.isEmpty()) return
        pendingPhotos += uris.size
        updateButtons()
        uris.forEach { uri -> compressAndUpload(uri) }
    }

    private fun compressAndUpload(uri: android.net.Uri) {
        compression.text = "Подготовка фото: $pendingPhotos"
        PhotoCompressor.compressAsync(this, uri) { compressed ->
            compressed.onFailure {
                pendingPhotos--
                compression.text = it.message ?: "Не удалось сжать фото"
                updateButtons()
            }
            compressed.onSuccess { photo ->
                compression.text = "Фото ${photo.file.length() / 1024} КБ. Сохранение…"
                Api.uploadPhoto(this, photo.file) { uploaded ->
                    pendingPhotos--
                    uploaded.onSuccess {
                        insertPhoto(photo)
                        compression.text = "Фото ${photo.file.length() / 1024} КБ добавлено"
                    }
                    uploaded.onFailure {
                        compression.text = it.message ?: "Не удалось сохранить фото на телефоне"
                        Toast.makeText(this, compression.text, Toast.LENGTH_LONG).show()
                    }
                    updateButtons()
                }
            }
        }
    }

    private fun insertPhoto(photo: PhotoCompressor.CompressedPhoto) {
        val bitmap = BitmapFactory.decodeFile(photo.file.absolutePath) ?: return
        val rowIndex = activeTextRow.coerceIn(0, rows.lastIndex)
        val row = rows[rowIndex] as? Row.Text ?: return
        val start = minOf(pickStart, pickEnd).coerceIn(0, row.text.length)
        val end = maxOf(pickStart, pickEnd).coerceIn(0, row.text.length)
        val before = SpannableStringBuilder(row.text.subSequence(0, start))
        val after = SpannableStringBuilder(row.text.subSequence(end, row.text.length))
        val photoRow = Row.Photo(photo.file.name, photo.width, photo.height, bitmap)
        val textIndex: Int
        if (before.isEmpty()) {
            row.text = after
            rows.add(rowIndex, photoRow)
            textIndex = rowIndex + 1
        } else {
            row.text = before
            rows.add(rowIndex + 1, photoRow)
            rows.add(rowIndex + 2, Row.Text(after))
            textIndex = rowIndex + 2
        }
        activeTextRow = textIndex
        pickStart = 0
        pickEnd = 0
        changed()
        renderRows(textIndex, 0)
        findViewById<ScrollView>(R.id.editorScroll).post {
            findViewById<ScrollView>(R.id.editorScroll).fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun deletePhoto(index: Int) {
        record()
        rows.removeAt(index)
        var focusIndex = activeTextRow
        var cursor = 0
        if (index > 0 && index < rows.size) {
            val before = rows.getOrNull(index - 1) as? Row.Text
            val after = rows.getOrNull(index) as? Row.Text
            if (before != null && after != null) {
                cursor = before.text.length
                before.text.append(after.text)
                rows.removeAt(index)
                focusIndex = index - 1
            }
        }
        if (rows.none { it is Row.Text }) rows += Row.Text(SpannableStringBuilder())
        if (focusIndex !in rows.indices || rows[focusIndex] !is Row.Text) {
            focusIndex = rows.indexOfFirst { it is Row.Text }
        }
        activeTextRow = focusIndex
        changed()
        renderRows(focusIndex, cursor)
    }

    private fun currentBlocks(): List<ContentBlock> = listOfNotNull(
        heading.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
            ContentBlock("text", it, listOf(StyleEntity("bold", 0, it.length)), heading = true)
        }
    ) + rows.mapNotNull { row ->
        when (row) {
            is Row.Text -> ContentMapper.fromText(row.text)
            is Row.Photo -> ContentBlock("photo", name = row.name, width = row.width, height = row.height)
        }
    }

    private fun save(openDraft: Boolean = false, automatic: Boolean = false, openBot: Boolean = false) {
        if (!populated || saving || sharing) return
        if (pendingPhotos > 0) {
            Toast.makeText(this, "Дождитесь загрузки фото", Toast.LENGTH_SHORT).show()
            return
        }
        record()
        val blocks = currentBlocks()
        if (blocks.isEmpty()) {
            if (automatic) {
                status.text = "Пустая статья не сохраняется. Последняя непустая копия останется на телефоне."
                return
            }
            Toast.makeText(this, "Напишите текст или добавьте фото", Toast.LENGTH_SHORT).show()
            return
        }
        val entryDay = day
        val target = draftTarget.takeIf { openDraft }
        saving = true
        updateButtons()
        status.text = "Сохранение на телефоне…"
        Api.saveEntry(this, entryId, entryDay, blocks) { result ->
            if (isDestroyed || isFinishing) return@saveEntry
            saving = false
            result.onSuccess { saved ->
                entryId = saved.id
                intent.putExtra(EXTRA_ID, entryId)
                dirty = day != entryDay || currentBlocks() != blocks
                setResult(RESULT_OK)
                findViewById<Button>(R.id.btnDelete).visibility = View.VISIBLE
                updateButtons()
                if (dirty || pendingPhotos > 0) return@onSuccess
                if (automatic) {
                    findViewById<TextView>(R.id.txtTitle).text = "Статья"
                    status.text = "Сохранено на телефоне"
                } else if (openBot) {
                    status.text = "Статья сохранена на телефоне."
                    startActivity(android.content.Intent(this, BotActivity::class.java).putExtra("article", entryId))
                } else if (openDraft) {
                    findViewById<TextView>(R.id.txtTitle).text = "Статья"
                    findViewById<Button>(R.id.btnDelete).visibility = View.VISIBLE
                    status.text = "Статья сохранена на телефоне."
                    updateButtons()
                    TelegramArticleActivity.show(this, blocks, target)
                } else {
                    Toast.makeText(this, "Статья сохранена", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
            result.onFailure {
                updateButtons()
                timer.removeCallbacks(autosave)
                status.text = it.message ?: "Не удалось сохранить"
            }
        }
    }

    private fun shareEntry() {
        if (!populated || saving || sharing || pendingPhotos > 0) return
        val blocks = currentBlocks()
        val text = EntryShare.text(blocks)
        val photos = blocks.filter { it.type == "photo" }.map { it.name }
        if (text.isBlank() && photos.isEmpty()) {
            Toast.makeText(this, "Напишите текст или добавьте фото", Toast.LENGTH_SHORT).show()
            return
        }
        if (text.isNotBlank() && photos.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Что отправить?")
                .setMessage("В меню выберите Telegram, затем канал. Публикацию подтвердите в Telegram.")
                .setPositiveButton("Текст и фото") { _, _ -> shareDraft(text, photos) }
                .setNeutralButton("Только текст") { _, _ -> shareDraft(text, emptyList()) }
                .setNegativeButton("Отмена", null)
                .show()
        } else {
            shareDraft(text, photos)
        }
    }

    private fun shareDraft(text: String, photos: List<String>) {
        sharing = true
        updateButtons()
        status.text = "Подготовка статьи…"
        EntryShare.prepare(this, text, photos) { result ->
            if (isDestroyed || isFinishing) return@prepare
            sharing = false
            updateButtons()
            result.onSuccess { payload ->
                try {
                    startActivity(Intent.createChooser(payload, null))
                    status.text = "Канал и автора выберите в Telegram. Редактор сам ничего не отправляет."
                } catch (_: android.content.ActivityNotFoundException) {
                    status.text = "Нет приложения для отправки. Установите Telegram и попробуйте ещё раз."
                }
            }
            result.onFailure {
                status.text = if (text.isNotBlank() && photos.isNotEmpty())
                    "Не удалось подготовить фото. Попробуйте ещё раз или выберите «Только текст»."
                else "Не удалось подготовить статью. Проверьте подключение и попробуйте ещё раз."
            }
        }
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle("Удалить статью?")
            .setMessage("Статья будет удалена с телефона. Публикации и черновики в Telegram сохранятся.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                if (saving) return@setPositiveButton
                timer.removeCallbacks(autosave)
                saving = true
                updateButtons()
                Api.deleteEntry(this, entryId) { result ->
                    result.onSuccess {
                        dirty = false
                        setResult(RESULT_OK)
                        finish()
                    }
                    result.onFailure { saving = false; updateButtons(); status.text = it.message ?: "Не удалось удалить" }
                }
            }
            .show()
    }

    private fun updateButtons() {
        findViewById<Button>(R.id.btnDelete).isEnabled = !saving && pendingPhotos == 0
        if (dirty && !saving && !sharing && pendingPhotos == 0 && !isFinishing) {
            timer.removeCallbacks(autosave)
            timer.postDelayed(autosave, 1000)
        }
        findViewById<Button>(R.id.btnBot).isEnabled = populated && !saving && !sharing && pendingPhotos == 0
        draftButton.isEnabled = populated && !saving && !sharing && pendingPhotos == 0
        saveButton.isEnabled = populated && !saving && !sharing && pendingPhotos == 0
        attach.isEnabled = populated && !saving && !sharing && pendingPhotos == 0
        findViewById<Button>(R.id.btnDate).isEnabled = populated && !saving
    }

    override fun onBackPressed() {
        if (saving || pendingPhotos > 0) {
            status.text = "Дождитесь сохранения"
            return
        }
        if (!dirty) {
            super.onBackPressed()
        } else if (currentBlocks().isNotEmpty()) {
            save()
        } else {
            AlertDialog.Builder(this).setTitle("Выйти из пустой статьи?")
                .setMessage("Последняя сохранённая версия останется на телефоне.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Выйти") { _, _ -> dirty = false; finish() }.show()
        }
    }

    companion object {
        const val EXTRA_ID = "entry_id"
        private const val REQUEST_PHOTOS = 41
    }
}
