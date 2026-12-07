package com.scanx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/** One mark on a page, in fractions of the page width and height so it maps onto any size. */
sealed class Mark {
    data class Stroke(val highlight: Boolean, val points: MutableList<PointF>) : Mark()
    /** [at] is the start of the baseline; [size] is the text height as a fraction of the page height (0 = default). */
    data class Label(val text: String, val at: PointF, val size: Float = 0f) : Mark()
}

/** Shows a page and records highlights, pen strokes and text labels on it. */
class AnnotateView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    enum class Tool { HIGHLIGHT, PEN, TEXT }

    var tool = Tool.HIGHLIGHT
    var page: Bitmap? = null
        set(value) { field = value; invalidate() }
    var marks: MutableList<Mark> = mutableListOf()
        set(value) { field = value; invalidate() }
    /** Called with the tapped spot when the Text tool is used. */
    var onTextTap: ((PointF) -> Unit)? = null
    /** Called when a placed label is tapped (not dragged) with the Text tool. */
    var onLabelTap: ((Mark.Label) -> Unit)? = null

    /** The label under a point in page-area pixels, the most recent first, with a finger-sized margin. */
    private fun hitLabel(x: Float, y: Float): Mark.Label? {
        val w = fit.width()
        val h = fit.height()
        val paint = Paint()
        val pad = 10 * resources.displayMetrics.density
        return marks.asReversed().filterIsInstance<Mark.Label>().firstOrNull { m ->
            paint.textSize = textSizeFor(m, w, h)
            val left = m.at.x * w
            val base = m.at.y * h
            val r = RectF(left - pad, base - paint.textSize - pad, left + paint.measureText(m.text) + pad, base + paint.textSize * 0.3f + pad)
            r.contains(x, y)
        }
    }

    private val fit = RectF()
    private var live: Mark.Stroke? = null
    private var dragging: Mark.Label? = null
    private var dragFrom = PointF()
    private var downAt = PointF()
    private var moved = false

    private fun layoutFit() {
        val b = page ?: return
        val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s
        val h = b.height * s
        fit.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        val b = page ?: return
        layoutFit()
        canvas.drawBitmap(b, null, fit, Paint(Paint.FILTER_BITMAP_FLAG))
        canvas.save()
        canvas.translate(fit.left, fit.top)
        draw(canvas, marks, fit.width(), fit.height())
        canvas.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (page == null || fit.width() <= 0f) return false
        val p = PointF(((e.x - fit.left) / fit.width()).coerceIn(0f, 1f), ((e.y - fit.top) / fit.height()).coerceIn(0f, 1f))
        if (tool == Tool.TEXT) {
            // Tap an empty spot to type; drag a placed label to line it up with the form.
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = PointF(e.x, e.y)
                    moved = false
                    dragging = hitLabel(e.x - fit.left, e.y - fit.top)
                    dragging?.let {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        dragFrom = PointF(it.at.x - p.x, it.at.y - p.y)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val slop = 8 * resources.displayMetrics.density
                    if (Math.hypot((e.x - downAt.x).toDouble(), (e.y - downAt.y).toDouble()) > slop) moved = true
                    dragging?.let {
                        if (moved) {
                            it.at.set((p.x + dragFrom.x).coerceIn(0f, 1f), (p.y + dragFrom.y).coerceIn(0f, 1f))
                            invalidate()
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val d = dragging
                    if (d == null && !moved) onTextTap?.invoke(p)
                    else if (d != null && !moved) onLabelTap?.invoke(d)
                    dragging = null
                }
                MotionEvent.ACTION_CANCEL -> dragging = null
            }
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                live = Mark.Stroke(tool == Tool.HIGHLIGHT, mutableListOf(p)).also { marks.add(it) }
            }
            MotionEvent.ACTION_MOVE -> live?.points?.add(p)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> live = null
        }
        invalidate()
        return true
    }

    companion object {
        fun textSizeFor(m: Mark.Label, w: Float, h: Float) =
            if (m.size > 0f) (m.size * h).coerceIn(w * 0.012f, w * 0.08f) else w * 0.032f

        /** Draws [marks] onto a canvas whose page area is [w] by [h]. Used on screen and when saving. */
        fun draw(canvas: Canvas, marks: List<Mark>, w: Float, h: Float) {
            val hl = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.SQUARE
                strokeJoin = Paint.Join.ROUND
                color = 0x66FFE600
                strokeWidth = w * 0.028f
            }
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = 0xFF1D4ED8.toInt()
                strokeWidth = w * 0.004f
            }
            val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF1D4ED8.toInt()
            }
            for (m in marks) when (m) {
                is Mark.Stroke -> {
                    val path = Path()
                    m.points.forEachIndexed { i, p ->
                        if (i == 0) path.moveTo(p.x * w, p.y * h) else path.lineTo(p.x * w, p.y * h)
                    }
                    if (m.points.size == 1) path.lineTo(m.points[0].x * w + 0.5f, m.points[0].y * h)
                    canvas.drawPath(path, if (m.highlight) hl else pen)
                }
                is Mark.Label -> {
                    txt.textSize = textSizeFor(m, w, h)
                    canvas.drawText(m.text, m.at.x * w, m.at.y * h, txt)
                }
            }
        }
    }
}
