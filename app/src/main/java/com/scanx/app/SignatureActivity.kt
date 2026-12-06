package com.scanx.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

/** Draw a signature once (kept in app storage), then drag and pinch it into place on a page. */
class SignatureActivity : LockedActivity() {

    companion object {
        const val EXTRA_ID = "scan_id"
    }

    private val io = Executors.newSingleThreadExecutor()
    private val sigFile by lazy { File(filesDir, "signature.png") }

    private lateinit var header: TextView
    private lateinit var hint: TextView
    private lateinit var pad: SignaturePad
    private lateinit var placeArea: View
    private lateinit var pageView: ImageView
    private lateinit var sigView: ImageView
    private lateinit var primary: Button
    private lateinit var secondary: Button
    private lateinit var prev: Button
    private lateinit var next: Button

    private var scan: Scan? = null
    private var pageIndex = 0
    private var pageBitmap: Bitmap? = null
    private var signature: Bitmap? = null
    private var drawing = false
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_signature)
        header = findViewById(R.id.header)
        hint = findViewById(R.id.hint)
        pad = findViewById(R.id.pad)
        placeArea = findViewById(R.id.placeArea)
        pageView = findViewById(R.id.page)
        sigView = findViewById(R.id.sig)
        primary = findViewById(R.id.primaryBtn)
        secondary = findViewById(R.id.secondaryBtn)
        prev = findViewById(R.id.prevBtn)
        next = findViewById(R.id.nextBtn)

        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        prev.setOnClickListener { showPage(pageIndex - 1) }
        next.setOnClickListener { showPage(pageIndex + 1) }
        primary.setOnClickListener { if (drawing) saveDrawing() else place() }
        secondary.setOnClickListener { if (drawing) pad.clear() else startDrawing() }
        setupGestures()

        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        background({
            val s = ScanStore.get(this, id) ?: throw IllegalStateException()
            val sig = if (sigFile.exists()) BitmapFactory.decodeFile(sigFile.path) else null
            s to sig
        }) { (s, sig) ->
            scan = s
            signature = sig
            if (sig == null) startDrawing() else startPlacing()
            showPage(0)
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

    // ---- Drawing ----

    private fun startDrawing() {
        drawing = true
        pad.clear()
        pad.visibility = View.VISIBLE
        placeArea.visibility = View.INVISIBLE
        header.setText(R.string.draw_signature)
        hint.text = ""
        prev.visibility = View.GONE
        next.visibility = View.GONE
        primary.setText(R.string.use_signature)
        secondary.setText(R.string.clear)
    }

    private fun saveDrawing() {
        val bmp = pad.export() ?: return
        background({ sigFile.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }) {
            signature = bmp
            startPlacing()
            showPage(pageIndex)
        }
    }

    // ---- Placing ----

    private fun startPlacing() {
        drawing = false
        pad.visibility = View.GONE
        placeArea.visibility = View.VISIBLE
        hint.setText(R.string.place_hint)
        primary.setText(R.string.place_signature)
        secondary.setText(R.string.redraw)
        sigView.setImageBitmap(signature)
        sigView.visibility = View.INVISIBLE
    }

    private fun showPage(index: Int) {
        val s = scan ?: return
        val pages = s.pages
        if (pages.isEmpty()) return
        pageIndex = index.coerceIn(0, pages.size - 1)
        if (!drawing) {
            header.text = if (pages.size > 1) getString(R.string.page_of, pageIndex + 1, pages.size) else s.title
            val multi = pages.size > 1
            prev.visibility = if (multi) View.VISIBLE else View.GONE
            next.visibility = if (multi) View.VISIBLE else View.GONE
            prev.isEnabled = pageIndex > 0
            next.isEnabled = pageIndex < pages.size - 1
        }
        val file = pages[pageIndex]
        background({ Ocr.loadBitmap(file, 1600) ?: throw IllegalStateException() }) { bmp ->
            pageBitmap = bmp
            pageView.setImageBitmap(bmp)
            pageView.post { resetSignature() }
        }
    }

    /** Put the signature in the lower part of the page at about 40% of its width. */
    private fun resetSignature() {
        val sig = signature ?: return
        val rect = imageRect() ?: return
        val w = rect.width() * 0.4f
        val h = w * sig.height / sig.width
        val lp = sigView.layoutParams
        lp.width = w.toInt()
        lp.height = h.toInt()
        sigView.layoutParams = lp
        sigView.scaleX = 1f
        sigView.scaleY = 1f
        sigView.x = rect.centerX() - w / 2
        sigView.y = rect.top + rect.height() * 0.72f - h / 2
        if (!drawing) sigView.visibility = View.VISIBLE
    }

    /** Where the page image is drawn inside its view (fitCenter). */
    private fun imageRect(): RectF? {
        val d = pageView.drawable ?: return null
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        pageView.imageMatrix.mapRect(r)
        r.offset(pageView.left.toFloat() + pageView.paddingLeft, pageView.top.toFloat() + pageView.paddingTop)
        return r
    }

    private fun setupGestures() {
        val scaler = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val s = (sigView.scaleX * d.scaleFactor).coerceIn(0.3f, 3f)
                sigView.scaleX = s
                sigView.scaleY = s
                return true
            }
        })
        var lastX = 0f
        var lastY = 0f
        findViewById<View>(R.id.pageFrame).setOnTouchListener { _, e ->
            if (drawing) return@setOnTouchListener false
            scaler.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = e.rawX; lastY = e.rawY }
                MotionEvent.ACTION_MOVE -> if (!scaler.isInProgress && e.pointerCount == 1) {
                    sigView.x += e.rawX - lastX
                    sigView.y += e.rawY - lastY
                    lastX = e.rawX
                    lastY = e.rawY
                } else { lastX = e.rawX; lastY = e.rawY }
                MotionEvent.ACTION_POINTER_UP -> { lastX = e.rawX; lastY = e.rawY }
            }
            true
        }
    }

    /** Burns the signature into the full-resolution page image, then rebuilds the PDF. */
    private fun place() {
        val s = scan ?: return
        val sig = signature ?: return
        if (pageBitmap == null) return
        val rect = imageRect() ?: return
        if (busy) return
        busy = true

        // Signature box on screen (scale is around the view centre), minus the 4dp outline padding.
        val pad = sigView.paddingLeft * sigView.scaleX
        val cx = sigView.x + sigView.width / 2f
        val cy = sigView.y + sigView.height / 2f
        val halfW = sigView.width * sigView.scaleX / 2f - pad
        val halfH = sigView.height * sigView.scaleY / 2f - pad
        // As fractions of the page, so they map onto the full-size image.
        val box = RectF(
            (cx - halfW - rect.left) / rect.width(), (cy - halfH - rect.top) / rect.height(),
            (cx + halfW - rect.left) / rect.width(), (cy + halfH - rect.top) / rect.height()
        )
        val file = s.pages[pageIndex]
        Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        background({
            val full = Ocr.loadBitmap(file, 4000, mutable = true) ?: throw IllegalStateException()
            val dest = RectF(box.left * full.width, box.top * full.height, box.right * full.width, box.bottom * full.height)
            val m = Matrix().apply { setRectToRect(RectF(0f, 0f, sig.width.toFloat(), sig.height.toFloat()), dest, Matrix.ScaleToFit.FILL) }
            Canvas(full).drawBitmap(sig, m, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            val work = File(cacheDir, "sign").apply { deleteRecursively(); mkdirs() }
            val pages = s.pages.mapIndexed { i, f ->
                val ocr = Ocr.forPage(f) // signature doesn't change the page's text
                if (i == pageIndex) {
                    val out = File(work, "signed.jpg")
                    out.outputStream().use { full.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                    out to ocr
                } else f to ocr
            }
            full.recycle()
            ScanStore.replacePages(this, s, pages).also { work.deleteRecursively() }
        }) {
            Toast.makeText(this, R.string.signed, Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK)
            finish()
        }
    }
}
