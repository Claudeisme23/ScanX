package com.scanx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/** Shows a photo with four corner handles the user drags onto the page edges. Corners are in 0..1 image coordinates. */
class CropView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val dp = resources.displayMetrics.density
    private var bitmap: Bitmap? = null
    private val box = RectF()
    var corners: MutableList<PointF> = PageDetect.fallback().toMutableList()
        private set
    private var active = -1

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f * dp; color = ctx.getColor(R.color.accent)
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f * dp; color = ctx.getColor(R.color.accent)
    }
    private val scrim = Paint().apply { color = 0x88000000.toInt() }
    private val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun show(bmp: Bitmap, quad: List<PointF>) {
        bitmap = bmp
        corners = quad.map { PointF(it.x, it.y) }.toMutableList()
        contentDescription = context.getString(R.string.cam_adjust)
        requestLayout(); invalidate()
    }

    fun clear() { bitmap = null; invalidate() }

    private fun layoutBox() {
        val b = bitmap ?: return
        val pad = 24 * dp
        val aw = width - 2 * pad; val ah = height - 2 * pad
        if (aw <= 0 || ah <= 0) return
        val s = minOf(aw / b.width, ah / b.height)
        val w = b.width * s; val h = b.height * s
        box.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    private fun toView(p: PointF) = PointF(box.left + p.x * box.width(), box.top + p.y * box.height())

    override fun onDraw(c: Canvas) {
        val b = bitmap ?: return
        layoutBox()
        c.drawBitmap(b, null, box, imgPaint)
        val pts = corners.map { toView(it) }
        val quad = Path().apply { moveTo(pts[0].x, pts[0].y); pts.drop(1).forEach { lineTo(it.x, it.y) }; close() }
        val outside = Path().apply { addRect(box, Path.Direction.CW); addPath(quad); fillType = Path.FillType.EVEN_ODD }
        c.drawPath(outside, scrim)
        c.drawPath(quad, linePaint)
        pts.forEachIndexed { i, p ->
            val r = (if (i == active) 15 else 12) * dp
            c.drawCircle(p.x, p.y, r, handleFill)
            c.drawCircle(p.x, p.y, r, handleRing)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (bitmap == null || box.width() <= 0f) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val reach = 40 * dp
                active = corners.indices.minByOrNull { val p = toView(corners[it]); kotlin.math.hypot(p.x - e.x, p.y - e.y) }
                    ?.takeIf { val p = toView(corners[it]); kotlin.math.hypot(p.x - e.x, p.y - e.y) < reach } ?: -1
                if (active >= 0) parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return active >= 0
            }
            MotionEvent.ACTION_MOVE -> if (active >= 0) {
                corners[active] = PointF(((e.x - box.left) / box.width()).coerceIn(0f, 1f), ((e.y - box.top) / box.height()).coerceIn(0f, 1f))
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { active = -1; invalidate() }
        }
        return true
    }
}
