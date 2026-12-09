package com.scanx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/**
 * Continuous PDF pages, top to bottom. Pinch or double-tap to zoom: zooming widens the pages
 * and re-renders them sharp, so scrolling stays native speed in both directions.
 */
class PdfPagesView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : FrameLayout(ctx, attrs) {

    private val dp = resources.displayMetrics.density
    private val hScroll = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; overScrollMode = OVER_SCROLL_NEVER }
    val list = RecyclerView(ctx)
    private val lm = LinearLayoutManager(ctx)
    private val main = Handler(Looper.getMainLooper())
    private val renderer = Executors.newSingleThreadExecutor()
    private var pdf: PdfRenderer? = null
    private var fd: ParcelFileDescriptor? = null
    private var sizes: List<Pair<Int, Int>> = emptyList() // page size in points
    private var zoom = 1f
    private var pinching = false
    private var night = false
    private val gap get() = (8 * dp).toInt()

    var onPageChanged: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null
    var currentPage = 0
        private set

    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 5).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    init {
        list.layoutManager = lm
        list.itemAnimator = null
        list.adapter = Adapter()
        list.setPadding(0, gap, 0, gap)
        list.clipToPadding = false
        hScroll.addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(hScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val p = pageAtMiddle()
                if (p >= 0 && p != currentPage) { currentPage = p; onPageChanged?.invoke(p) }
            }
        })
    }

    /** Opens the document off the main thread; [done] gets null, or the error for a damaged or password-protected file. */
    fun open(descriptor: ParcelFileDescriptor, startPage: Int, done: (Throwable?) -> Unit) {
        renderer.execute {
            try {
                val r = PdfRenderer(descriptor)
                val s = (0 until r.pageCount).map { i -> val pg = r.openPage(i); try { pg.width to pg.height } finally { pg.close() } }
                pdf = r; fd = descriptor
                main.post {
                    sizes = s
                    list.adapter?.notifyDataSetChanged()
                    currentPage = startPage.coerceIn(0, (sizes.size - 1).coerceAtLeast(0))
                    lm.scrollToPositionWithOffset(currentPage, 0)
                    onPageChanged?.invoke(currentPage)
                    done(if (s.isEmpty()) IllegalStateException("empty") else null)
                }
            } catch (t: Throwable) {
                try { descriptor.close() } catch (_: Exception) {}
                main.post { done(t) }
            }
        }
    }

    val pageCount get() = sizes.size

    fun goTo(page: Int) {
        if (sizes.isEmpty()) return
        currentPage = page.coerceIn(0, sizes.size - 1)
        lm.scrollToPositionWithOffset(currentPage, 0)
        onPageChanged?.invoke(currentPage)
    }

    fun setNight(on: Boolean) {
        night = on
        setBackgroundColor(if (on) Color.parseColor("#0E0E11") else Color.TRANSPARENT)
        list.adapter?.notifyDataSetChanged()
    }

    fun close() {
        renderer.execute {
            try { pdf?.close() } catch (_: Exception) {}
            try { fd?.close() } catch (_: Exception) {}
            pdf = null; fd = null
        }
        cache.evictAll()
    }

    fun release() {
        close()
        renderer.shutdown()
    }

    private fun pageWidth(): Int = ((width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) * zoom).toInt() - 2 * gap

    private fun pageAtMiddle(): Int {
        val mid = list.height / 2
        for (i in 0 until list.childCount) {
            val c = list.getChildAt(i)
            if (c.top <= mid && c.bottom >= mid) return list.getChildAdapterPosition(c)
        }
        return lm.findFirstVisibleItemPosition()
    }

    // ---- Zoom ----

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        var start = 1f
        var live = 1f
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            pinching = true; start = zoom; live = 1f
            list.pivotX = hScroll.scrollX + d.focusX; list.pivotY = d.focusY
            return true
        }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            live = (live * d.scaleFactor).coerceIn(1f / start, 4f / start)
            list.scaleX = live; list.scaleY = live
            return true
        }
        override fun onScaleEnd(d: ScaleGestureDetector) {
            list.scaleX = 1f; list.scaleY = 1f
            setZoom(start * live, d.focusX, d.focusY)
            pinching = false
        }
    })

    private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            setZoom(if (zoom > 1.05f) 1f else 2f, e.x, e.y); return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
    })

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        taps.onTouchEvent(e)
        return pinching || e.pointerCount > 1
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        return true
    }

    private fun setZoom(target: Float, fx: Float, fy: Float) {
        val z = target.coerceIn(1f, 4f)
        if (kotlin.math.abs(z - zoom) < 0.01f) return
        val ratio = z / zoom
        val contentX = hScroll.scrollX + fx
        // Keep the point under the fingers in place.
        val first = lm.findFirstVisibleItemPosition()
        val top = lm.findViewByPosition(first)?.top ?: 0
        zoom = z
        list.layoutParams = list.layoutParams.apply { width = if (z == 1f) ViewGroup.LayoutParams.MATCH_PARENT else (this@PdfPagesView.width * z).toInt() }
        list.adapter?.notifyDataSetChanged()
        if (first >= 0) lm.scrollToPositionWithOffset(first, (fy - (fy - top) * ratio).toInt())
        post { hScroll.scrollTo((contentX * ratio - fx).toInt().coerceAtLeast(0), 0) }
    }

    // ---- Pages ----

    private val invert = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
        -1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(val img: ImageView) : RecyclerView.ViewHolder(img) { var key = "" }

        override fun getItemCount() = sizes.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = ImageView(parent.context)
            v.scaleType = ImageView.ScaleType.FIT_XY
            return Holder(v)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val (pw, ph) = sizes[position]
            val w = pageWidth().coerceAtLeast(10)
            val hgt = (w.toFloat() * ph / pw).toInt().coerceAtLeast(10)
            h.img.layoutParams = RecyclerView.LayoutParams(w, hgt).apply { setMargins(gap, 0, gap, gap) }
            h.img.contentDescription = context.getString(R.string.reader_page, position + 1, sizes.size)
            h.img.colorFilter = if (night) invert else null
            // Render no wider than needed for the screen, capped to keep memory in check.
            val rw = minOf(w, 2400)
            val key = "$position@$rw"
            h.key = key
            val hit = cache.get(key)
            if (hit != null && !hit.isRecycled) { h.img.setImageBitmap(hit); return }
            h.img.setImageBitmap(null)
            h.img.setBackgroundColor(if (night) Color.BLACK else Color.WHITE)
            renderer.execute {
                val r = pdf ?: return@execute
                if (h.key != key) return@execute
                val bmp = try {
                    val rh = (rw.toFloat() * ph / pw).toInt().coerceAtLeast(1)
                    Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888).also { b ->
                        b.eraseColor(Color.WHITE)
                        val pg = r.openPage(position)
                        try { pg.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) } finally { pg.close() }
                    }
                } catch (_: Throwable) { null } ?: return@execute
                cache.put(key, bmp)
                main.post { if (h.key == key) h.img.setImageBitmap(bmp) }
            }
        }
    }
}
