package com.scanx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/** A plain drawing surface for a signature in dark ink. */
class SignaturePad(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#14141A")
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var lastX = 0f
    private var lastY = 0f

    val isEmpty get() = path.isEmpty

    fun clear() {
        path.reset()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(path, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                path.moveTo(e.x, e.y)
                path.lineTo(e.x + 0.1f, e.y)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.historySize) smoothTo(e.getHistoricalX(i), e.getHistoricalY(i))
                smoothTo(e.x, e.y)
            }
        }
        lastX = e.x
        lastY = e.y
        invalidate()
        return true
    }

    private fun smoothTo(x: Float, y: Float) {
        path.quadTo(lastX, lastY, (x + lastX) / 2, (y + lastY) / 2)
        lastX = x
        lastY = y
    }

    /** The strokes cropped to their bounds, on a transparent background. */
    fun export(): Bitmap? {
        if (path.isEmpty) return null
        val bounds = RectF()
        path.computeBounds(bounds, true)
        val pad = paint.strokeWidth * 2
        bounds.inset(-pad, -pad)
        val w = bounds.width().toInt().coerceAtLeast(1)
        val h = bounds.height().toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.translate(-bounds.left, -bounds.top)
        c.drawPath(path, paint)
        return bmp
    }
}
