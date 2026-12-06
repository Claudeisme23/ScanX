package com.scanx.app

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private var pdfFile: File? = null
    private var pageText: String = ""

    // Home
    private lateinit var home: View
    private lateinit var logo: View
    private lateinit var scanLine: View
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var scanBtn: Button

    // Result
    private lateinit var result: View
    private lateinit var preview: ImageView
    private lateinit var pageTag: TextView
    private lateinit var recognized: TextView
    private lateinit var copyTextBtn: Button
    private lateinit var copyBtn: Button

    private var sweep: ObjectAnimator? = null
    private val dp get() = resources.displayMetrics.density

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            if (res.resultCode != RESULT_OK) return@registerForActivityResult
            val scan = GmsDocumentScanningResult.fromActivityResultIntent(res.data)
            val pages = scan?.pages?.map { it.imageUri }.orEmpty()
            if (pages.isNotEmpty()) buildSearchablePdf(pages)
        }

    /** Back from the result screen returns home instead of closing the app. */
    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showHome()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        home = findViewById(R.id.home)
        logo = findViewById(R.id.logo)
        scanLine = findViewById(R.id.scanLine)
        status = findViewById(R.id.status)
        detail = findViewById(R.id.detail)
        scanBtn = findViewById(R.id.scanBtn)

        result = findViewById(R.id.result)
        preview = findViewById(R.id.preview)
        pageTag = findViewById(R.id.pageTag)
        recognized = findViewById(R.id.recognized)
        copyTextBtn = findViewById(R.id.copyTextBtn)
        copyBtn = findViewById(R.id.copyBtn)
        val saveBtn = findViewById<Button>(R.id.saveBtn)
        val shareBtn = findViewById<Button>(R.id.shareBtn)
        val scanAgainBtn = findViewById<Button>(R.id.scanAgainBtn)
        val backBtn = findViewById<Button>(R.id.backBtn)

        onBackPressedDispatcher.addCallback(this, backToHome)

        listOf(scanBtn, saveBtn, shareBtn, copyBtn, copyTextBtn, scanAgainBtn, backBtn)
            .forEach { addPressFeedback(it) }

        scanBtn.setOnClickListener { startScan() }
        scanAgainBtn.setOnClickListener { startScan() }
        backBtn.setOnClickListener { showHome() }
        saveBtn.setOnClickListener { savePdf() }
        shareBtn.setOnClickListener { sharePdf() }
        copyTextBtn.setOnClickListener { copyText() }
        copyBtn.setOnClickListener { copyPdf() }

        // Start the intro once the first frame is laid out, so it isn't lost behind the launch screen.
        if (savedInstanceState == null) {
            listOf(logo, findViewById(R.id.title), status, detail, scanBtn).forEach { it.alpha = 0f }
            logo.post { playIntro() }
        }
    }

    override fun onDestroy() {
        sweep?.cancel()
        recognizer.close()
        super.onDestroy()
    }

    private fun startScan() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(20)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { sender ->
                scanLauncher.launch(IntentSenderRequest.Builder(sender).build())
            }
            .addOnFailureListener {
                Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show()
            }
    }

    /**
     * Runs on-device OCR on each page and writes a PDF where the recognised text sits
     * underneath the page image: the page looks the same, but its words can be searched,
     * selected and copied in any PDF reader.
     */
    private fun buildSearchablePdf(pages: List<Uri>) {
        setBusy(true)
        setStatus(getString(R.string.reading), resources.getQuantityString(R.plurals.pages, pages.size, pages.size))
        val started = System.currentTimeMillis()
        thread {
            try {
                val doc = PdfDocument()
                val allText = StringBuilder()
                var thumb: Bitmap? = null
                pages.forEachIndexed { index, uri ->
                    val bitmap = loadBitmap(uri) ?: return@forEachIndexed
                    val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))

                    // A4 width in PDF points; height keeps the page's own proportions.
                    val pageWidth = 595
                    val scale = pageWidth.toFloat() / bitmap.width
                    val pageHeight = (bitmap.height * scale).toInt()
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, index + 1).create())
                    val canvas = page.canvas

                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
                    for (block in text.textBlocks) {
                        for (line in block.lines) {
                            val box: Rect = line.boundingBox ?: continue
                            val h = box.height() * scale
                            if (h <= 0f) continue
                            paint.textSize = h * 0.85f
                            paint.textScaleX = 1f
                            val measured = paint.measureText(line.text)
                            if (measured > 0f) paint.textScaleX = (box.width() * scale) / measured
                            canvas.drawText(line.text, box.left * scale, box.bottom * scale - h * 0.15f, paint)
                        }
                    }
                    // The image is drawn last, so it covers the text layer.
                    canvas.save()
                    canvas.scale(scale, scale)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)
                    canvas.restore()
                    doc.finishPage(page)
                    if (thumb == null) {
                        val w = minOf(900, bitmap.width)
                        thumb = Bitmap.createScaledBitmap(bitmap, w, bitmap.height * w / bitmap.width, true)
                    }
                    bitmap.recycle()

                    if (text.text.isNotBlank()) {
                        if (allText.isNotEmpty()) allText.append("\n\n")
                        allText.append(text.text)
                    }
                }

                val dir = File(cacheDir, "pdfs").apply { mkdirs() }
                val file = File(dir, "scan.pdf")
                file.outputStream().use { doc.writeTo(it) }
                doc.close()

                // Let the scan-line sweep play at least one full pass, even on fast single pages.
                val elapsed = System.currentTimeMillis() - started
                if (elapsed < 1800) Thread.sleep(1800 - elapsed)

                runOnUiThread {
                    pdfFile = file
                    pageText = allText.toString()
                    setBusy(false)
                    showResult(thumb, pages.size)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setBusy(false)
                    setStatus(getString(R.string.ready), getString(R.string.ready_detail))
                    Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Decodes a page image, downsampling very large scans to keep memory in check. */
    private fun loadBitmap(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2600) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun setBusy(busy: Boolean) {
        // Reading happens on the home screen, where the logo's scan line can sweep.
        if (busy && result.visibility == View.VISIBLE) {
            result.visibility = View.GONE
            home.visibility = View.VISIBLE
            home.alpha = 1f
            backToHome.isEnabled = false
        }
        scanBtn.isEnabled = !busy
        scanBtn.animate().alpha(if (busy) 0.4f else 1f).setDuration(200).start()
        if (busy) startSweep() else stopSweep()
    }

    // ---- Screens ----

    private fun showResult(thumb: Bitmap?, pageCount: Int) {
        preview.setImageBitmap(thumb)
        val hasText = pageText.isNotBlank()
        pageTag.text = getString(
            R.string.page_tag,
            resources.getQuantityString(R.plurals.pages, pageCount, pageCount),
            getString(if (hasText) R.string.text_found else R.string.no_text)
        )
        recognized.text = if (hasText) pageText else getString(R.string.no_text_found)
        recognized.alpha = if (hasText) 1f else 0.6f
        copyTextBtn.isEnabled = hasText
        copyBtn.isEnabled = true

        home.animate().alpha(0f).setDuration(180).withEndAction {
            home.visibility = View.GONE
            result.visibility = View.VISIBLE
            backToHome.isEnabled = true
            // Header, preview, text box, tiles and button rise in one after another.
            val parts = listOf(R.id.resultHeader, R.id.previewCard, R.id.textCard, R.id.tiles, R.id.scanAgainBtn)
                .map { findViewById<View>(it) }
            parts.forEachIndexed { i, v ->
                v.alpha = 0f
                v.translationY = 24f * dp
                v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(i * 70L).setDuration(380)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
        }.start()
    }

    private fun showHome() {
        backToHome.isEnabled = false
        setStatus(getString(R.string.ready), getString(R.string.ready_detail))
        result.animate().alpha(0f).setDuration(160).withEndAction {
            result.visibility = View.GONE
            result.alpha = 1f
            home.visibility = View.VISIBLE
            home.alpha = 0f
            home.animate().alpha(1f).setDuration(260).start()
        }.start()
    }

    // ---- Motion: short, quiet, and always ending at rest. ----

    /** Logo settles in, then the title, status and button rise into place one after another. */
    private fun playIntro() {
        logo.alpha = 0f
        logo.scaleX = 0.8f
        logo.scaleY = 0.8f
        logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(150)
            .setDuration(650).setInterpolator(OvershootInterpolator(1.4f)).start()

        scanLine.scaleX = 0f
        scanLine.animate().scaleX(1f).setStartDelay(550).setDuration(550)
            .setInterpolator(DecelerateInterpolator()).start()

        listOf(findViewById<View>(R.id.title), status, detail, scanBtn).forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = 32f * dp
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(400L + i * 120L).setDuration(550)
                .setInterpolator(DecelerateInterpolator()).start()
        }
    }

    /** The logo's scan line sweeps top to bottom while pages are being read. */
    private fun startSweep() {
        val travel = logo.height * 0.36f
        scanLine.animate().cancel()
        sweep?.cancel()
        sweep = ObjectAnimator.ofFloat(scanLine, View.TRANSLATION_Y, -travel, travel).apply {
            duration = 750
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** Line glides back to the centre, where it sits in the icon. */
    private fun stopSweep() {
        sweep?.cancel()
        sweep = null
        scanLine.animate().translationY(0f).setDuration(300)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    /** Crossfades the headline and detail lines instead of swapping text abruptly. */
    private fun setStatus(headline: String, sub: String) {
        listOf(status to headline, detail to sub).forEach { (view, text) ->
            if (view.text.toString() == text) return@forEach
            view.animate().alpha(0f).setDuration(120).withEndAction {
                view.text = text
                view.animate().alpha(1f).setDuration(200).start()
            }.start()
        }
    }

    /** A slight press-in on touch, released with a soft spring. */
    private fun addPressFeedback(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(220)
                        .setInterpolator(OvershootInterpolator(3f)).start()
            }
            false
        }
    }

    // ---- Actions ----

    private fun savePdf() {
        val src = pdfFile ?: return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "ScanX_$stamp.pdf")
            put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val dest = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (dest == null) {
            Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show()
            return
        }
        src.inputStream().use { input ->
            contentResolver.openOutputStream(dest)?.use { output -> input.copyTo(output) }
        }
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
    }

    private fun sharePdf() {
        val file = pdfFile ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, null))
    }

    private fun copyText() {
        if (pageText.isBlank()) return
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("ScanX text", pageText))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    /** Copies the PDF itself, so it can be pasted into apps that accept files. */
    private fun copyPdf() {
        val file = pdfFile ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newUri(contentResolver, "ScanX PDF", uri))
        Toast.makeText(this, R.string.pdf_copied, Toast.LENGTH_SHORT).show()
    }
}
