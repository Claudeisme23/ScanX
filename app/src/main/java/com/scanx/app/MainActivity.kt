package com.scanx.app

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.gms.tasks.Tasks
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    /** The scan on screen, and its text as edited. Copy, Share, Save and every export use [currentText]. */
    private var current: Scan? = null
    private var currentText: String = ""
    private var settingText = false

    // Home
    private lateinit var home: View
    private lateinit var logo: View
    private lateinit var scanLine: View
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var scanBtn: Button

    // Result
    private lateinit var result: View
    private lateinit var resultTitle: TextView
    private lateinit var preview: ImageView
    private lateinit var pageTag: TextView
    private lateinit var recognized: EditText
    private lateinit var copyTextBtn: Button

    private var sweep: ObjectAnimator? = null
    private val dp get() = resources.displayMetrics.density
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val autoSave = Runnable { saveTextNow() }

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            if (res.resultCode != RESULT_OK) return@registerForActivityResult
            val scan = GmsDocumentScanningResult.fromActivityResultIntent(res.data)
            val pages = scan?.pages?.map { it.imageUri }.orEmpty()
            if (pages.isNotEmpty()) buildSearchablePdf(pages)
        }

    private val historyLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val openId = res.data?.getStringExtra(HistoryActivity.EXTRA_OPEN_ID)
            if (openId != null) openScan(openId) else refreshCurrent()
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
        resultTitle = findViewById(R.id.resultTitle)
        preview = findViewById(R.id.preview)
        pageTag = findViewById(R.id.pageTag)
        recognized = findViewById(R.id.recognized)
        copyTextBtn = findViewById(R.id.copyTextBtn)
        val copyBtn = findViewById<Button>(R.id.copyBtn)
        val saveBtn = findViewById<Button>(R.id.saveBtn)
        val shareBtn = findViewById<Button>(R.id.shareBtn)
        val scanAgainBtn = findViewById<Button>(R.id.scanAgainBtn)
        val backBtn = findViewById<Button>(R.id.backBtn)
        val moreBtn = findViewById<Button>(R.id.moreBtn)
        val historyBtn = findViewById<Button>(R.id.historyBtn)

        onBackPressedDispatcher.addCallback(this, backToHome)

        listOf(scanBtn, saveBtn, shareBtn, copyBtn, copyTextBtn, scanAgainBtn, backBtn, moreBtn, historyBtn)
            .forEach { addPressFeedback(it) }

        scanBtn.setOnClickListener { startScan() }
        scanAgainBtn.setOnClickListener { startScan() }
        backBtn.setOnClickListener { showHome() }
        historyBtn.setOnClickListener { historyLauncher.launch(Intent(this, HistoryActivity::class.java)) }
        saveBtn.setOnClickListener { savePdf() }
        shareBtn.setOnClickListener { sharePdf() }
        copyTextBtn.setOnClickListener { copyText() }
        copyBtn.setOnClickListener { copyPdf() }
        moreBtn.setOnClickListener { showMoreMenu(it) }

        recognized.doAfterTextChanged { editable ->
            if (settingText) return@doAfterTextChanged
            currentText = editable?.toString().orEmpty()
            copyTextBtn.isEnabled = currentText.isNotBlank()
            main.removeCallbacks(autoSave)
            main.postDelayed(autoSave, 700)
        }

        // Start the intro once the first frame is laid out, so it isn't lost behind the launch screen.
        if (savedInstanceState == null) {
            listOf(logo, findViewById(R.id.title), status, detail, scanBtn).forEach { it.alpha = 0f }
            logo.post { playIntro() }
        }
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(autoSave)
        saveTextNow()
    }

    override fun onDestroy() {
        sweep?.cancel()
        recognizer.close()
        io.shutdown()
        super.onDestroy()
    }

    // ---- Background helper: work off the main thread, result or a friendly error back on it ----

    private fun <T> background(work: () -> T, done: (T) -> Unit) {
        io.execute {
            val outcome = try {
                Result.success(work())
            } catch (e: Throwable) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.onSuccess(done).onFailure { toast(R.string.error_generic) }
            }
        }
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    private fun saveTextNow() {
        val scan = current ?: return
        val text = currentText
        io.execute {
            try {
                if (scan.dir.exists() && ScanStore.text(scan) != text) ScanStore.saveText(scan, text)
            } catch (_: Exception) {
            }
        }
    }

    private fun setEditorText(text: String) {
        settingText = true
        recognized.setText(text)
        settingText = false
        currentText = text
        copyTextBtn.isEnabled = text.isNotBlank()
    }

    // ---- Scanning ----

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
     * Copies the pages into a new history folder, runs on-device OCR on each one and writes a PDF
     * where the recognised text sits underneath the page image: the page looks the same, but its
     * words can be searched, selected and copied in any PDF reader.
     */
    private fun buildSearchablePdf(pages: List<Uri>) {
        saveTextNow()
        setBusy(true)
        setStatus(getString(R.string.reading), resources.getQuantityString(R.plurals.pages, pages.size, pages.size))
        val started = System.currentTimeMillis()
        thread {
            var dir: File? = null
            try {
                val (id, scanDir) = ScanStore.newDir(this)
                dir = scanDir
                val doc = PdfDocument()
                val allText = StringBuilder()
                var thumb: Bitmap? = null
                var pageCount = 0
                pages.forEach { uri ->
                    val jpg = File(scanDir, "page_${pageCount + 1}.jpg")
                    contentResolver.openInputStream(uri)?.use { input -> jpg.outputStream().use { input.copyTo(it) } }
                        ?: return@forEach
                    val bitmap = loadBitmap(jpg) ?: return@forEach
                    val index = pageCount
                    pageCount++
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
                    if (thumb == null) thumb = scaledCopy(bitmap, 900)
                    bitmap.recycle()

                    if (text.text.isNotBlank()) {
                        if (allText.isNotEmpty()) allText.append("\n\n")
                        allText.append(text.text)
                    }
                }
                if (pageCount == 0) throw IllegalStateException("No pages")

                File(scanDir, "scan.pdf").outputStream().use { doc.writeTo(it) }
                doc.close()
                File(scanDir, "text.txt").writeText(allText.toString())
                val date = id.toLong()
                ScanStore.writeMeta(scanDir, ScanStore.defaultTitle(this, date), date, pageCount)
                val scan = ScanStore.get(this, id) ?: throw IllegalStateException("Not saved")

                // Let the scan-line sweep play at least one full pass, even on fast single pages.
                val elapsed = System.currentTimeMillis() - started
                if (elapsed < 1800) Thread.sleep(1800 - elapsed)

                runOnUiThread {
                    setBusy(false)
                    showResult(scan, allText.toString(), thumb, fresh = true)
                }
            } catch (e: Exception) {
                dir?.deleteRecursively()
                runOnUiThread {
                    setBusy(false)
                    setStatus(getString(R.string.ready), getString(R.string.ready_detail))
                    Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Decodes a page image, downsampling very large scans to keep memory in check. */
    private fun loadBitmap(file: File, maxSide: Int = 2600): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun scaledCopy(bitmap: Bitmap, maxWidth: Int): Bitmap {
        val w = minOf(maxWidth, bitmap.width)
        return Bitmap.createScaledBitmap(bitmap, w, bitmap.height * w / bitmap.width, true)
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

    /** Opens a scan from history. */
    private fun openScan(id: String) {
        saveTextNow()
        background({
            val scan = ScanStore.get(this, id) ?: throw IllegalStateException("Missing scan")
            val thumb = scan.pages.firstOrNull()?.let { loadBitmap(it, 1400) }
            Triple(scan, ScanStore.text(scan), thumb)
        }) { (scan, text, thumb) -> showResult(scan, text, thumb, fresh = false) }
    }

    /** After visiting history: drop a deleted scan, pick up a new title. */
    private fun refreshCurrent() {
        val scan = current ?: return
        background({ ScanStore.get(this, scan.id) }) { latest ->
            if (latest == null) {
                current = null
                if (result.visibility == View.VISIBLE) showHome()
            } else {
                current = latest
                if (resultTitle.text != getString(R.string.scan_complete)) resultTitle.text = latest.title
            }
        }
    }

    private fun showResult(scan: Scan, text: String, thumb: Bitmap?, fresh: Boolean) {
        current = scan
        preview.setImageBitmap(thumb)
        resultTitle.text = if (fresh) getString(R.string.scan_complete) else scan.title
        pageTag.text = getString(
            R.string.page_tag,
            resources.getQuantityString(R.plurals.pages, scan.pageCount, scan.pageCount),
            getString(if (text.isNotBlank()) R.string.text_found else R.string.no_text)
        )
        setEditorText(text)
        recognized.scrollTo(0, 0)

        val enter = {
            home.visibility = View.GONE
            result.visibility = View.VISIBLE
            result.alpha = 1f
            backToHome.isEnabled = true
            // Header, preview, text box, tiles and button rise in one after another.
            listOf(R.id.resultHeader, R.id.previewCard, R.id.textCard, R.id.tiles, R.id.scanAgainBtn)
                .map { findViewById<View>(it) }
                .forEachIndexed { i, v ->
                    v.alpha = 0f
                    v.translationY = 24f * dp
                    v.animate().alpha(1f).translationY(0f)
                        .setStartDelay(i * 70L).setDuration(380)
                        .setInterpolator(DecelerateInterpolator()).start()
                }
        }
        if (home.visibility == View.VISIBLE) home.animate().alpha(0f).setDuration(180).withEndAction(enter).start()
        else enter()
    }

    private fun showHome() {
        main.removeCallbacks(autoSave)
        saveTextNow()
        recognized.clearFocus()
        hideKeyboard()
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

    private fun hideKeyboard() {
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(recognized.windowToken, 0)
    }

    // ---- More menu ----

    private fun showMoreMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val items = listOf(
            R.string.export_images, R.string.share_images, R.string.export_word,
            R.string.translate, R.string.protect, R.string.rename
        )
        items.forEachIndexed { i, res -> popup.menu.add(0, res, i, res) }
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                R.string.export_images -> saveImages()
                R.string.share_images -> shareImages()
                R.string.export_word -> exportWord()
                R.string.translate -> chooseTranslation()
                R.string.protect -> askPassword()
                R.string.rename -> renameCurrent()
            }
            true
        }
        popup.show()
    }

    private fun saveImages() {
        val scan = current ?: return
        background({ Exporter.saveImages(this, scan.pages, scan.title) }) { toast(R.string.images_saved) }
    }

    private fun shareImages() {
        val scan = current ?: return
        try {
            startActivity(Intent.createChooser(Exporter.shareImagesIntent(this, scan.pages), null))
        } catch (e: Exception) {
            toast(R.string.error_generic)
        }
    }

    private fun exportWord() {
        val scan = current ?: return
        val text = currentText
        background({ Exporter.saveDocx(this, text, scan.title) }) { toast(R.string.word_saved) }
    }

    private fun renameCurrent() {
        val scan = current ?: return
        promptText(R.string.rename, scan.title) { title ->
            background({ ScanStore.rename(scan, title) }) { renamed ->
                current = renamed
                resultTitle.text = renamed.title
            }
        }
    }

    /** A small dialog with one text field; calls [onOk] with non-blank input. */
    private fun promptText(titleRes: Int, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val box = LinearLayout(this).apply {
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(input, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) onOk(value)
            }
            .show()
        input.requestFocus()
    }

    // ---- Translate (on-device, ML Kit) ----

    private fun chooseTranslation() {
        if (currentText.isBlank()) {
            toast(R.string.nothing_to_translate)
            return
        }
        val labels = arrayOf(getString(R.string.translate_fr_en), getString(R.string.translate_en_fr))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.translate)
            .setItems(labels) { _, which ->
                if (which == 0) translate(TranslateLanguage.FRENCH, TranslateLanguage.ENGLISH)
                else translate(TranslateLanguage.ENGLISH, TranslateLanguage.FRENCH)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun translate(from: String, to: String) {
        val source = currentText
        val translator = try {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
        } catch (e: Exception) {
            toast(R.string.translate_failed)
            return
        }
        var cancelled = false
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.translate)
            .setMessage(R.string.translate_downloading)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> cancelled = true }
            .show()

        val fail = { _: Exception ->
            if (!isFinishing) {
                progress.dismiss()
                if (!cancelled) Toast.makeText(this, R.string.translate_failed, Toast.LENGTH_LONG).show()
            }
            translator.close()
        }
        try {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener {
                    if (cancelled) { translator.close(); return@addOnSuccessListener }
                    progress.setMessage(getString(R.string.translating))
                    translator.translate(source)
                        .addOnSuccessListener { translated ->
                            progress.dismiss()
                            translator.close()
                            if (!cancelled && !isFinishing) showTranslation(translated)
                        }
                        .addOnFailureListener(fail)
                }
                .addOnFailureListener(fail)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun showTranslation(translated: String) {
        val view = TextView(this).apply {
            text = translated
            setTextIsSelectable(true)
            textSize = 16f
            setTextColor(getColor(R.color.ink_soft))
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(view) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.translation)
            .setView(scroll)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.copy) { _, _ -> copyToClipboard(translated) }
            .setPositiveButton(R.string.replace_text) { _, _ ->
                recognized.setText(translated) // goes through the watcher, so it is auto-saved
            }
            .show()
    }

    // ---- Password protection (PDFBox, AES-256) ----

    private fun askPassword() {
        val scan = current ?: return
        fun field(hint: Int) = EditText(this).apply {
            setHint(hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val pass = field(R.string.protect_hint)
        val confirm = field(R.string.protect_confirm_hint)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(pass)
            addView(confirm)
        }
        val dialog: AlertDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protect)
            .setMessage(R.string.protect_note)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.protect_action, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pw = pass.text.toString()
            if (pw.length < 4 || pw != confirm.text.toString()) {
                toast(R.string.protect_mismatch)
                return@setOnClickListener
            }
            dialog.dismiss()
            toast(R.string.protect_working)
            background({ Exporter.saveProtectedPdf(this, scan.pdf, scan.title, pw) }) {
                toast(R.string.protected_saved)
            }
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

    // ---- Save / Share / Copy ----

    private fun savePdf() {
        val scan = current ?: return
        background({ Exporter.savePdf(this, scan.pdf, scan.title) }) { toast(R.string.saved) }
    }

    /** Shares the PDF, with the edited text as the message body for apps that show one. */
    private fun sharePdf() {
        val scan = current ?: return
        try {
            startActivity(Intent.createChooser(Exporter.sharePdfIntent(this, scan.pdf, scan.title, currentText), null))
        } catch (e: Exception) {
            toast(R.string.error_generic)
        }
    }

    private fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("ScanX text", text))
        toast(R.string.copied)
    }

    private fun copyText() {
        if (currentText.isNotBlank()) copyToClipboard(currentText)
    }

    /** Copies the PDF itself, so it can be pasted into apps that accept files. */
    private fun copyPdf() {
        val scan = current ?: return
        try {
            val uri = Exporter.uriFor(this, scan.pdf)
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newUri(contentResolver, "ScanX PDF", uri))
            toast(R.string.pdf_copied)
        } catch (e: Exception) {
            toast(R.string.error_generic)
        }
    }
}
