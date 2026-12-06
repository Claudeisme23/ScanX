package com.scanx.app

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
import android.widget.Button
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

        scanBtn.setOnClickListener { startScan() }
        saveBtn.setOnClickListener { savePdf() }
        shareBtn.setOnClickListener { sharePdf() }
        copyBtn.setOnClickListener { copyText() }
    }

    override fun onDestroy() {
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
        status.text = getString(R.string.reading_text, pages.size)
        thread {
            try {
                val doc = PdfDocument()
                val allText = StringBuilder()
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

                runOnUiThread {
                    pdfFile = file
                    pageText = allText.toString()
                    status.text = if (pageText.isNotBlank())
                        getString(R.string.scan_done, pages.size)
                    else
                        getString(R.string.scan_done_no_text, pages.size)
                    setBusy(false)
                    saveBtn.isEnabled = true
                    shareBtn.isEnabled = true
                    copyBtn.isEnabled = pageText.isNotBlank()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setBusy(false)
                    status.setText(R.string.ready)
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
        if (busy) {
            saveBtn.isEnabled = false
            shareBtn.isEnabled = false
            copyBtn.isEnabled = false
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
