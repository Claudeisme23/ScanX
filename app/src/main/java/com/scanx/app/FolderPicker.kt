package com.scanx.app

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Pick an existing folder, none, or create one. Calls [onPick] with the folder name ("" = none). */
object FolderPicker {
    fun show(ctx: Context, existing: List<String>, current: String, onPick: (String) -> Unit) {
        val defaults = listOf("Receipts", "School", "Contracts")
        val names = (existing + defaults).distinct()
        val labels = (listOf(ctx.getString(R.string.no_folder)) + names + ctx.getString(R.string.new_folder)).toTypedArray()
        val checked = if (current.isEmpty()) 0 else names.indexOf(current).let { if (it < 0) -1 else it + 1 }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.move_to_folder)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> onPick("")
                    labels.size - 1 -> askName(ctx, onPick)
                    else -> onPick(names[which - 1])
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askName(ctx: Context, onPick: (String) -> Unit) {
        val dp = ctx.resources.displayMetrics.density
        val input = EditText(ctx).apply {
            setHint(R.string.folder_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val box = LinearLayout(ctx).apply {
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(input, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.new_folder)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = input.text.toString().trim().take(30)
                if (name.isNotEmpty()) onPick(name)
            }
            .show()
        input.requestFocus()
    }
}
