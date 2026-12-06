package com.scanx.app

import android.content.Context
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator

/** Shared motion: one easing curve, short durations, and nothing when the system turns animations off. */
object Motion {
    /** Material's standard "emphasized" ease: quick out of the gate, long gentle landing. */
    val ease = PathInterpolator(0.2f, 0f, 0f, 1f)

    fun reduced(ctx: Context): Boolean = try {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (_: Exception) { false }

    /** A slight press-in on touch, released with a soft spring. Never consumes the touch. */
    fun press(vararg views: View?) {
        views.filterNotNull().forEach { v ->
            v.setOnTouchListener { view, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        view.animate().scaleX(1f).scaleY(1f).setDuration(220)
                            .setInterpolator(OvershootInterpolator(3f)).start()
                }
                false
            }
        }
    }

    /** Fades and slides a bar in from below instead of popping it. */
    fun reveal(v: View, show: Boolean) {
        val shown = v.visibility == View.VISIBLE
        if (show == shown && v.animation == null) {
            if (show) { v.alpha = 1f; v.translationY = 0f }
            return
        }
        val lift = 16f * v.resources.displayMetrics.density
        v.animate().cancel()
        if (show) {
            v.visibility = View.VISIBLE
            v.alpha = 0f
            v.translationY = lift
            v.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(ease).withEndAction(null).start()
        } else {
            v.animate().alpha(0f).translationY(lift).setDuration(180).setInterpolator(ease)
                .withEndAction { v.visibility = View.GONE; v.alpha = 1f; v.translationY = 0f }.start()
        }
    }

    /** Fades a view in or out (empty states, hints). */
    fun fade(v: View, show: Boolean) {
        if (show == (v.visibility == View.VISIBLE)) return
        v.animate().cancel()
        if (show) {
            v.alpha = 0f
            v.visibility = View.VISIBLE
            v.animate().alpha(1f).setDuration(220).start()
        } else {
            v.animate().alpha(0f).setDuration(150).withEndAction { v.visibility = View.GONE; v.alpha = 1f }.start()
        }
    }
}
