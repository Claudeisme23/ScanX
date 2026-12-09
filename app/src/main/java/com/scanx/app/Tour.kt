package com.scanx.app

import android.content.Context
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Three short screens on first launch: scan, edit, export. */
object Tour {
    private const val KEY = "tour_done"

    fun isDone(ctx: Context) = ctx.getSharedPreferences("scanx", Context.MODE_PRIVATE).getBoolean(KEY, false)

    private fun markDone(ctx: Context) =
        ctx.getSharedPreferences("scanx", Context.MODE_PRIVATE).edit().putBoolean(KEY, true).apply()

    fun show(a: AppCompatActivity) {
        val steps = listOf(
            Triple(R.drawable.m_scan, R.string.tour_scan_title, R.string.tour_scan_body),
            Triple(R.drawable.m_pen, R.string.tour_edit_title, R.string.tour_edit_body),
            Triple(R.drawable.m_share, R.string.tour_export_title, R.string.tour_export_body)
        )
        val dp = a.resources.displayMetrics.density
        val icon = ImageView(a).apply { setColorFilter(a.getColor(R.color.accent)) }
        val title = TextView(a).apply {
            textSize = 20f
            setTextColor(a.getColor(R.color.ink))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER
        }
        val body = TextView(a).apply {
            textSize = 15f
            setTextColor(a.getColor(R.color.ink_muted))
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
        }
        val dots = TextView(a).apply {
            gravity = Gravity.CENTER
            setTextColor(a.getColor(R.color.accent))
            letterSpacing = 0.3f
        }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((28 * dp).toInt(), (28 * dp).toInt(), (28 * dp).toInt(), (8 * dp).toInt())
            addView(icon, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
            addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (16 * dp).toInt() })
            addView(body, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
            addView(dots, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (18 * dp).toInt() })
        }
        var step = 0
        lateinit var dialog: AlertDialog
        fun render() {
            val (ic, t, b) = steps[step]
            icon.setImageResource(ic)
            title.setText(t)
            body.setText(b)
            dots.text = steps.indices.joinToString(" ") { if (it == step) "●" else "○" }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setText(if (step == steps.lastIndex) R.string.tour_done else R.string.tour_next)
        }
        dialog = MaterialAlertDialogBuilder(a)
            .setView(box)
            .setPositiveButton(R.string.tour_next, null)
            .setNegativeButton(R.string.tour_skip) { _, _ -> markDone(a) }
            .setCancelable(false)
            .create()
        dialog.setOnShowListener {
            render()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (step == steps.lastIndex) {
                    markDone(a)
                    dialog.dismiss()
                } else {
                    step++
                    render()
                }
            }
        }
        dialog.show()
    }
}
