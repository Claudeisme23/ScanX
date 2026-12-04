package com.scanx.app

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var pdfUri: Uri? = null
    private lateinit var status: TextView
    private lateinit var saveBtn: Button
    private lateinit var shareBtn: Button

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val scan = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
                val pdf = scan?.pdf
                if (pdf != null) {
                    pdfUri = pdf.uri
                    status.text = getString(R.string.scan_done, scan.pages?.size ?: 0)
                    saveBtn.isEnabled = true
                    shareBtn.isEnabled = true
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            status = findViewById(R.id.status)
            saveBtn = findViewById(R.id.saveBtn)
            shareBtn = findViewById(R.id.shareBtn)

            findViewById<Button>(R.id.scanBtn).setOnClickListener { startScan() }
            saveBtn.setOnClickListener { savePdf() }
            shareBtn.setOnClickListener { sharePdf() }
        } catch (e: Throwable) {
            val tv = TextView(this)
            tv.text = e.stackTraceToString()
            tv.setPadding(24, 24, 24, 24)
            setContentView(ScrollView(this).apply { addView(tv) })
        }
    }

    private fun startScan() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(20)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF
            )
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

    private fun savePdf() {
        val src = pdfUri ?: return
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
        contentResolver.openInputStream(src)?.use { input ->
            contentResolver.openOutputStream(dest)?.use { output -> input.copyTo(output) }
        }
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
    }

    private fun sharePdf() {
        val src = pdfUri ?: return
        val dir = File(cacheDir, "pdfs").apply { mkdirs() }
        val file = File(dir, "scan.pdf")
        contentResolver.openInputStream(src)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, null))
    }
}
