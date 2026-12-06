package com.scanx.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors

/** Saved scans, newest first: tap to open, menu to rename, share or delete. */
class HistoryActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_ID = "open_id"
    }

    private val io = Executors.newSingleThreadExecutor()
    private val thumbs = LruCache<String, Bitmap>(40)
    private val adapter = Adapter()
    private lateinit var empty: TextView
    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        empty = findViewById(R.id.empty)
        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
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
        background({ ScanStore.list(this) }) { scans ->
            adapter.submit(scans)
            empty.visibility = if (scans.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun open(scan: Scan) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_ID, scan.id))
        finish()
    }

    private fun showMenu(anchor: View, scan: Scan) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, R.string.rename, 0, R.string.rename)
        popup.menu.add(0, R.string.share, 1, R.string.share)
        popup.menu.add(0, R.string.delete, 2, R.string.delete)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                R.string.rename -> rename(scan)
                R.string.share -> share(scan)
                R.string.delete -> confirmDelete(scan)
            }
            true
        }
        popup.show()
    }

    private fun rename(scan: Scan) {
        val input = EditText(this).apply {
            setText(scan.title)
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val box = LinearLayout(this).apply {
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(input, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val title = input.text.toString().trim()
                if (title.isNotEmpty()) background({ ScanStore.rename(scan, title) }) { load() }
            }
            .show()
        input.requestFocus()
    }

    private fun share(scan: Scan) {
        background({ ScanStore.text(scan) }) { text ->
            try {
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
        target.tag = scan.id
        thumbs.get(scan.id)?.let { target.setImageBitmap(it); return }
        target.setImageDrawable(null)
        io.execute {
            val bmp = try {
                scan.pages.firstOrNull()?.let { file ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 240) sample *= 2
                    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            } catch (e: Exception) {
                null
            } ?: return@execute
            runOnUiThread {
                thumbs.put(scan.id, bmp)
                if (target.tag == scan.id) target.setImageBitmap(bmp)
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        private var items: List<Scan> = emptyList()

        fun submit(list: List<Scan>) {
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
            val scan = items[position]
            holder.title.text = scan.title
            val date = DateUtils.getRelativeTimeSpanString(scan.date, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            val pages = resources.getQuantityString(R.plurals.pages, scan.pageCount, scan.pageCount)
            holder.meta.text = getString(R.string.page_tag, date, pages)
            thumbFor(scan, holder.thumb)
            holder.itemView.setOnClickListener { open(scan) }
            holder.menu.setOnClickListener { showMenu(it, scan) }
        }
    }
}
