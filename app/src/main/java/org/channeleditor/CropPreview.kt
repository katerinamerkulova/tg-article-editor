package org.channeleditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.min

/** The crop is stored in image-relative coordinates, not screen coordinates. */
internal class CropPreview(context: Context, private val bitmap: Bitmap) : View(context) {
    private val image = RectF()
    private val selection = RectF(0f, 0f, 1f, 1f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dp = resources.displayMetrics.density
    private var mode = 0
    private var previousX = 0f
    private var previousY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    init {
        contentDescription = "Область кадрирования фото"
        isClickable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val scale = min((w - 24 * dp).coerceAtLeast(1f) / bitmap.width,
            (h - 24 * dp).coerceAtLeast(1f) / bitmap.height)
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        image.set((w - width) / 2, (h - height) / 2, (w + width) / 2, (h + height) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val crop = frame()
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawBitmap(bitmap, null, image, paint)
        paint.color = 0xAA000000.toInt()
        canvas.drawRect(image.left, image.top, image.right, crop.top, paint)
        canvas.drawRect(image.left, crop.bottom, image.right, image.bottom, paint)
        canvas.drawRect(image.left, crop.top, crop.left, crop.bottom, paint)
        canvas.drawRect(crop.right, crop.top, image.right, crop.bottom, paint)
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * dp
        canvas.drawRect(crop, paint)
        paint.style = Paint.Style.FILL
        for (x in floatArrayOf(crop.left, crop.right)) {
            for (y in floatArrayOf(crop.top, crop.bottom)) canvas.drawCircle(x, y, 5 * dp, paint)
        }
    }

    private fun frame() = RectF(image.left + selection.left * image.width(),
        image.top + selection.top * image.height(), image.left + selection.right * image.width(),
        image.top + selection.bottom * image.height())

    fun crop(): RectF = RectF(selection)

    fun reset() {
        selection.set(0f, 0f, 1f, 1f)
        invalidate()
    }

    fun square() {
        val w = min(1f, bitmap.height.toFloat() / bitmap.width)
        val h = min(1f, bitmap.width.toFloat() / bitmap.height)
        selection.set((1 - w) / 2, (1 - h) / 2, (1 + w) / 2, (1 + h) / 2)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (image.isEmpty) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val r = frame()
                val hit = 24 * dp
                val x = event.x
                val y = event.y
                mode = when {
                    abs(x - r.left) <= hit && abs(y - r.top) <= hit -> TOP_LEFT
                    abs(x - r.right) <= hit && abs(y - r.top) <= hit -> TOP_RIGHT
                    abs(x - r.left) <= hit && abs(y - r.bottom) <= hit -> BOTTOM_LEFT
                    abs(x - r.right) <= hit && abs(y - r.bottom) <= hit -> BOTTOM_RIGHT
                    r.contains(x, y) -> MOVE
                    else -> 0
                }
                if (mode == 0) return false
                previousX = event.x
                previousY = event.y
                downX = event.x
                downY = event.y
                moved = false
                parent.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == 0) return false
                if (!moved && maxOf(abs(event.x - downX), abs(event.y - downY)) < 4 * dp) return true
                moved = true
                val dx = (event.x - previousX) / image.width()
                val dy = (event.y - previousY) / image.height()
                previousX = event.x
                previousY = event.y
                val w = min(selection.width(), min(0.35f, 36 * dp / image.width()))
                val h = min(selection.height(), min(0.35f, 36 * dp / image.height()))
                if (mode == MOVE) {
                    selection.offset(dx.coerceIn(-selection.left, 1f - selection.right),
                        dy.coerceIn(-selection.top, 1f - selection.bottom))
                } else {
                    if (mode == TOP_LEFT || mode == BOTTOM_LEFT) {
                        selection.left = (selection.left + dx).coerceIn(0f, selection.right - w)
                    } else {
                        selection.right = (selection.right + dx).coerceIn(selection.left + w, 1f)
                    }
                    if (mode == TOP_LEFT || mode == TOP_RIGHT) {
                        selection.top = (selection.top + dy).coerceIn(0f, selection.bottom - h)
                    } else {
                        selection.bottom = (selection.bottom + dy).coerceIn(selection.top + h, 1f)
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode == 0) return false
                mode = 0
                parent.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP && !moved) performClick()
                return true
            }
        }
        return mode != 0
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private companion object {
        const val TOP_LEFT = 1
        const val TOP_RIGHT = 2
        const val BOTTOM_LEFT = 3
        const val BOTTOM_RIGHT = 4
        const val MOVE = 5
    }
}
