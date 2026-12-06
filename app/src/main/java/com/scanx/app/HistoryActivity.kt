package com.scanx.app

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import java.util.concurrent.Executors

/** Saved scans, newest first: search, filter by folder, open, rename, move, share, delete, merge. */
class HistoryActivity : LockedActivity() {

    companion object {
        const val EXTRA_OPEN_ID = "open_id"
    }

    private class Entry(val scan: Scan, val text: String) {
        val haystack = (scan.title + "\n" + text).lowercase(Locale.getDefault())
    }

    private val io = Executors.newSingleThreadExecutor()
    private val thumbs = LruCache<String, Bitmap>(40)
    private val adapter = Adapter()
    private var all: List<Entry> = emptyList()
    private var query = ""
    private var folder = "" // "" = all
    private val selection = linkedSetOf<String>() // keeps tap order for merging

    private lateinit var empty: TextView
    private lateinit var header: TextView
    private lateinit var folderScroll: View
    private lateinit var folders: ChipGroup
    private lateinit var selectionBar: View
    private lateinit var mergeBtn: Button
    private val dp get() = resources.displayMetrics.density

    private val exitSelection = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = clearSelection()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        empty = findViewById(R.id.empty)
        header = findViewById(R.id.header)
        folderScroll = findViewById(R.id.folderScroll)
        folders = findViewById(R.id.folders)
        selectionBar = findViewById(R.id.selectionBar)
        mergeBtn = findViewById(R.id.mergeBtn)
        onBackPressedDispatcher.addCallback(this, exitSelection)

        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.cancelSelect).setOnClickListener { clearSelection() }
        mergeBtn.setOnClickListener { merge() }
        findViewById<EditText>(R.id.search).doAfterTextChanged {
            query = it?.toString()?.trim()?.lowercase(Locale.getDefault()).orEmpty()
            applyFilter()
        }
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@HistoryActivity)
            adapter = this@HistoryActivity.adapter
        }
        load()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun <T> background(work: () -> T, done: (T) -> Unit) {
        io.execute {
            val outcome = try { Result.success(work()) } catch (e: Throwable) { Result.failure(e) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.onSuccess(done).onFailure {
                    Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun load() {
        background({ ScanStore.list(this).map { Entry(it, ScanStore.text(it)) } }) { entries ->
            all = entries
            selection.retainAll(entries.map { it.scan.id }.toSet())
            buildFolderChips()
            applyFilter()
            updateSelectionUi()
        }
    }

    private fun folderNames() = all.map { it.scan.folder }.filter { it.isNotEmpty() }.distinct().sorted()

    /** Folder chips appear only once at least one folder exists. */
    private fun buildFolderChips() {
        val names = folderNames()
        if (folder.isNotEmpty() && folder !in names) folder = ""
        folders.setOnCheckedStateChangeListener(null)
        folders.removeAllViews()
        folderScroll.visibility = if (names.isEmpty()) View.GONE else View.VISIBLE
        if (names.isEmpty()) return
        (listOf("") + names).forEach { name ->
            val chip = Chip(this).apply {
                text = if (name.isEmpty()) getString(R.string.all) else name
                isCheckable = true
                isCheckedIconVisible = false
                tag = name
                id = View.generateViewId()
            }
            folders.addView(chip)
            if (name == folder) chip.isChecked = true
        }
        folders.setOnCheckedStateChangeListener { group, ids ->
            folder = ids.firstOrNull()?.let { group.findViewById<Chip>(it)?.tag as? String }.orEmpty()
            applyFilter()
        }
    }

    private fun applyFilter() {
        val shown = all.filter { e ->
            (folder.isEmpty() || e.scan.folder == folder) && (query.isEmpty() || e.haystack.contains(query))
        }
        adapter.submit(shown)
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.setText(if (all.isEmpty()) R.string.history_empty else R.string.no_results)
    }

    /** A short piece of the text around the search match. */
    private fun snippet(e: Entry): String? {
        if (query.isEmpty()) return null
        val lower = e.text.lowercase(Locale.getDefault())
        val at = lower.indexOf(query)
        if (at < 0) return null
        val start = (at - 24).coerceAtLeast(0)
        val end = (at + query.length + 40).coerceAtMost(e.text.length)
        val piece = e.text.substring(start, end).replace(Regex("\\s+"), " ").trim()
        return (if (start > 0) "…" else "") + piece + (if (end < e.text.length) "…" else "")
    }

    // ---- Selection & merge ----

    private fun toggle(scan: Scan) {
        if (!selection.remove(scan.id)) selection.add(scan.id)
        adapter.notifyDataSetChanged()
        updateSelectionUi()
    }

    private fun clearSelection() {
        selection.clear()
        adapter.notifyDataSetChanged()
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        val n = selection.size
        exitSelection.isEnabled = n > 0
        selectionBar.visibility = if (n > 0) View.VISIBLE else View.GONE
        header.text = if (n > 0) getString(R.string.selected_count, n) else getString(R.string.history)
        mergeBtn.text = getString(R.string.merge_count, n)
        mergeBtn.isEnabled = n >= 2
        mergeBtn.alpha = if (n >= 2) 1f else 0.5f
    }

    /** Joins the selected scans, in the order they were tapped, into one new scan. */
    private fun merge() {
        if (selection.size < 2) {
            Toast.makeText(this, R.string.merge_need_two, Toast.LENGTH_SHORT).show()
            return
        }
        val chosen = selection.mapNotNull { id -> all.firstOrNull { it.scan.id == id } }
        mergeBtn.isEnabled = false
        background({
            val pages = chosen.flatMap { e -> e.scan.pages.map { it to Ocr.forPage(it) } }
            val text = chosen.map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
            ScanStore.create(this, pages, text)
        }) {
            Toast.makeText(this, R.string.merged, Toast.LENGTH_SHORT).show()
            selection.clear()
            load()
        }
    }

    // ---- Item actions ----

    private fun open(scan: Scan) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_ID, scan.id))
        finish()
    }

    private fun showMenu(anchor: View, scan: Scan) {
        val popup = PopupMenu(this, anchor)
        listOf(R.string.rename, R.string.move_to_folder, R.string.share, R.string.delete)
            .forEachIndexed { i, res -> popup.menu.add(0, res, i, res) }
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                R.string.rename -> promptText(R.string.rename, scan.title) { t ->
                    background({ ScanStore.rename(scan, t) }) { load() }
                }
                R.string.move_to_folder -> chooseFolder(scan)
                R.string.share -> share(scan)
                R.string.delete -> confirmDelete(scan)
            }
            true
        }
        try {
            val icons = mapOf(R.string.rename to R.drawable.m_rename, R.string.move_to_folder to R.drawable.m_folder,
                R.string.share to R.drawable.m_share, R.string.delete to R.drawable.m_trash)
            val tint = android.content.res.ColorStateList.valueOf(getColor(R.color.ink))
            for (i in 0 until popup.menu.size()) {
                val item = popup.menu.getItem(i)
                icons[item.itemId]?.let { item.setIcon(it); item.iconTintList = tint }
            }
            popup.setForceShowIcon(true)
        } catch (_: Exception) {
        }
        popup.show()
    }

    private fun promptText(titleRes: Int, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val box = LinearLayout(this).apply {
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(input, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) onOk(value)
            }
            .show()
        input.requestFocus()
    }

    private fun chooseFolder(scan: Scan) {
        FolderPicker.show(this, folderNames(), scan.folder) { chosen ->
            background({ ScanStore.setFolder(scan, chosen) }) { load() }
        }
    }

    private fun share(scan: Scan) {
        background({ ScanStore.text(scan) }) { text ->
            try {
                Lock.expectingReturn = true
                startActivity(Intent.createChooser(Exporter.sharePdfIntent(this, scan.pdf, scan.title, text), null))
            } catch (e: Exception) {
                Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmDelete(scan: Scan) {
        MaterialAlertDialogBuilder(this)
            .setTitle(scan.title)
            .setMessage(R.string.delete_confirm)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                background({ ScanStore.delete(scan) }) {
                    thumbs.remove(scan.id)
                    load()
                }
            }
            .show()
    }

    private fun thumbFor(scan: Scan, target: ImageView) {
        val key = scan.id + ":" + (scan.pages.firstOrNull()?.lastModified() ?: 0)
        target.tag = key
        thumbs.get(key)?.let { target.setImageBitmap(it); return }
        target.setImageDrawable(null)
        io.execute {
            val bmp = try {
                scan.pages.firstOrNull()?.let { Ocr.loadBitmap(it, 300) }
            } catch (e: Exception) {
                null
            } ?: return@execute
            runOnUiThread {
                thumbs.put(key, bmp)
                if (target.tag == key) target.setImageBitmap(bmp)
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        private var items: List<Entry> = emptyList()

        fun submit(list: List<Entry>) {
            items = list
            notifyDataSetChanged()
        }

        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val title: TextView = v.findViewById(R.id.title)
            val meta: TextView = v.findViewById(R.id.meta)
            val menu: Button = v.findViewById(R.id.menuBtn)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_scan, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = items[position]
            val scan = entry.scan
            holder.title.text = scan.title
            val date = DateUtils.getRelativeTimeSpanString(scan.date, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            val pages = resources.getQuantityString(R.plurals.pages, scan.pageCount, scan.pageCount)
            var meta = getString(R.string.page_tag, date, pages)
            if (scan.folder.isNotEmpty() && folder.isEmpty()) meta = getString(R.string.page_tag, meta, scan.folder)
            holder.meta.text = snippet(entry) ?: meta
            thumbFor(scan, holder.thumb)

            val selected = scan.id in selection
            holder.itemView.isActivated = selected
            holder.itemView.alpha = if (selection.isNotEmpty() && !selected) 0.6f else 1f
            holder.itemView.foreground = if (selected) getDrawable(R.drawable.bg_selected)
            else obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).run {
                getDrawable(0).also { recycle() }
            }
            holder.menu.visibility = if (selection.isEmpty()) View.VISIBLE else View.INVISIBLE

            holder.itemView.setOnClickListener { if (selection.isEmpty()) open(scan) else toggle(scan) }
            holder.itemView.setOnLongClickListener { toggle(scan); true }
            holder.menu.setOnClickListener { showMenu(it, scan) }
        }
    }
}
