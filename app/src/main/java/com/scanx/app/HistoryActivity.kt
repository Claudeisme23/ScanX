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
        // Vault scans are found by title only, so their text never shows in search.
        val haystack = (if (scan.vault) scan.title else scan.title + "\n" + text).lowercase(Locale.getDefault())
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
    private lateinit var compareBtn: Button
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
        compareBtn = findViewById(R.id.compareBtn)
        compareBtn.setOnClickListener { compare() }
        onBackPressedDispatcher.addCallback(this, exitSelection)

        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        Motion.press(findViewById(R.id.backBtn), findViewById(R.id.cancelSelect), mergeBtn, compareBtn)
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
            val first = all.isEmpty()
            all = entries
            selection.retainAll(entries.map { it.scan.id }.toSet())
            buildFolderChips()
            applyFilter()
            updateSelectionUi()
            if (first) findViewById<RecyclerView>(R.id.list).scheduleLayoutAnimation()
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
        Motion.fade(empty, shown.isEmpty())
        empty.setText(if (all.isEmpty()) R.string.history_empty else R.string.no_results)
    }

    /** A short piece of the text around the search match. */
    private fun snippet(e: Entry): String? {
        if (query.isEmpty() || e.scan.vault) return null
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
        Motion.reveal(selectionBar, n > 0)
        header.text = if (n > 0) getString(R.string.selected_count, n) else getString(R.string.history)
        mergeBtn.text = getString(R.string.merge_count, n)
        mergeBtn.isEnabled = n >= 2
        mergeBtn.alpha = if (n >= 2) 1f else 0.5f
        compareBtn.visibility = if (n == 2) View.VISIBLE else View.GONE
    }

    /** Joins the selected scans, in the order they were tapped, into one new scan. */
    private fun merge() {
        if (selection.size < 2) {
            Toast.makeText(this, R.string.merge_need_two, Toast.LENGTH_SHORT).show()
            return
        }
        val chosen = selection.mapNotNull { id -> all.firstOrNull { it.scan.id == id } }
        unlockVault(chosen.map { it.scan }) { doMerge(chosen) }
    }

    private fun doMerge(chosen: List<Entry>) {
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

    /** Vault scans ask for the fingerprint, face or screen lock every time. */
    private fun unlockVault(scans: List<Scan>, then: () -> Unit) {
        if (scans.none { it.vault }) return then()
        if (!Lock.canUse(this)) {
            Toast.makeText(this, R.string.lock_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        Lock.prompt(this, getString(R.string.vault_unlock)) { ok -> if (ok) then() }
    }

    private fun toggleVault(scan: Scan) {
        if (!Lock.canUse(this)) {
            Toast.makeText(this, R.string.lock_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        Lock.prompt(this, getString(R.string.vault_unlock)) { ok ->
            if (!ok) return@prompt
            background({ ScanStore.setVault(scan, !scan.vault) }) {
                Toast.makeText(this, if (it.vault) R.string.vault_added else R.string.vault_removed, Toast.LENGTH_SHORT).show()
                thumbs.evictAll()
                load()
            }
        }
    }

    // ---- Compare two scans ----

    private fun compare() {
        val chosen = selection.mapNotNull { id -> all.firstOrNull { it.scan.id == id } }.sortedBy { it.scan.date }
        if (chosen.size != 2) return
        unlockVault(chosen.map { it.scan }) {
            background({ Diff.lines(chosen[0].text, chosen[1].text) }) { diff -> showDiff(chosen[0].scan, chosen[1].scan, diff) }
        }
    }

    private fun showDiff(older: Scan, newer: Scan, diff: List<Diff.Line>) {
        val changes = diff.count { it.op != ' ' }
        if (changes == 0) {
            Toast.makeText(this, R.string.compare_same, Toast.LENGTH_SHORT).show()
            return
        }
        val add = getColor(R.color.diff_add)
        val del = getColor(R.color.diff_del)
        val muted = getColor(R.color.ink_muted)
        val sb = android.text.SpannableStringBuilder()
        diff.forEach { line ->
            val start = sb.length
            sb.append(when (line.op) { '+' -> "+ "; '-' -> "− "; else -> "  " }).append(line.text).append('\n')
            val end = sb.length
            when (line.op) {
                '+' -> sb.setSpan(android.text.style.ForegroundColorSpan(add), start, end, 0)
                '-' -> {
                    sb.setSpan(android.text.style.ForegroundColorSpan(del), start, end, 0)
                    sb.setSpan(android.text.style.StrikethroughSpan(), start + 2, end - 1, 0)
                }
                else -> sb.setSpan(android.text.style.ForegroundColorSpan(muted), start, end, 0)
            }
        }
        val view = TextView(this).apply {
            text = sb
            textSize = 14f
            setTextIsSelectable(true)
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(resources.getQuantityString(R.plurals.compare_changes, changes, changes))
            .setMessage(getString(R.string.compare_legend, older.title, newer.title))
            .setView(android.widget.ScrollView(this).apply { addView(view) })
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun open(scan: Scan) {
        if (scan.vault) {
            unlockVault(listOf(scan)) { finishWith(scan) }
            return
        }
        finishWith(scan)
    }

    private fun finishWith(scan: Scan) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_ID, scan.id))
        finish()
    }

    private fun showMenu(anchor: View, scan: Scan) {
        if (scan.vault) unlockVault(listOf(scan)) { showMenuNow(anchor, scan) } else showMenuNow(anchor, scan)
    }

    private fun showMenuNow(anchor: View, scan: Scan) {
        val popup = PopupMenu(this, anchor)
        listOf(R.string.rename, R.string.move_to_folder, R.string.vault_add, R.string.share, R.string.delete)
            .forEachIndexed { i, res -> popup.menu.add(0, res, i, if (res == R.string.vault_add && scan.vault) R.string.vault_remove else res) }
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                R.string.rename -> promptText(R.string.rename, scan.title) { t ->
                    background({ ScanStore.rename(scan, t) }) { load() }
                }
                R.string.move_to_folder -> chooseFolder(scan)
                R.string.vault_add -> toggleVault(scan)
                R.string.share -> share(scan)
                R.string.delete -> confirmDelete(scan)
            }
            true
        }
        try {
            val icons = mapOf(R.string.rename to R.drawable.m_rename, R.string.move_to_folder to R.drawable.m_folder,
                R.string.vault_add to R.drawable.m_vault, R.string.share to R.drawable.m_share, R.string.delete to R.drawable.m_trash)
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
                background({ ScanStore.delete(this, scan) }) {
                    load()
                    com.google.android.material.snackbar.Snackbar
                        .make(findViewById(android.R.id.content), R.string.moved_to_trash, 6000)
                        .setAction(R.string.undo) {
                            background({ Trash.list(this).firstOrNull { it.scan.id == scan.id }?.let { Trash.restore(this, it.scan) } }) { load() }
                        }
                        .show()
                }
            }
            .show()
    }

    private fun thumbFor(scan: Scan, target: ImageView) {
        val key = scan.id + ":" + (scan.pages.firstOrNull()?.lastModified() ?: 0)
        target.tag = key
        if (scan.vault) {
            target.scaleType = ImageView.ScaleType.CENTER
            target.imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.ink_muted))
            target.setImageResource(R.drawable.m_vault)
            return
        }
        target.scaleType = ImageView.ScaleType.CENTER_CROP
        target.imageTintList = null
        thumbs.get(key)?.let { target.setImageBitmap(it); return }
        target.setImageDrawable(null)
        Thumbs.pool.execute {
            val bmp = try {
                scan.pages.firstOrNull()?.let { Thumbs.load(this, it, 300) }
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
            if (scan.vault) meta = getString(R.string.page_tag, getString(R.string.vault), meta)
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
