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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MainActivity : LockedActivity() {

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

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            if (res.resultCode != RESULT_OK) return@registerForActivityResult
            val scan = GmsDocumentScanningResult.fromActivityResultIntent(res.data)
            val pages = scan?.pages?.map { it.imageUri }.orEmpty()
            if (pages.isNotEmpty()) buildSearchablePdf(pages, captureMode)
        }

    private val historyLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val openId = res.data?.getStringExtra(HistoryActivity.EXTRA_OPEN_ID)
            if (openId != null) openScan(openId) else refreshCurrent()
        }

    /** Page manager and signature both change the scan's pages: reload it when they finish. */
    private val editLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val id = current?.id ?: return@registerForActivityResult
            if (res.resultCode == RESULT_OK) openScan(id, keepTitle = true)
        }

    private var tts: android.speech.tts.TextToSpeech? = null
    private var speaking = false

    private val backupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri == null) return@registerForActivityResult
            toast(R.string.backup_working)
            background({
                contentResolver.openOutputStream(uri)?.use { Backup.write(this, it) }
                    ?: throw IllegalStateException()
            }) { toast(R.string.backup_done) }
        }

    private val restoreLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            toast(R.string.restore_working)
            io.execute {
                val added = try {
                    contentResolver.openInputStream(uri)?.use { Backup.restore(this, it) } ?: -1
                } catch (e: Exception) {
                    -1
                }
                runOnUiThread {
                    if (added < 0) toast(R.string.restore_invalid)
                    else Toast.makeText(this, resources.getQuantityString(R.plurals.restored, added, added), Toast.LENGTH_SHORT).show()
                }
            }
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
        val homeMenuBtn = findViewById<Button>(R.id.homeMenuBtn)
        homeMenuBtn.setOnClickListener { showHomeMenu(it) }

        onBackPressedDispatcher.addCallback(this, backToHome)

        listOf(scanBtn, saveBtn, shareBtn, copyBtn, copyTextBtn, scanAgainBtn, backBtn, moreBtn, historyBtn, homeMenuBtn)
            .forEach { addPressFeedback(it) }

        scanBtn.setOnClickListener { startScan() }
        scanAgainBtn.setOnClickListener { startScan() }
        backBtn.setOnClickListener { showHome() }
        historyBtn.setOnClickListener { historyLauncher.launch(Intent(this, HistoryActivity::class.java)) }
        saveBtn.setOnClickListener { savePdf() }
        shareBtn.setOnClickListener { chooseShareSize() }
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
            handleShared(intent)
        }
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(autoSave)
        saveTextNow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShared(intent)
    }

    /** Images or PDFs sent to ScanX from another app's Share menu. */
    private fun handleShared(intent: Intent?) {
        intent ?: return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE -> (
                if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            ).orEmpty()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        intent.action = null // don't import again after rotation or theme change
        if (uris.isNotEmpty()) buildSearchablePdf(uris)
    }

    override fun onStop() {
        super.onStop()
        stopReading()
    }

    override fun onDestroy() {
        sweep?.cancel()
        tts?.shutdown()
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

    private var captureMode = CaptureMode.NORMAL

    private fun startScan(mode: CaptureMode = CaptureMode.NORMAL) {
        captureMode = mode
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(mode.pageLimit)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { sender ->
                Lock.expectingReturn = true
                scanLauncher.launch(IntentSenderRequest.Builder(sender).build())
            }
            .addOnFailureListener {
                Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show()
            }
    }

    /**
     * Runs on-device OCR on each page and saves a new scan whose PDF carries the recognised text
     * invisibly under each page image, so it can be searched, selected and copied in any reader.
     */
    private fun buildSearchablePdf(pages: List<Uri>, mode: CaptureMode = CaptureMode.NORMAL) {
        saveTextNow()
        stopReading()
        if (result.visibility == View.VISIBLE) {
            result.visibility = View.GONE
            home.visibility = View.VISIBLE
            home.alpha = 1f
            backToHome.isEnabled = false
        }
        setBusy(true)
        setStatus(getString(R.string.reading), resources.getQuantityString(R.plurals.pages, pages.size, pages.size))
        val started = System.currentTimeMillis()
        thread {
            val work = File(cacheDir, "incoming").apply { deleteRecursively(); mkdirs() }
            try {
                var thumb: Bitmap? = null
                // Images are re-encoded and PDFs rendered to page images first.
                var files = Capture.toPageFiles(this, pages, work)
                if (mode == CaptureMode.ID_CARD && files.isNotEmpty()) {
                    val card = File(work, "id_card.jpg")
                    Capture.composeIdCard(files[0], files.getOrNull(1), card)
                    files = listOf(card)
                }
                val read = files.mapNotNull { jpg ->
                    val bitmap = Ocr.loadBitmap(jpg) ?: return@mapNotNull null
                    val ocr = Ocr.recognize(bitmap)
                    if (thumb == null) thumb = scaledCopy(bitmap, 900)
                    bitmap.recycle()
                    jpg to ocr
                }
                if (read.isEmpty()) throw IllegalStateException("No pages")
                val scan = ScanStore.create(this, read) // auto-named from the first line of text
                work.deleteRecursively()
                val text = ScanStore.text(scan)

                // Let the scan-line sweep play at least one full pass, even on fast single pages.
                val elapsed = System.currentTimeMillis() - started
                if (elapsed < 1800) Thread.sleep(1800 - elapsed)

                runOnUiThread {
                    setBusy(false)
                    showResult(scan, text, thumb, fresh = true)
                    afterCapture(scan, text, mode)
                }
            } catch (e: Exception) {
                work.deleteRecursively()
                runOnUiThread {
                    setBusy(false)
                    setStatus(getString(R.string.ready), getString(R.string.ready_detail))
                    Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show()
                }
            }
        }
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
    private fun openScan(id: String, keepTitle: Boolean = false) {
        saveTextNow()
        val freshHeader = keepTitle && resultTitle.text == getString(R.string.scan_complete)
        background({
            val scan = ScanStore.get(this, id) ?: throw IllegalStateException("Missing scan")
            val thumb = scan.pages.firstOrNull()?.let { Ocr.loadBitmap(it, 1400) }
            Triple(scan, ScanStore.text(scan), thumb)
        }) { (scan, text, thumb) -> showResult(scan, text, thumb, fresh = freshHeader) }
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
        stopReading()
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
            if (speaking) R.string.stop_reading else R.string.read_aloud,
            R.string.manage_pages, R.string.annotate, R.string.filters, R.string.sign, R.string.translate,
            R.string.add_expense, R.string.save_contact, R.string.watermark,
            R.string.export_word, R.string.table_csv, R.string.export_images, R.string.share_images,
            R.string.protect, R.string.move_to_folder, R.string.rename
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
                R.string.manage_pages -> editWith(PagesActivity::class.java, PagesActivity.EXTRA_ID)
                R.string.sign -> editWith(SignatureActivity::class.java, SignatureActivity.EXTRA_ID)
                R.string.move_to_folder -> moveToFolder()
                R.string.read_aloud -> readAloud()
                R.string.stop_reading -> stopReading()
                R.string.add_expense -> addExpense()
                R.string.table_csv -> tableToCsv()
                R.string.annotate -> editWith(AnnotateActivity::class.java, AnnotateActivity.EXTRA_ID)
                R.string.filters -> chooseFilter()
                R.string.save_contact -> offerContact(currentText, quiet = false)
                R.string.watermark -> askWatermark()
            }
            true
        }
        withIcons(popup)
        popup.show()
    }

    private fun editWith(screen: Class<*>, extra: String) {
        val scan = current ?: return
        saveTextNow()
        editLauncher.launch(Intent(this, screen).putExtra(extra, scan.id))
    }

    private fun moveToFolder() {
        val scan = current ?: return
        background({ ScanStore.list(this).map { it.folder }.filter { it.isNotEmpty() }.distinct().sorted() }) { names ->
            FolderPicker.show(this, names, scan.folder) { chosen ->
                background({ ScanStore.setFolder(scan, chosen) }) { current = it }
            }
        }
    }

    /** Menu icons: one line-icon per action, tinted to the text colour. */
    private val menuIcons = mapOf(
        R.string.scan_batch to R.drawable.m_batch, R.string.scan_id_card to R.drawable.m_id,
        R.string.scan_business_card to R.drawable.m_card, R.string.scan_code to R.drawable.m_qr,
        R.string.expenses to R.drawable.m_receipt, R.string.ocr_language to R.drawable.m_lang_text,
        R.string.lock_toggle to R.drawable.m_lock, R.string.theme to R.drawable.m_theme,
        R.string.language to R.drawable.m_globe, R.string.backup to R.drawable.m_backup,
        R.string.restore to R.drawable.m_restore, R.string.read_aloud to R.drawable.m_speaker,
        R.string.stop_reading to R.drawable.m_stop, R.string.manage_pages to R.drawable.m_grid,
        R.string.annotate to R.drawable.m_pen, R.string.filters to R.drawable.m_filter,
        R.string.sign to R.drawable.m_sign, R.string.translate to R.drawable.m_translate,
        R.string.add_expense to R.drawable.m_receipt, R.string.save_contact to R.drawable.m_contact,
        R.string.watermark to R.drawable.m_watermark, R.string.export_word to R.drawable.m_doc,
        R.string.table_csv to R.drawable.m_table, R.string.export_images to R.drawable.m_image,
        R.string.share_images to R.drawable.m_share, R.string.protect to R.drawable.m_lock,
        R.string.move_to_folder to R.drawable.m_folder, R.string.rename to R.drawable.m_rename
    )

    private fun withIcons(popup: PopupMenu) {
        try {
            val tint = android.content.res.ColorStateList.valueOf(getColor(R.color.ink))
            for (i in 0 until popup.menu.size()) {
                val item = popup.menu.getItem(i)
                menuIcons[item.itemId]?.let { item.setIcon(it); item.iconTintList = tint }
            }
            popup.setForceShowIcon(true)
        } catch (_: Exception) {
        }
    }

    // ---- Home menu: tools and settings ----

    private fun showHomeMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val m = popup.menu
        m.add(0, R.string.scan_batch, 0, R.string.scan_batch)
        m.add(0, R.string.scan_id_card, 0, R.string.scan_id_card)
        m.add(0, R.string.scan_business_card, 0, R.string.scan_business_card)
        m.add(0, R.string.scan_code, 0, R.string.scan_code)
        m.add(0, R.string.expenses, 1, R.string.expenses)
        m.add(1, R.string.ocr_language, 2, R.string.ocr_language)
        m.add(1, R.string.lock_toggle, 2, R.string.lock_toggle).apply {
            isCheckable = true
            isChecked = Lock.isEnabled(this@MainActivity)
        }
        m.add(1, R.string.theme, 3, R.string.theme)
        m.add(1, R.string.language, 4, R.string.language)
        m.add(2, R.string.backup, 5, R.string.backup)
        m.add(2, R.string.restore, 6, R.string.restore)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                R.string.scan_code -> scanCode()
                R.string.scan_batch -> startScan(CaptureMode.BATCH)
                R.string.scan_id_card -> startScan(CaptureMode.ID_CARD)
                R.string.scan_business_card -> startScan(CaptureMode.BUSINESS_CARD)
                R.string.ocr_language -> chooseOcrLanguage()
                R.string.expenses -> startActivity(Intent(this, ExpensesActivity::class.java))
                R.string.lock_toggle -> toggleLock()
                R.string.theme -> chooseTheme()
                R.string.language -> chooseLanguage()
                R.string.backup -> {
                    Lock.expectingReturn = true
                    val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                    backupLauncher.launch("ScanX-backup-$day.zip")
                }
                R.string.restore -> {
                    Lock.expectingReturn = true
                    restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed"))
                }
            }
            true
        }
        withIcons(popup)
        popup.show()
    }

    /** Turning the lock on or off asks for the fingerprint, face or screen lock first. */
    private fun toggleLock() {
        if (!Lock.canUse(this)) {
            Toast.makeText(this, R.string.lock_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val turnOn = !Lock.isEnabled(this)
        Lock.prompt(this, getString(R.string.unlock_title)) { ok ->
            if (!ok) return@prompt
            Lock.setEnabled(this, turnOn)
            toast(if (turnOn) R.string.lock_on else R.string.lock_off)
        }
    }

    private fun chooseTheme() {
        val labels = arrayOf(getString(R.string.theme_system), getString(R.string.theme_light), getString(R.string.theme_dark))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.theme)
            .setSingleChoiceItems(labels, Prefs.theme(this)) { d, which ->
                d.dismiss()
                Prefs.setTheme(this, which)
            }
            .show()
    }

    private fun chooseLanguage() {
        val tags = arrayOf("", "en", "fr")
        val labels = arrayOf(getString(R.string.language_system), "English", "Français")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.language)
            .setSingleChoiceItems(labels, tags.indexOf(Prefs.language()).coerceAtLeast(0)) { d, which ->
                d.dismiss()
                Prefs.setLanguage(tags[which])
            }
            .show()
    }

    // ---- QR and barcodes ----

    private fun scanCode() {
        try {
            Lock.expectingReturn = true
            com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(this).startScan()
                .addOnSuccessListener { showCode(it) }
                .addOnFailureListener { toast(R.string.code_failed) }
        } catch (e: Exception) {
            toast(R.string.code_failed)
        }
    }

    private fun showCode(code: com.google.mlkit.vision.barcode.common.Barcode) {
        val raw = code.rawValue ?: code.displayValue ?: return
        val url = code.url?.url ?: raw.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        val wifi = code.wifi
        val (title, body, copyValue) = when {
            wifi != null -> Triple(getString(R.string.code_wifi),
                getString(R.string.code_wifi_value, wifi.ssid.orEmpty(), wifi.password.orEmpty()), wifi.password ?: raw)
            url != null -> Triple(getString(R.string.code_link), url, url)
            code.format in listOf(
                com.google.mlkit.vision.barcode.common.Barcode.FORMAT_EAN_13,
                com.google.mlkit.vision.barcode.common.Barcode.FORMAT_EAN_8,
                com.google.mlkit.vision.barcode.common.Barcode.FORMAT_UPC_A,
                com.google.mlkit.vision.barcode.common.Barcode.FORMAT_UPC_E
            ) -> Triple(getString(R.string.code_product), raw, raw)
            else -> Triple(getString(R.string.code_text), raw, raw)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(body)
            .setNegativeButton(R.string.copy) { _, _ -> copyToClipboard(copyValue) }
        if (url != null) {
            dialog.setPositiveButton(R.string.open) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: Exception) {
                    toast(R.string.error_generic)
                }
            }
        } else {
            dialog.setPositiveButton(R.string.share) { _, _ ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, raw), null))
            }
        }
        dialog.show()
    }

    // ---- Read aloud ----

    private fun readAloud() {
        val text = currentText.trim()
        if (text.isEmpty()) {
            toast(R.string.nothing_to_read)
            return
        }
        background({ Lang.detect(text) }) { tag ->
            readAloud(text, if (tag.isEmpty()) java.util.Locale.getDefault() else java.util.Locale.forLanguageTag(tag))
        }
    }

    private fun readAloud(text: String, locale: java.util.Locale) {
        val ready = tts
        if (ready != null) {
            speak(ready, text, locale)
            return
        }
        tts = android.speech.tts.TextToSpeech(this) { status ->
            val engine = tts
            if (status != android.speech.tts.TextToSpeech.SUCCESS || engine == null) {
                tts = null
                toast(R.string.tts_unavailable)
            } else {
                engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { if (id == "last") runOnUiThread { speaking = false } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { runOnUiThread { speaking = false } }
                })
                speak(engine, text, locale)
            }
        }
    }

    private fun speak(engine: android.speech.tts.TextToSpeech, text: String, locale: java.util.Locale) {
        if (engine.setLanguage(locale) < android.speech.tts.TextToSpeech.LANG_AVAILABLE) engine.setLanguage(java.util.Locale.getDefault())
        val max = android.speech.tts.TextToSpeech.getMaxSpeechInputLength() - 100
        val chunks = text.split(Regex("\\n\\s*\\n")).flatMap { it.chunked(max) }.filter { it.isNotBlank() }
        engine.stop()
        chunks.forEachIndexed { i, chunk ->
            val mode = if (i == 0) android.speech.tts.TextToSpeech.QUEUE_FLUSH else android.speech.tts.TextToSpeech.QUEUE_ADD
            engine.speak(chunk, mode, null, if (i == chunks.size - 1) "last" else "part$i")
        }
        speaking = chunks.isNotEmpty()
    }

    private fun stopReading() {
        tts?.stop()
        speaking = false
    }

    // ---- After a capture: batch naming, business cards, receipts ----

    private fun afterCapture(scan: Scan, text: String, mode: CaptureMode) {
        when (mode) {
            CaptureMode.BATCH -> promptText(R.string.name_batch, scan.title) { name ->
                if (name.isNotBlank()) background({ ScanStore.rename(scan, name.trim()) }) {
                    current = it
                    resultTitle.text = it.title
                }
            }
            CaptureMode.BUSINESS_CARD -> offerContact(text, quiet = false)
            else -> if (ReceiptParser.looksLikeReceipt(text)) {
                com.google.android.material.snackbar.Snackbar
                    .make(findViewById(android.R.id.content), R.string.receipt_detected, 8000)
                    .setAction(R.string.add_expense) { addExpense() }
                    .show()
            }
        }
    }

    /** Fills Android's new-contact screen with the name, phones, email and company found. */
    private fun offerContact(text: String, quiet: Boolean) {
        val c = Capture.parseContact(text)
        if (c.phones.isEmpty() && c.emails.isEmpty() && c.name.isEmpty()) {
            if (!quiet) toast(R.string.contact_none)
            return
        }
        val summary = listOf(c.name, c.company, c.phones.joinToString("\n"), c.emails.joinToString("\n"))
            .filter { it.isNotBlank() }.joinToString("\n")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.save_contact)
            .setMessage(summary)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val i = Intent(android.provider.ContactsContract.Intents.Insert.ACTION).apply {
                    type = android.provider.ContactsContract.RawContacts.CONTENT_TYPE
                    if (c.name.isNotEmpty()) putExtra(android.provider.ContactsContract.Intents.Insert.NAME, c.name)
                    if (c.company.isNotEmpty()) putExtra(android.provider.ContactsContract.Intents.Insert.COMPANY, c.company)
                    c.phones.getOrNull(0)?.let { putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, it) }
                    c.phones.getOrNull(1)?.let { putExtra(android.provider.ContactsContract.Intents.Insert.SECONDARY_PHONE, it) }
                    c.emails.getOrNull(0)?.let { putExtra(android.provider.ContactsContract.Intents.Insert.EMAIL, it) }
                    c.emails.getOrNull(1)?.let { putExtra(android.provider.ContactsContract.Intents.Insert.SECONDARY_EMAIL, it) }
                }
                try {
                    Lock.expectingReturn = true
                    startActivity(i)
                } catch (e: Exception) {
                    toast(R.string.error_generic)
                }
            }
            .show()
    }

    private fun chooseOcrLanguage() {
        val labels = arrayOf(getString(R.string.ocr_auto), getString(R.string.ocr_latin), getString(R.string.ocr_chinese))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ocr_language)
            .setSingleChoiceItems(labels, Prefs.ocrMode(this)) { d, which ->
                d.dismiss()
                Prefs.setOcrMode(this, which)
            }
            .show()
    }

    // ---- Filters and watermark ----

    private fun chooseFilter() {
        val scan = current ?: return
        val labels = arrayOf(
            getString(R.string.filter_magic), getString(R.string.filter_gray),
            getString(R.string.filter_bw), getString(R.string.filter_original)
        )
        val kinds = intArrayOf(Filters.MAGIC, Filters.GRAY, Filters.BW, Filters.ORIGINAL)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.filters)
            .setItems(labels) { _, which ->
                saveTextNow()
                toast(R.string.saving)
                background({ Filters.applyToScan(this, scan, kinds[which]) }) { openScan(scan.id, keepTitle = true) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askWatermark() {
        val scan = current ?: return
        promptText(R.string.watermark, getString(R.string.watermark_default)) { text ->
            if (text.isBlank()) return@promptText
            background({ Exporter.saveWatermarked(this, scan.pdf, scan.title, text) }) { file ->
                toast(R.string.watermark_saved)
                try {
                    Lock.expectingReturn = true
                    startActivity(Intent.createChooser(Exporter.shareFileIntent(this, file, "application/pdf"), null))
                } catch (_: Exception) {
                }
            }
        }
    }

    // ---- Receipts ----

    private fun addExpense() {
        val scan = current ?: return
        val guess = ReceiptParser.parse(currentText)
        fun field(hint: Int, value: String, type: Int) = EditText(this).apply {
            setHint(hint)
            setText(value)
            inputType = type
        }
        val vendor = field(R.string.vendor, guess.vendor.ifEmpty { scan.title }, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        val date = field(R.string.date, guess.date, InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE)
        val total = field(R.string.amount, guess.total, InputType.TYPE_CLASS_TEXT)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            listOf(vendor, date, total).forEach { addView(it, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT) }
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_expense)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val amount = ReceiptParser.toNumber(total.text.toString())
            if (amount == null || amount <= 0) {
                toast(R.string.expense_invalid)
                return@setOnClickListener
            }
            dialog.dismiss()
            val e = Expense(System.currentTimeMillis(), vendor.text.toString().trim(), date.text.toString().trim(), amount, scan.id)
            background({
                ExpenseStore.add(this, e)
                if (scan.folder.isEmpty()) ScanStore.setFolder(scan, getString(R.string.folder_receipts)) else scan
            }) {
                current = it
                toast(R.string.expense_added)
            }
        }
    }

    private fun tableToCsv() {
        val scan = current ?: return
        background({
            val csv = TableReader.toCsv(ScanStore.pageOcr(scan)) ?: return@background null
            Exporter.saveCsv(this, csv, scan.title)
        }) { file ->
            if (file == null) {
                toast(R.string.table_none)
                return@background
            }
            Toast.makeText(this, R.string.table_saved, Toast.LENGTH_LONG).show()
            try {
                Lock.expectingReturn = true
                startActivity(Intent.createChooser(Exporter.shareFileIntent(this, file, "text/csv"), null))
            } catch (_: Exception) {
            }
        }
    }

    // ---- Share size ----

    private fun chooseShareSize() {
        val scan = current ?: return
        background({ scan.pdf.length() }) { bytes ->
            val labels = arrayOf(
                getString(R.string.size_original, android.text.format.Formatter.formatShortFileSize(this, bytes)),
                getString(R.string.size_medium),
                getString(R.string.size_small)
            )
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.share_size)
                .setItems(labels) { _, which ->
                    val size = when (which) { 1 -> PdfSize.MEDIUM; 2 -> PdfSize.SMALL; else -> PdfSize.ORIGINAL }
                    if (size == PdfSize.ORIGINAL) sharePdf(scan.pdf)
                    else {
                        toast(R.string.preparing)
                        background({ ScanStore.compressed(this, scan, size) }) { sharePdf(it) }
                    }
                }
                .show()
        }
    }

    private fun saveImages() {
        val scan = current ?: return
        background({ Exporter.saveImages(this, scan.pages, scan.title) }) { toast(R.string.images_saved) }
    }

    private fun shareImages() {
        val scan = current ?: return
        try {
            Lock.expectingReturn = true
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

    private val translateTargets = listOf("en", "fr", "zh")

    private fun langName(tag: String) =
        java.util.Locale.forLanguageTag(tag).getDisplayLanguage(resources.configuration.locales[0])
            .replaceFirstChar { it.titlecase(resources.configuration.locales[0]) }

    /** Detects the scan's language, then offers the other languages to translate into. */
    private fun chooseTranslation() {
        if (currentText.isBlank()) {
            toast(R.string.nothing_to_translate)
            return
        }
        val text = currentText
        background({ Lang.detect(text) }) { tag ->
            val code = Lang.translateCode(tag)
            if (code == null) chooseSource() else chooseTarget(code, tag)
        }
    }

    private fun chooseSource() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.translate_from)
            .setItems(translateTargets.map { langName(it) }.toTypedArray()) { _, which ->
                val tag = translateTargets[which]
                chooseTarget(Lang.translateCode(tag) ?: return@setItems, tag)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun chooseTarget(sourceCode: String, sourceTag: String) {
        val targets = translateTargets.filter { it != sourceTag }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.translate_detected, langName(sourceTag)))
            .setItems(targets.map { getString(R.string.translate_into, langName(it)) }.toTypedArray()) { _, which ->
                translate(sourceCode, Lang.translateCode(targets[which]) ?: return@setItems)
            }
            .setNeutralButton(R.string.translate_other_source) { _, _ -> chooseSource() }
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
    private fun sharePdf(pdf: File) {
        val scan = current ?: return
        try {
            Lock.expectingReturn = true
            startActivity(Intent.createChooser(Exporter.sharePdfIntent(this, pdf, scan.title, currentText), null))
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
