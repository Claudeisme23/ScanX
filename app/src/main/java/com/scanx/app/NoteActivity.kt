package com.scanx.app

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import java.util.concurrent.Executors

/** Writes one note. Saves as you type, and can scan paper straight into the note's text. */
class NoteActivity : LockedActivity() {

    companion object {
        const val EXTRA_ID = "note_id"
    }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var titleField: EditText
    private lateinit var bodyField: EditText
    private lateinit var saved: TextView
    private var id: String = NoteStore.newId()
    private var pinned = false
    private var loaded = false
    private var deleted = false
    private var dirty = false
    private var busy = false
    private val autoSave = Runnable { saveNow() }

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            if (res.resultCode != RESULT_OK) return@registerForActivityResult
            val pages = GmsDocumentScanningResult.fromActivityResultIntent(res.data)?.pages?.map { it.imageUri }.orEmpty()
            if (pages.isNotEmpty()) readPages(pages)
        }

    private val cameraLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode != RESULT_OK) return@registerForActivityResult
            val pages = CameraScanActivity.pageFiles(res.data).map { android.net.Uri.fromFile(it) }
            if (pages.isNotEmpty()) readPages(pages)
        }

    private fun ownCamera() {
        try { cameraLauncher.launch(CameraScanActivity.pagesIntent(this, 10)) }
        catch (_: Exception) { Toast.makeText(this, R.string.error_generic, Toast.LENGTH_LONG).show() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_note)
        titleField = findViewById(R.id.noteTitle)
        bodyField = findViewById(R.id.noteBody)
        saved = findViewById(R.id.saved)
        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.scanBtn).setOnClickListener { scanIn() }
        findViewById<Button>(R.id.moreBtn).setOnClickListener { showMenu(it) }
        Motion.press(findViewById(R.id.backBtn), findViewById(R.id.scanBtn), findViewById(R.id.moreBtn))

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!loaded) return
                dirty = true
                saved.text = ""
                main.removeCallbacks(autoSave)
                main.postDelayed(autoSave, 800)
            }
        }
        titleField.addTextChangedListener(watcher)
        bodyField.addTextChangedListener(watcher)

        val existing = savedInstanceState?.getString(EXTRA_ID) ?: intent.getStringExtra(EXTRA_ID)
        if (existing == null) {
            loaded = true
            bodyField.requestFocus()
            return
        }
        id = existing
        io.execute {
            val note = try { NoteStore.get(this, existing) } catch (_: Exception) { null }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (note != null) {
                    titleField.setText(note.title)
                    bodyField.setText(note.body)
                    pinned = note.pinned
                    saved.text = stamp(note.updated)
                }
                loaded = true
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(EXTRA_ID, id)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(autoSave)
        saveNow()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun stamp(t: Long) =
        getString(R.string.note_saved_at, java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(t)))

    private fun current(updated: Long = System.currentTimeMillis()) =
        Note(id, titleField.text.toString().trim(), bodyField.text.toString(), updated, pinned)

    private fun saveNow() {
        if (!loaded || deleted || !dirty) return
        dirty = false
        val note = current()
        saved.text = if (note.title.isBlank() && note.body.isBlank()) "" else stamp(note.updated)
        try {
            io.execute { try { NoteStore.save(this, note) } catch (_: Exception) {} }
        } catch (_: Exception) {
            // Executor already shut down while finishing: save on this thread; the note is tiny.
            try { NoteStore.save(this, note) } catch (_: Exception) {}
        }
    }

    private fun showMenu(anchor: android.view.View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, if (pinned) R.string.note_unpin else R.string.note_pin)
        popup.menu.add(0, 2, 1, R.string.share)
        popup.menu.add(0, 3, 2, R.string.copy)
        popup.menu.add(0, 4, 3, R.string.note_save_as_scan)
        popup.menu.add(0, 5, 4, R.string.delete)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> { pinned = !pinned; dirty = true; saveNow() }
                2 -> share()
                3 -> copy()
                4 -> saveAsScan()
                5 -> confirmDelete()
            }
            true
        }
        popup.show()
    }

    private fun plainText(): String {
        val n = current()
        return listOf(n.title, n.body.trim()).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    private fun share() {
        val text = plainText()
        if (text.isBlank()) return
        try {
            Lock.expectingReturn = true
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, current().displayTitle())
                .putExtra(Intent.EXTRA_TEXT, text), null))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copy() {
        val text = plainText()
        if (text.isBlank()) return
        getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.notes), text))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    /** Lays the note out as pages and saves it with the scans, so it can be exported like any document. */
    private fun saveAsScan() {
        val text = plainText()
        if (text.isBlank() || busy) return
        busy = true
        Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        val title = current().displayTitle().ifBlank { getString(R.string.note_untitled) }
        io.execute {
            val ok = try {
                val work = File(cacheDir, "note_pages").apply { deleteRecursively(); mkdirs() }
                val pages = Formats.renderPages(text, work).mapNotNull { jpg ->
                    val bmp = Ocr.loadBitmap(jpg) ?: return@mapNotNull null
                    val ocr = try { Ocr.recognize(bmp) } catch (_: Exception) { PageOcr(bmp.width, bmp.height, "", emptyList()) }
                    bmp.recycle()
                    jpg to ocr
                }
                if (pages.isEmpty()) throw IllegalStateException("No pages")
                ScanStore.create(this, pages, text = text, title = title)
                work.deleteRecursively()
                true
            } catch (_: Throwable) {
                false
            }
            runOnUiThread {
                busy = false
                Toast.makeText(this, if (ok) R.string.note_saved_as_scan else R.string.error_generic, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun confirmDelete() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.note_delete_title)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                deleted = true
                main.removeCallbacks(autoSave)
                val gone = id
                io.execute { try { NoteStore.delete(this, gone) } catch (_: Exception) {} }
                finish()
            }
            .show()
    }

    // ---- Scan into the note ----

    private fun scanIn() {
        if (busy) return
        if (!CameraScanActivity.hasPlayServices(this)) { ownCamera(); return }
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(10)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { sender ->
                Lock.expectingReturn = true
                scanLauncher.launch(IntentSenderRequest.Builder(sender).build())
            }
            .addOnFailureListener { ownCamera() }
    }

    /** Reads the scanned pages and inserts their text where the cursor is. */
    private fun readPages(uris: List<android.net.Uri>) {
        busy = true
        saved.setText(R.string.note_reading)
        io.execute {
            val text = try {
                uris.mapNotNull { uri ->
                    val bmp = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) }
                        ?: return@mapNotNull null
                    val scaled = if (maxOf(bmp.width, bmp.height) > 2600) {
                        val s = 2600f / maxOf(bmp.width, bmp.height)
                        android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt(), (bmp.height * s).toInt(), true)
                            .also { if (it !== bmp) bmp.recycle() }
                    } else bmp
                    val t = try { Ocr.recognize(scaled).text } catch (_: Exception) { "" }
                    scaled.recycle()
                    t.trim()
                }.filter { it.isNotEmpty() }.joinToString("\n\n")
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                saved.text = ""
                when {
                    text == null -> Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show()
                    text.isEmpty() -> Toast.makeText(this, R.string.note_no_text, Toast.LENGTH_SHORT).show()
                    else -> insert(text)
                }
            }
        }
    }

    private fun insert(add: String) {
        val e = bodyField.text
        val at = bodyField.selectionEnd.takeIf { bodyField.hasFocus() && it >= 0 } ?: e.length
        val before = e.substring(0, at)
        val lead = if (before.isNotEmpty() && !before.endsWith("\n")) "\n\n" else ""
        e.insert(at, lead + add)
        bodyField.requestFocus()
        bodyField.setSelection((at + lead.length + add.length).coerceAtMost(bodyField.text.length))
    }
}
