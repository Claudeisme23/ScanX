package com.scanx.app

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

/** Reorder, rotate, delete or extract pages. Nothing changes on disk until Done (or Extract). */
class PagesActivity : LockedActivity() {

    companion object {
        const val EXTRA_ID = "scan_id"
    }

    private class Item(val file: File, var turns: Int = 0, var selected: Boolean = false)

    private val io = Executors.newSingleThreadExecutor()
    private val thumbs = LruCache<String, Bitmap>(60)
    private val items = mutableListOf<Item>()
    private var scan: Scan? = null
    private var dirty = false
    private var busy = false
    private lateinit var adapter: Adapter
    private lateinit var header: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pages)
        header = findViewById(R.id.header)
        adapter = Adapter()
        val grid = findViewById<RecyclerView>(R.id.grid)
        grid.layoutManager = GridLayoutManager(this, 3)
        grid.adapter = adapter

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.START or ItemTouchHelper.END, 0
        ) {
            override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
                val a = from.bindingAdapterPosition
                val b = to.bindingAdapterPosition
                if (a < 0 || b < 0) return false
                Collections.swap(items, a, b)
                adapter.notifyItemMoved(a, b)
                dirty = true
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                adapter.notifyDataSetChanged() // refresh page numbers
            }
        }).attachToRecyclerView(grid)

        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        Motion.press(findViewById(R.id.backBtn), findViewById(R.id.rotateBtn), findViewById(R.id.deleteBtn),
            findViewById(R.id.extractBtn), findViewById(R.id.splitBtn), findViewById(R.id.doneBtn))
        findViewById<Button>(R.id.rotateBtn).setOnClickListener { rotate() }
        findViewById<Button>(R.id.deleteBtn).setOnClickListener { delete() }
        findViewById<Button>(R.id.extractBtn).setOnClickListener { extract() }
        findViewById<Button>(R.id.splitBtn).setOnClickListener { split() }
        findViewById<Button>(R.id.doneBtn).setOnClickListener { done() }

        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        background({ ScanStore.get(this, id) ?: throw IllegalStateException() }) { s ->
            scan = s
            items.addAll(s.pages.map { Item(it) })
            adapter.notifyDataSetChanged()
            grid.scheduleLayoutAnimation()
            updateHeader()
        }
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
                    busy = false
                    Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun selected() = items.filter { it.selected }.ifEmpty { items }

    private fun updateHeader() {
        val n = items.count { it.selected }
        header.text = if (n > 0) getString(R.string.selected_count, n) else getString(R.string.pages_title)
    }

    /** Rotates the selected pages (or all, with none selected) a quarter turn clockwise. */
    private fun rotate() {
        selected().forEach { it.turns = (it.turns + 1) % 4 }
        dirty = true
        adapter.notifyDataSetChanged()
    }

    private fun delete() {
        val chosen = items.filter { it.selected }
        if (chosen.isEmpty()) return
        if (chosen.size == items.size) {
            Toast.makeText(this, R.string.keep_one_page, Toast.LENGTH_SHORT).show()
            return
        }
        items.removeAll(chosen)
        dirty = true
        adapter.notifyDataSetChanged()
        updateHeader()
    }

    /** Applies rotation: rotated pages are re-encoded and read again; others keep their OCR. */
    private fun materialize(list: List<Item>, work: File): List<Pair<File, PageOcr>> {
        work.deleteRecursively()
        work.mkdirs()
        return list.mapIndexed { i, item ->
            if (item.turns == 0) {
                item.file to Ocr.forPage(item.file)
            } else {
                val src = Ocr.loadBitmap(item.file, 4000) ?: throw IllegalStateException()
                val m = Matrix().apply { postRotate(90f * item.turns) }
                val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
                src.recycle()
                val out = File(work, "p_$i.jpg")
                out.outputStream().use { rotated.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                val ocr = Ocr.recognize(rotated)
                rotated.recycle()
                out to ocr
            }
        }
    }

    private fun extract() {
        val chosen = items.filter { it.selected }
        if (chosen.isEmpty() || busy) return
        busy = true
        background({
            val pages = materialize(chosen, File(cacheDir, "extract"))
            ScanStore.create(this, pages).also { File(cacheDir, "extract").deleteRecursively() }
        }) {
            busy = false
            items.forEach { it.selected = false }
            adapter.notifyDataSetChanged()
            updateHeader()
            Toast.makeText(this, R.string.extracted, Toast.LENGTH_SHORT).show()
        }
    }

    /** Splits the scan: after each selected page, or into single pages. The first part stays as this scan. */
    private fun split() {
        if (busy || scan == null) return
        if (items.size < 2) {
            Toast.makeText(this, R.string.split_need_two, Toast.LENGTH_SHORT).show()
            return
        }
        val cuts = items.indices.filter { items[it].selected && it < items.size - 1 }.map { it + 1 }
        val choices = mutableListOf<Pair<String, List<Int>>>()
        if (cuts.isNotEmpty()) choices += getString(R.string.split_after_selected) to cuts
        choices += getString(R.string.split_each) to (1 until items.size).toList()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.split)
            .setItems(choices.map { it.first }.toTypedArray()) { _, which -> runSplit(choices[which].second) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runSplit(cuts: List<Int>) {
        val s = scan ?: return
        if (busy) return
        busy = true
        Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        background({
            val work = File(cacheDir, "split")
            val pages = materialize(items.toList(), work)
            val safe = pages.mapIndexed { i, (f, ocr) ->
                if (f.parentFile == s.dir) File(work, "keep_$i.jpg").also { f.copyTo(it, true) } to ocr else f to ocr
            }
            val bounds = listOf(0) + cuts.distinct().sorted() + listOf(safe.size)
            val parts = bounds.zipWithNext { a, b -> safe.subList(a, b) }.filter { it.isNotEmpty() }
            parts.drop(1).forEachIndexed { i, part ->
                var made = ScanStore.create(this, part, title = getString(R.string.split_title, s.title, i + 2))
                if (s.folder.isNotEmpty()) made = ScanStore.setFolder(made, s.folder)
                if (s.vault) ScanStore.setVault(made, true)
            }
            ScanStore.replacePages(this, s, parts.first())
            work.deleteRecursively()
            parts.size
        }) { n ->
            Toast.makeText(this, getString(R.string.split_done, n), Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun done() {
        val s = scan ?: return finish()
        if (!dirty) return finish()
        if (busy) return
        busy = true
        Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        background({
            val work = File(cacheDir, "pages")
            val pages = materialize(items.toList(), work)
            // Pages that live in the scan folder are moved by replacePages, so copy them out first.
            val safe = pages.mapIndexed { i, (f, ocr) ->
                if (f.parentFile == s.dir) File(work, "keep_$i.jpg").also { f.copyTo(it, true) } to ocr else f to ocr
            }
            ScanStore.replacePages(this, s, safe).also { work.deleteRecursively() }
        }) {
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun thumb(file: File, target: ImageView) {
        val key = file.path
        target.tag = key
        thumbs.get(key)?.let { target.setImageBitmap(it); return }
        target.setImageDrawable(null)
        Thumbs.pool.execute {
            val bmp = try { Thumbs.load(this, file, 400) } catch (e: Exception) { null } ?: return@execute
            runOnUiThread {
                thumbs.put(key, bmp)
                if (target.tag == key) target.setImageBitmap(bmp)
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val number: TextView = v.findViewById(R.id.number)
            val check: View = v.findViewById(R.id.check)
            val outline: View = v.findViewById(R.id.outline)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_page, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: Holder, position: Int) {
            val item = items[position]
            thumb(item.file, h.thumb)
            h.thumb.animate().rotation(90f * item.turns).setDuration(180).start()
            h.number.text = (position + 1).toString()
            h.check.visibility = if (item.selected) View.VISIBLE else View.GONE
            h.outline.visibility = if (item.selected) View.VISIBLE else View.GONE
            h.itemView.setOnClickListener {
                item.selected = !item.selected
                notifyItemChanged(h.bindingAdapterPosition)
                updateHeader()
            }
        }
    }
}
