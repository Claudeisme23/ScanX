package com.scanx.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * A page you can pinch to zoom (up to 5x), double-tap to zoom in and out, and drag when zoomed.
 * While zoomed it keeps horizontal drags for itself, unless the page edge is reached, so the
 * pager around it still swipes to the next page.
 */
class ZoomImageView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) :
    AppCompatImageView(ctx, attrs) {

    var onTap: (() -> Unit)? = null

    private val base = Matrix()
    private val user = Matrix()
    private val shown = Matrix()
    private val values = FloatArray(9)
    private var scale = 1f
    private val maxScale = 5f

    init { scaleType = ScaleType.MATRIX }

    val isZoomed get() = scale > 1.01f

    fun reset() {
        user.reset()
        scale = 1f
        apply()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        fit()
    }

    override fun setImageBitmap(bm: android.graphics.Bitmap?) {
        super.setImageBitmap(bm)
        fit()
    }

    /** Fits the whole page in the view, centred. */
    private fun fit() {
        val d = drawable ?: return
        if (width == 0 || height == 0 || d.intrinsicWidth <= 0) return
        base.setRectToRect(
            RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()),
            RectF(0f, 0f, width.toFloat(), height.toFloat()),
            Matrix.ScaleToFit.CENTER
        )
        reset()
    }

    private fun apply() {
        clamp()
        shown.set(base)
        shown.postConcat(user)
        imageMatrix = shown
    }

    private fun contentRect(): RectF {
        val d = drawable ?: return RectF()
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        val m = Matrix(base).apply { postConcat(user) }
        m.mapRect(r)
        return r
    }

    /** Keeps the page from sliding off screen: centred when smaller than the view, edge-bound when larger. */
    private fun clamp() {
        val r = RectF(0f, 0f, (drawable?.intrinsicWidth ?: 0).toFloat(), (drawable?.intrinsicHeight ?: 0).toFloat())
        val m = Matrix(base).apply { postConcat(user) }
        m.mapRect(r)
        var dx = 0f
        var dy = 0f
        if (r.width() <= width) dx = (width - r.width()) / 2f - r.left
        else if (r.left > 0) dx = -r.left
        else if (r.right < width) dx = width - r.right
        if (r.height() <= height) dy = (height - r.height()) / 2f - r.top
        else if (r.top > 0) dy = -r.top
        else if (r.bottom < height) dy = height - r.bottom
        user.postTranslate(dx, dy)
    }

    private fun zoomBy(factor: Float, fx: Float, fy: Float) {
        val target = (scale * factor).coerceIn(1f, maxScale)
        val f = target / scale
        scale = target
        user.postScale(f, f, fx, fy)
        apply()
    }

    private fun animateTo(target: Float, fx: Float, fy: Float) {
        val start = scale
        android.animation.ValueAnimator.ofFloat(start, target).apply {
            duration = if (Motion.reduced(context)) 0 else 240
            interpolator = Motion.ease
            addUpdateListener { zoomBy((it.animatedValue as Float) / scale, fx, fy) }
            start()
        }
    }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (isZoomed) animateTo(1f, e.x, e.y) else animateTo(2.5f, e.x, e.y)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!isZoomed) return false
            user.postTranslate(-dx, -dy)
            apply()
            return true
        }
    })

    private var lastX = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x
                parent?.requestDisallowInterceptTouchEvent(isZoomed)
            }
            MotionEvent.ACTION_POINTER_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_MOVE -> {
                val keep = if (e.pointerCount > 1 || scaler.isInProgress) true
                else if (isZoomed) {
                    // Pushing past an edge the page already touches hands the swipe to the pager.
                    val r = contentRect()
                    val dx = e.x - lastX
                    !((dx > 0 && r.left >= -1f) || (dx < 0 && r.right <= width + 1f))
                } else false
                parent?.requestDisallowInterceptTouchEvent(keep)
                lastX = e.x
            }
        }
        return true
    }

    override fun canScrollHorizontally(direction: Int): Boolean {
        if (!isZoomed) return false
        val r = contentRect()
        return if (direction < 0) r.left < -1f else r.right > width + 1f
    }
}
