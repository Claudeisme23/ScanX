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
    data class Label(val text: String, val at: PointF) : Mark()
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

    private val fit = RectF()
    private var live: Mark.Stroke? = null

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
            if (e.action == MotionEvent.ACTION_UP) onTextTap?.invoke(p)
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
                textSize = w * 0.032f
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
                is Mark.Label -> canvas.drawText(m.text, m.at.x * w, m.at.y * h, txt)
            }
        }
    }
}
