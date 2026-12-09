package com.scanx.app

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/** The bottom sheets (New scan, Export) and their option tiles. */
object Sheets {
    fun open(activity: Activity, layout: Int): Pair<BottomSheetDialog, View> {
        val view = LayoutInflater.from(activity).inflate(layout, null)
        val dialog = BottomSheetDialog(activity)
        dialog.setContentView(view)
        dialog.setOnShowListener {
            // The sheet draws its own rounded background.
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            dialog.behavior.skipCollapsed = true
        }
        return dialog to view
    }

    /** A bordered tile with a title and an optional second line, filling one grid column. */
    fun option(activity: Activity, grid: GridLayout, title: String, sub: String?, centered: Boolean): View {
        val dp = activity.resources.displayMetrics.density
        val tile = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (centered) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
            background = activity.getDrawable(R.drawable.bg_option)
            isClickable = true
            isFocusable = true
            foreground = activity.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                .run { getDrawable(0).also { recycle() } }
            val pad = (16 * dp).toInt()
            setPadding(pad, (14 * dp).toInt(), pad, (14 * dp).toInt())
            minimumHeight = ((if (sub == null) 62 else 96) * dp).toInt()
        }
        tile.addView(TextView(activity).apply {
            text = title
            textSize = 18f
            setTextColor(activity.getColor(R.color.ink))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = if (centered) Gravity.CENTER else Gravity.START
        })
        if (sub != null) tile.addView(TextView(activity).apply {
            text = sub
            textSize = 14f
            setTextColor(activity.getColor(R.color.ink_muted))
            gravity = if (centered) Gravity.CENTER else Gravity.START
            setPadding(0, (4 * dp).toInt(), 0, 0)
        })
        val m = (5 * dp).toInt()
        grid.addView(tile, GridLayout.LayoutParams(
            GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)
        ).apply { width = 0; setMargins(m, m, m, m) })
        Motion.press(tile)
        return tile
    }

    /** Marks one of a group as chosen: accent outline and tint. */
    fun choose(options: List<View>, chosen: View) {
        options.forEach {
            it.background = it.context.getDrawable(if (it === chosen) R.drawable.bg_option_on else R.drawable.bg_option)
        }
    }

    /** The Page/Text style switch: the chosen half gets the raised background. */
    fun segment(buttons: List<com.google.android.material.button.MaterialButton>, chosen: Int) {
        buttons.forEachIndexed { i, b ->
            val on = i == chosen
            b.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (on) b.context.getColor(R.color.segment_on) else Color.TRANSPARENT
            )
            b.setTextColor(b.context.getColor(if (on) R.color.ink else R.color.ink_muted))
        }
    }
}
