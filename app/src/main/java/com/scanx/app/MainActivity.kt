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
    private lateinit var status: TextView
    private lateinit var scanBtn: Button
    private lateinit var saveBtn: Button
    private lateinit var shareBtn: Button
    private lateinit var copyBtn: Button
    private lateinit var logo: View
    private lateinit var scanLine: View
    private lateinit var actions: View
    private lateinit var detail: TextView
    private lateinit var previewCard: View
    private lateinit var preview: ImageView
    private lateinit var pageBadge: TextView
    private var sweep: ObjectAnimator? = null

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val scan = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val pages = scan?.pages?.map { it.imageUri }.orEmpty()
            if (pages.isNotEmpty()) buildSearchablePdf(pages)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        scanBtn = findViewById(R.id.scanBtn)
        saveBtn = findViewById(R.id.saveBtn)
        shareBtn = findViewById(R.id.shareBtn)
        copyBtn = findViewById(R.id.copyBtn)
        logo = findViewById(R.id.logo)
        scanLine = findViewById(R.id.scanLine)
        actions = findViewById(R.id.actions)
        detail = findViewById(R.id.detail)
        previewCard = findViewById(R.id.previewCard)
        preview = findViewById(R.id.preview)
        pageBadge = findViewById(R.id.pageBadge)

        listOf(scanBtn, saveBtn, shareBtn, copyBtn).forEach { addPressFeedback(it) }
        // Start the intro once the first frame is laid out, so it isn't lost behind the launch screen.
        if (savedInstanceState == null) {
            listOf(logo, findViewById(R.id.title), status, detail, scanBtn).forEach { it.alpha = 0f }
            logo.post { playIntro() }
        }

        scanBtn.setOnClickListener { startScan() }
        saveBtn.setOnClickListener { savePdf() }
        shareBtn.setOnClickListener { sharePdf() }
        copyBtn.setOnClickListener { copyText() }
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
        showLogo()
        setStatus(getString(R.string.reading), resources.getQuantityString(R.plurals.pages_reading, pages.size, pages.size))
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
                    setStatus(
                        resources.getQuantityString(R.plurals.pages_ready, pages.size, pages.size),
                        getString(if (pageText.isNotBlank()) R.string.text_found else R.string.no_text)
                    )
                    setBusy(false)
                    saveBtn.isEnabled = true
                    shareBtn.isEnabled = true
                    copyBtn.isEnabled = pageText.isNotBlank()
                    scanBtn.setText(R.string.scan_again)
                    thumb?.let { showPreview(it, pages.size) } ?: pulseLogo()
                    revealActions()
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
        scanBtn.isEnabled = !busy
        scanBtn.animate().alpha(if (busy) 0.4f else 1f).setDuration(200).start()
        if (busy) {
            saveBtn.isEnabled = false
            shareBtn.isEnabled = false
            copyBtn.isEnabled = false
            actions.animate().alpha(0.4f).setDuration(200).start()
            startSweep()
        } else {
            stopSweep()
        }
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

        val title = findViewById<View>(R.id.title)
        listOf(title, status, detail, scanBtn).forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = 32f * resources.displayMetrics.density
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

    private fun pulseLogo() {
        logo.animate().scaleX(1.06f).scaleY(1.06f).setDuration(140).withEndAction {
            logo.animate().scaleX(1f).scaleY(1f).setDuration(260)
                .setInterpolator(OvershootInterpolator(2f)).start()
        }.start()
    }

    /** Save / Share / Copy slide up the first time, and simply brighten after later scans. */
    private fun revealActions() {
        if (actions.visibility != View.VISIBLE) {
            actions.visibility = View.VISIBLE
            actions.alpha = 0f
            actions.translationY = 20f * resources.displayMetrics.density
            actions.animate().alpha(1f).translationY(0f).setDuration(380)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            actions.animate().alpha(1f).setDuration(200).start()
        }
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

    /** Swap the logo for the first scanned page, with a gentle scale-in. */
    private fun showPreview(thumb: Bitmap, pageCount: Int) {
        preview.setImageBitmap(thumb)
        pageBadge.text = resources.getQuantityString(R.plurals.pages_reading, pageCount, pageCount)
        logo.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(220).withEndAction {
            logo.visibility = View.INVISIBLE
        }.start()
        previewCard.visibility = View.VISIBLE
        previewCard.alpha = 0f
        previewCard.scaleX = 0.94f
        previewCard.scaleY = 0.94f
        previewCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(160)
            .setDuration(420).setInterpolator(DecelerateInterpolator()).start()
    }

    /** Bring the logo back (for a new scan) so its scan line can sweep while reading. */
    private fun showLogo() {
        if (logo.visibility == View.VISIBLE && logo.alpha == 1f) return
        previewCard.animate().alpha(0f).setDuration(180).withEndAction {
            previewCard.visibility = View.GONE
        }.start()
        logo.visibility = View.VISIBLE
        logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).start()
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
}
