package com.scanx.app

import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.concurrent.Executors

/** Full-screen pages: swipe between them, pinch or double-tap to zoom, tap to show or hide the bar. */
class ViewerActivity : LockedActivity() {

    companion object {
        const val EXTRA_ID = "scan_id"
        const val EXTRA_PAGE = "page"
    }

    private val io = Executors.newFixedThreadPool(2)
    private var pages: List<File> = emptyList()
    private lateinit var count: TextView
    private lateinit var bar: View
    private var barShown = true
    private var page = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        count = findViewById(R.id.viewerCount)
        bar = findViewById(R.id.bar)
        findViewById<View>(R.id.closeBtn).setOnClickListener { finish() }
        Motion.press(findViewById(R.id.closeBtn))
        page = savedInstanceState?.getInt(EXTRA_PAGE) ?: intent.getIntExtra(EXTRA_PAGE, 0)

        val pager = findViewById<RecyclerView>(R.id.pager)
        val lm = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        pager.layoutManager = lm
        PagerSnapHelper().attachToRecyclerView(pager)
        pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state != RecyclerView.SCROLL_STATE_IDLE) return
                val p = lm.findFirstCompletelyVisibleItemPosition()
                if (p >= 0 && p != page) {
                    page = p
                    updateCount()
                    // Leaving a page puts its zoom back, so it opens fitted next time.
                    for (i in 0 until rv.childCount) {
                        val child = rv.getChildAt(i)
                        if (rv.getChildAdapterPosition(child) != p) (child as? ZoomImageView)?.reset()
                    }
                }
            }
        })

        val id = intent.getStringExtra(EXTRA_ID)
        io.execute {
            val scan = try { id?.let { ScanStore.get(this, it) } } catch (_: Exception) { null }
            runOnUiThread {
                if (scan == null || scan.pages.isEmpty()) { finish(); return@runOnUiThread }
                pages = scan.pages
                findViewById<TextView>(R.id.viewerTitle).text = scan.title
                page = page.coerceIn(0, pages.size - 1)
                pager.adapter = Adapter()
                lm.scrollToPosition(page)
                updateCount()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXTRA_PAGE, page)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun updateCount() {
        count.text = if (pages.size > 1) getString(R.string.page_count, page + 1, pages.size) else ""
    }

    /** Tap: hide the bar and system bars for a clean page, tap again to bring them back. */
    private fun toggleBars() {
        barShown = !barShown
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (barShown) {
            controller.show(WindowInsetsCompat.Type.systemBars())
            bar.visibility = View.VISIBLE
            bar.animate().alpha(1f).setDuration(180).start()
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            bar.animate().alpha(0f).setDuration(180).withEndAction { bar.visibility = View.GONE }.start()
        }
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = pages.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = ZoomImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                contentDescription = getString(R.string.preview_desc)
                onTap = { toggleBars() }
            }
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val view = holder.itemView as ZoomImageView
            val file = pages[position]
            view.tag = file.path
            view.setImageDrawable(null)
            io.execute {
                // Sharp enough to read small print at full zoom, but bounded for memory.
                val bmp: Bitmap? = try { Ocr.loadBitmap(file, 2400) } catch (_: Throwable) { null }
                runOnUiThread { if (view.tag == file.path && bmp != null) view.setImageBitmap(bmp) }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            (holder.itemView as ZoomImageView).setImageDrawable(null)
        }
    }
}
