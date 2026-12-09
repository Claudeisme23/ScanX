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
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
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

    companion object {
        /** Sent by the Quick Settings tile: open straight into the scanner. */
        const val ACTION_SCAN = "com.scanx.app.action.SCAN"
    }

    private var pendingScan = false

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
    private lateinit var busy: View
    private lateinit var homeContent: android.view.ViewGroup
    private lateinit var scanList: androidx.recyclerview.widget.RecyclerView
    private lateinit var chips: com.google.android.material.chip.ChipGroup
    private lateinit var homeEmpty: TextView
    private lateinit var pagePane: View
    private lateinit var textPane: View
    private lateinit var pageTab: com.google.android.material.button.MaterialButton
    private lateinit var textTab: com.google.android.material.button.MaterialButton
    private lateinit var translationCard: View
    private lateinit var translationLabel: TextView
    private lateinit var translationText: TextView
    private lateinit var dateChip: com.google.android.material.button.MaterialButton
    private var isBusy = false
    private var pageIndex = 0
    private var textMode = false
    private var dateItem: Detect.Item? = null

    private var sweep: ObjectAnimator? = null
    private val dp get() = resources.displayMetrics.density
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val autoSave = Runnable { saveTextNow() }

    /** ScanX's own camera, for phones without Google Play services. */
    private val cameraLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode != RESULT_OK) { pendingRetake = null; return@registerForActivityResult }
            val pages = CameraScanActivity.pageFiles(res.data).map { Uri.fromFile(it) }
            if (pages.isNotEmpty()) buildSearchablePdf(pages, captureMode)
        }

    private val codeLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val d = res.data
            if (res.resultCode != RESULT_OK || d == null) return@registerForActivityResult
            val raw = d.getStringExtra(CameraScanActivity.RESULT_CODE_RAW) ?: return@registerForActivityResult
            val ssid = d.getStringExtra(CameraScanActivity.RESULT_WIFI_SSID)
            showCodeParts(raw, d.getStringExtra(CameraScanActivity.RESULT_CODE_URL),
                d.getIntExtra(CameraScanActivity.RESULT_CODE_FORMAT, 0),
                ssid != null || d.getStringExtra(CameraScanActivity.RESULT_WIFI_PASS) != null,
                ssid, d.getStringExtra(CameraScanActivity.RESULT_WIFI_PASS))
        }

    private fun openOwnCamera(mode: CaptureMode, limit: Int = mode.pageLimit) {
        captureMode = mode
        try {
            cameraLauncher.launch(CameraScanActivity.pagesIntent(this, limit))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.error_generic, Toast.LENGTH_LONG).show()
        }
    }

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            if (res.resultCode != RESULT_OK) { pendingRetake = null; return@registerForActivityResult }
            val scan = GmsDocumentScanningResult.fromActivityResultIntent(res.data)
            val pages = scan?.pages?.map { it.imageUri }.orEmpty()
            if (pages.isNotEmpty()) buildSearchablePdf(pages, captureMode)
        }

    /** A reminder waiting on the notification permission answer. */
    private var pendingReminder: (() -> Unit)? = null
    private val notifyPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val go = pendingReminder
            pendingReminder = null
            if (granted) go?.invoke() else toast(R.string.reminder_need_permission)
        }
    private var pendingOpenId: String? = null

    private val historyLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val openId = res.data?.getStringExtra(HistoryActivity.EXTRA_OPEN_ID)
            refreshHome()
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

    /** Open file: PDF, HTML or images, picked through the system file picker (no storage permission). */
    private val openFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) openDocument(uri)
        }

    /** Export as: the user picks where the file goes; [pendingExport] says what to write there. */
    private var pendingExport: ((java.io.OutputStream) -> Unit)? = null
    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val uri = res.data?.data
            val write = pendingExport
            pendingExport = null
            if (res.resultCode != RESULT_OK || uri == null || write == null) return@registerForActivityResult
            background({
                contentResolver.openOutputStream(uri, "wt")?.use { write(it) } ?: throw IllegalStateException()
            }) { toast(R.string.export_saved) }
        }

    private val restoreLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            toast(R.string.restore_working)
            io.execute {
                // Backups from Backup and sync are encrypted: ask for their password.
                val encrypted = try {
                    contentResolver.openInputStream(uri)?.use { s ->
                        val head = ByteArray(9)
                        var n = 0
                        while (n < head.size) { val r = s.read(head, n, head.size - n); if (r <= 0) break; n += r }
                        SecureBackup.isEncrypted(head)
                    } ?: false
                } catch (_: Exception) { false }
                if (encrypted) { runOnUiThread { if (!isFinishing) askBackupPassword(uri) }; return@execute }
                val added = try {
                    contentResolver.openInputStream(uri)?.use { Backup.restore(this, it) } ?: -1
                } catch (e: Exception) {
                    -1
                }
                runOnUiThread { restored(added) }
            }
        }

    private fun restored(added: Int) {
        if (added < 0) toast(R.string.restore_invalid)
        else Toast.makeText(this, resources.getQuantityString(R.plurals.restored, added, added), Toast.LENGTH_SHORT).show()
        if (added > 0) refreshHome()
    }

    /** Restoring an encrypted backup file picked by hand: its password first. */
    private fun askBackupPassword(uri: Uri) {
        val field = EditText(this).apply {
            setHint(R.string.sync_password_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(field, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.backup_password_title)
            .setMessage(R.string.sync_restore_password)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.restore_selected) { _, _ ->
                val pw = field.text.toString()
                toast(R.string.restore_working)
                io.execute {
                    var wrong = false
                    val added = try {
                        contentResolver.openInputStream(uri)?.use { Sync.restoreFrom(this, it, pw) } ?: -1
                    } catch (e: SecureBackup.WrongPasswordException) {
                        wrong = true; -1
                    } catch (e: Exception) {
                        -1
                    }
                    runOnUiThread {
                        if (wrong) { toast(R.string.sync_err_password); askBackupPassword(uri) } else restored(added)
                    }
                }
            }
            .show()
    }

    /** Back from the result screen returns home instead of closing the app. */
    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showHome()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The launch screen draws the mark, then glides into the home logo (see handOffFromSplash).
        val splash = try { installSplashScreen() } catch (_: Exception) { null }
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
        busy = findViewById(R.id.busy)
        homeContent = findViewById(R.id.homeContent)
        scanList = findViewById(R.id.scanList)
        chips = findViewById(R.id.chips)
        homeEmpty = findViewById(R.id.homeEmpty)
        pagePane = findViewById(R.id.pagePane)
        textPane = findViewById(R.id.textPane)
        pageTab = findViewById(R.id.pageTab)
        textTab = findViewById(R.id.textTab)
        translationCard = findViewById(R.id.translationCard)
        translationLabel = findViewById(R.id.translationLabel)
        translationText = findViewById(R.id.translationText)
        dateChip = findViewById(R.id.dateChip)
        val backBtn = findViewById<Button>(R.id.backBtn)
        val moreBtn = findViewById<Button>(R.id.moreBtn)
        val homeMenuBtn = findViewById<Button>(R.id.homeMenuBtn)
        val exportBtn = findViewById<Button>(R.id.exportBtn)
        homeMenuBtn.setOnClickListener { showHomeMenu(it) }

        onBackPressedDispatcher.addCallback(this, backToHome)

        val tools = listOf(R.id.toolFilter, R.id.toolRotate, R.id.toolReorder, R.id.toolSign, R.id.toolMarkup,
            R.id.findBtn, R.id.redactBtn, R.id.speakBtn, R.id.insertBtn, R.id.closeTranslationBtn)
            .map { findViewById<View>(it) }
        (listOf(scanBtn, copyTextBtn, backBtn, moreBtn, homeMenuBtn, exportBtn, pageTab, textTab, dateChip) + tools)
            .forEach { addPressFeedback(it) }

        scanBtn.setOnClickListener { showNewScanSheet() }
        backBtn.setOnClickListener { showHome() }
        moreBtn.setOnClickListener { showMoreMenu(it) }
        exportBtn.setOnClickListener { showExportSheet() }
        resultTitle.setOnClickListener { renameCurrent() }
        pageTab.setOnClickListener { selectTab(text = false) }
        textTab.setOnClickListener { selectTab(text = true) }
        findViewById<View>(R.id.toolFilter).setOnClickListener { chooseFilter() }
        findViewById<View>(R.id.toolRotate).setOnClickListener { rotatePage() }
        findViewById<View>(R.id.toolReorder).setOnClickListener { editWith(PagesActivity::class.java, PagesActivity.EXTRA_ID) }
        findViewById<View>(R.id.toolSign).setOnClickListener { editWith(SignatureActivity::class.java, SignatureActivity.EXTRA_ID) }
        findViewById<View>(R.id.toolMarkup).setOnClickListener { editWith(AnnotateActivity::class.java, AnnotateActivity.EXTRA_ID) }
        findViewById<View>(R.id.findBtn).setOnClickListener { findReplace() }
        findViewById<View>(R.id.redactBtn).setOnClickListener { redact() }
        findViewById<View>(R.id.speakBtn).setOnClickListener { if (speaking) stopReading() else readAloud() }
        copyTextBtn.setOnClickListener { copyText() }
        dateChip.setOnClickListener { dateItem?.let { actOn(it, currentText) } }
        findViewById<View>(R.id.insertBtn).setOnClickListener { insertTranslation() }
        findViewById<View>(R.id.closeTranslationBtn).setOnClickListener { Motion.fade(translationCard, false) }
        // Tap the page to open it full screen; swipe it sideways to change page.
        val previewGestures = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onSingleTapUp(e: android.view.MotionEvent): Boolean { openViewer(); return true }
            override fun onFling(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, vx: Float, vy: Float): Boolean {
                if (kotlin.math.abs(vx) < kotlin.math.abs(vy) || (current?.pageCount ?: 0) < 2) return false
                showPage(if (vx < 0) pageIndex + 1 else pageIndex - 1)
                return true
            }
        })
        preview.setOnTouchListener { v, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_UP) v.performClick()
            previewGestures.onTouchEvent(e)
        }
        preview.setOnClickListener { }
        setupHomeList()
        Sheets.segment(listOf(pageTab, textTab), 0)

        recognized.doAfterTextChanged { editable ->
            if (settingText) return@doAfterTextChanged
            currentText = editable?.toString().orEmpty()
            copyTextBtn.isEnabled = currentText.isNotBlank()
            main.removeCallbacks(autoSave)
            main.postDelayed(autoSave, 700)
        }

        // Start the intro once the first frame is laid out, so it isn't lost behind the launch screen.
        if (savedInstanceState == null && !Motion.reduced(this)) {
            busy.visibility = View.VISIBLE
            status.text = ""
            detail.text = ""
            logo.alpha = 0f
            homeParts().forEach { it.alpha = 0f }
            var handled = false
            try {
                splash?.setOnExitAnimationListener { provider ->
                    handled = true
                    handOffFromSplash(provider)
                }
            } catch (_: Exception) {}
            // No launch screen this time (or it was skipped): play the full intro here.
            logo.postDelayed({ if (!handled && !introStarted) playIntro(drawMark = true) }, 1200)
        }
        if (savedInstanceState == null) {
            val plainLaunch = intent?.action == null || intent?.action == Intent.ACTION_MAIN
            handleShared(intent)
            if (plainLaunch) logo.postDelayed({ firstRunExtras() }, 1900)
        }
        setupLookup()
    }

    override fun onUnlocked() {
        pendingOpenId?.let { id ->
            pendingOpenId = null
            logo.post { try { openScan(id) } catch (_: Exception) {} }
        }
        if (pendingScan) {
            pendingScan = false
            logo.post { startScan() }
        }
    }

    /** The tour on first launch; after a crash, an offer to send a report. */
    private fun firstRunExtras() {
        if (isFinishing || result.visibility == View.VISIBLE) return
        if (!Tour.isDone(this)) {
            Tour.show(this)
            return
        }
        background({ Feedback.takeNewCrash(this) }) { crashed ->
            if (!crashed) return@background
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.crash_title)
                .setMessage(R.string.crash_message)
                .setNegativeButton(R.string.not_now, null)
                .setPositiveButton(R.string.feedback_send) { _, _ -> sendFeedback() }
                .show()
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
        intent.getStringExtra(Reminders.EXTRA_OPEN_SCAN)?.let { id ->
            intent.removeExtra(Reminders.EXTRA_OPEN_SCAN)
            pendingOpenId = id
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
                (!Lock.isEnabled(this) || !Lock.locked)) onUnlocked()
            return
        }
        if (intent.action == ACTION_SCAN) {
            intent.action = null
            pendingScan = true
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
                (!Lock.isEnabled(this) || !Lock.locked)) onUnlocked()
            return
        }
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
        if (uris.size == 1) openDocument(uris[0]) else if (uris.isNotEmpty()) buildSearchablePdf(uris)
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

    /** Blurry pages of a fresh scan the user chose to retake: the next capture replaces them. */
    private class Retake(val scanId: String, val pages: List<Int>)
    private var pendingRetake: Retake? = null

    private fun startScan(mode: CaptureMode = CaptureMode.NORMAL, retake: Retake? = null) {
        captureMode = mode
        pendingRetake = retake
        val limit = if (retake == null || mode == CaptureMode.ID_CARD) mode.pageLimit else retake.pages.size.coerceIn(1, mode.pageLimit)
        if (!CameraScanActivity.hasPlayServices(this)) { openOwnCamera(mode, limit); return }
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(limit)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { sender ->
                Lock.expectingReturn = true
                scanLauncher.launch(IntentSenderRequest.Builder(sender).build())
            }
            // Play services is there but its scanner can't run (module missing or blocked): use our own camera.
            .addOnFailureListener { openOwnCamera(mode, limit) }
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
        val retake = pendingRetake
        pendingRetake = null
        val filter = Prefs.scanFilter(this)
        val autoRotate = Prefs.autoRotate(this)
        val blurCheck = Prefs.blurCheck(this)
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
                val originals = mutableListOf<File?>()
                val blurry = mutableListOf<Int>()
                val read = files.mapIndexedNotNull { i, jpg ->
                    // Camera and photo pages are cleaned, checked for blur and turned upright.
                    // Pages rendered from a PDF are already digital and stay as they are.
                    val cleaned = if (jpg.name.startsWith("pdf_")) null else try {
                        ScanCleanup.process(jpg, File(work, "clean_$i.jpg"), File(work, "orig_$i.jpg"),
                            filter, autoRotate, blurCheck, if (thumb == null) 900 else 0)
                    } catch (_: Throwable) { null }
                    if (cleaned != null) {
                        if (thumb == null) thumb = cleaned.thumb
                        if (cleaned.blurry) blurry.add(originals.size)
                        originals.add(cleaned.orig)
                        return@mapIndexedNotNull cleaned.page to cleaned.ocr
                    }
                    val bitmap = Ocr.loadBitmap(jpg) ?: return@mapIndexedNotNull null
                    val ocr = Ocr.recognize(bitmap)
                    if (thumb == null) thumb = scaledCopy(bitmap, 900)
                    bitmap.recycle()
                    originals.add(null)
                    jpg to ocr
                }
                if (read.isEmpty()) throw IllegalStateException("No pages")
                val old = retake?.let { ScanStore.get(this, it.scanId) }
                val scan = if (retake != null && old != null) {
                    // Retake: the new pages take the place of the blurry ones, in order.
                    val list = ScanStore.pageOcr(old).let { ocrs -> old.pages.zip(ocrs) }.toMutableList()
                    val extra = mutableListOf<Pair<File, PageOcr>>()
                    read.forEachIndexed { k, page ->
                        val at = retake.pages.getOrNull(k)
                        if (at != null && at in list.indices) list[at] = page else extra.add(page)
                    }
                    list.addAll(extra)
                    ScanStore.replacePages(this, old, list)
                } else ScanStore.create(this, read, originals = originals) // auto-named from the first line of text
                work.deleteRecursively()
                val text = ScanStore.text(scan)
                if (retake != null) thumb = scan.pages.firstOrNull()?.let { Ocr.loadBitmap(it, 1400) } ?: thumb

                // Let the scan-line sweep play at least one full pass, even on fast single pages.
                val elapsed = System.currentTimeMillis() - started
                if (elapsed < 1800) Thread.sleep(1800 - elapsed)

                runOnUiThread {
                    setBusy(false)
                    showResult(scan, text, thumb, fresh = true)
                    when {
                        retake != null -> Unit
                        receiptNext -> { receiptNext = false; addExpense() }
                        else -> afterCapture(scan, text, mode)
                    }
                    // After a retake, blurry new pages are named by where they now sit in the scan.
                    val blurryAt = if (retake == null) blurry else blurry.mapNotNull { retake.pages.getOrNull(it) }
                    if (blurryAt.isNotEmpty()) offerRetake(scan, blurryAt, mode)
                }
            } catch (e: Exception) {
                work.deleteRecursively()
                runOnUiThread {
                    receiptNext = false
                    setBusy(false)
                    Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * A quiet bar at the bottom: "Page 2 looks blurry" with Keep and Retake. Nothing waits on it;
     * Retake opens the scanner for just those pages and swaps them in.
     */
    private fun offerRetake(scan: Scan, pages: List<Int>, mode: CaptureMode) {
        try {
            val msg = if (pages.size == 1 && scan.pageCount == 1) getString(R.string.blurry_one)
            else resources.getQuantityString(R.plurals.blurry_pages, pages.size, pages.joinToString(", ") { (it + 1).toString() })
            val bar = com.google.android.material.snackbar.Snackbar
                .make(findViewById(android.R.id.content), msg, 12000)
                .setAction(R.string.retake) {
                    if (current?.id == scan.id) startScan(mode, Retake(scan.id, pages))
                }
            try {
                // A second, quieter choice next to Retake.
                val text = bar.view.findViewById<View>(com.google.android.material.R.id.snackbar_text)
                val row = text.parent as android.view.ViewGroup
                val keep = com.google.android.material.button.MaterialButton(
                    this, null, com.google.android.material.R.attr.snackbarButtonStyle
                ).apply {
                    setText(R.string.keep)
                    setOnClickListener { bar.dismiss() }
                }
                row.addView(keep, row.indexOfChild(text) + 1)
                bar.duration = com.google.android.material.snackbar.Snackbar.LENGTH_INDEFINITE
            } catch (_: Exception) {
            }
            bar.show()
        } catch (_: Exception) {
        }
    }

    private fun scaledCopy(bitmap: Bitmap, maxWidth: Int): Bitmap {
        val w = minOf(maxWidth, bitmap.width)
        // createScaledBitmap hands back the same bitmap when no scaling is needed, and the caller
        // recycles the original right after, so a small page always gets a real copy.
        if (w == bitmap.width) return bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
        return Bitmap.createScaledBitmap(bitmap, w, bitmap.height * w / bitmap.width, true)
    }

    /** While pages are read, the logo screen covers home with its sweeping scan line. */
    private fun setBusy(on: Boolean) {
        isBusy = on
        if (on && result.visibility == View.VISIBLE) {
            result.visibility = View.GONE
            home.visibility = View.VISIBLE
            home.alpha = 1f
            backToHome.isEnabled = false
        }
        scanBtn.isEnabled = !on
        if (on) {
            logo.alpha = 1f
            Motion.fade(busy, true)
            startSweep()
        } else {
            stopSweep()
            Motion.fade(busy, false)
            refreshHome()
        }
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
        val sameScan = current?.id == scan.id && result.visibility == View.VISIBLE
        current = scan
        resultTitle.text = scan.title
        setEditorText(text)
        recognized.scrollTo(0, 0)
        updateDateChip(text)
        if (!sameScan) {
            pageIndex = 0
            translationCard.visibility = View.GONE
            selectTab(text = false, animate = false)
        }
        pageIndex = pageIndex.coerceIn(0, (scan.pageCount - 1).coerceAtLeast(0))
        if (pageIndex == 0 && thumb != null) {
            preview.setImageBitmap(thumb)
            updatePageTag()
        } else showPage(pageIndex)
        if (sameScan) return

        val enter = {
            home.visibility = View.GONE
            result.visibility = View.VISIBLE
            result.alpha = 1f
            backToHome.isEnabled = true
            // Header, switch, page and Export rise in one after another.
            listOf(R.id.resultHeader, R.id.segment, R.id.panes, R.id.exportBtn)
                .map { findViewById<View>(it) }
                .forEachIndexed { i, v ->
                    v.alpha = 0f
                    v.translationY = 24f * dp
                    if (v.id == R.id.panes) { v.scaleX = 0.97f; v.scaleY = 0.97f }
                    v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                        .setStartDelay(i * 60L).setDuration(420)
                        .setInterpolator(Motion.ease).start()
                }
            if (fresh) sweepPreview()
        }
        if (home.visibility == View.VISIBLE) home.animate().alpha(0f).scaleX(0.98f).scaleY(0.98f).setDuration(180)
            .withEndAction { home.scaleX = 1f; home.scaleY = 1f; enter() }.start()
        else enter()
    }

    private fun showHome() {
        stopReading()
        main.removeCallbacks(autoSave)
        saveTextNow()
        recognized.clearFocus()
        hideKeyboard()
        backToHome.isEnabled = false
        refreshHome()
        result.animate().alpha(0f).translationY(12f * dp).setDuration(160).withEndAction {
            result.visibility = View.GONE
            result.alpha = 1f
            result.translationY = 0f
            home.visibility = View.VISIBLE
            home.alpha = 0f
            home.scaleX = 0.98f
            home.scaleY = 0.98f
            home.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(Motion.ease).start()
        }.start()
    }

    // ---- Page / Text ----

    private fun selectTab(text: Boolean, animate: Boolean = true) {
        if (!text) { recognized.clearFocus(); hideKeyboard() }
        textMode = text
        Sheets.segment(listOf(pageTab, textTab), if (text) 1 else 0)
        val show = if (text) textPane else pagePane
        val hide = if (text) pagePane else textPane
        hide.visibility = View.GONE
        show.visibility = View.VISIBLE
        if (animate && !Motion.reduced(this)) {
            show.alpha = 0f
            show.translationX = (if (text) 18f else -18f) * dp
            show.animate().alpha(1f).translationX(0f).setDuration(260).setInterpolator(Motion.ease).start()
        }
    }

    private fun openViewer() {
        val scan = current ?: return
        saveTextNow()
        try {
            startActivity(Intent(this, ViewerActivity::class.java)
                .putExtra(ViewerActivity.EXTRA_ID, scan.id)
                .putExtra(ViewerActivity.EXTRA_PAGE, pageIndex))
            if (!Motion.reduced(this)) overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        } catch (_: Exception) { toast(R.string.error_generic) }
    }

    private fun updatePageTag() {
        val count = current?.pageCount ?: 0
        pageTag.text = if (count == 0) "" else getString(R.string.page_of, pageIndex + 1, count)
    }

    /** Shows page [index] (wrapping is not allowed: the ends just stay put). */
    private fun showPage(index: Int) {
        val scan = current ?: return
        val pages = scan.pages
        if (pages.isEmpty()) { preview.setImageDrawable(null); updatePageTag(); return }
        val target = index.coerceIn(0, pages.size - 1)
        val moving = target != pageIndex
        val forward = target > pageIndex
        pageIndex = target
        updatePageTag()
        val file = pages[target]
        background({ Ocr.loadBitmap(file, 1400) }) { bmp ->
            if (current?.id != scan.id || pageIndex != target) return@background
            if (!moving || Motion.reduced(this)) { preview.setImageBitmap(bmp); return@background }
            val shift = (if (forward) -1 else 1) * 24f * dp
            preview.animate().alpha(0f).translationX(shift).setDuration(120).withEndAction {
                preview.setImageBitmap(bmp)
                preview.translationX = -shift
                preview.animate().alpha(1f).translationX(0f).setDuration(220).setInterpolator(Motion.ease).start()
            }.start()
        }
    }

    /** Turns the page on screen a quarter turn clockwise and reads it again. */
    private fun rotatePage() {
        val scan = current ?: return
        saveTextNow()
        val index = pageIndex
        toast(R.string.saving)
        background({
            val pages = scan.pages
            val work = File(cacheDir, "rotate").apply { deleteRecursively(); mkdirs() }
            val list = pages.mapIndexed { i, file ->
                if (i != index) return@mapIndexed file to Ocr.forPage(file)
                val src = Ocr.loadBitmap(file, 3200) ?: throw IllegalStateException("No page")
                val m = android.graphics.Matrix().apply { postRotate(90f) }
                val turned = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
                if (turned !== src) src.recycle()
                val out = File(work, "page_$i.jpg")
                out.outputStream().use { turned.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                val ocr = try { Ocr.recognize(turned) } catch (_: Exception) { PageOcr(turned.width, turned.height, "", emptyList()) }
                turned.recycle()
                out to ocr
            }
            val updated = ScanStore.replacePages(this, scan, list)
            work.deleteRecursively()
            updated to ScanStore.text(updated)
        }) { (updated, text) ->
            current = updated
            setEditorText(text)
            pageIndex = -1 // force a reload of the same page
            showPage(index)
        }
    }

    /** "Dec 15 · Add to calendar" when the text mentions an upcoming date. */
    private fun updateDateChip(text: String) {
        dateItem = null
        dateChip.visibility = View.GONE
        val forId = current?.id
        background({
            val since = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            Detect.dates(text).firstOrNull { it.time >= since }
        }) { item ->
            if (item == null || current?.id != forId) return@background
            dateItem = item
            val label = java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault()).format(java.util.Date(item.time))
            dateChip.text = getString(R.string.date_chip, label)
            Motion.fade(dateChip, true)
        }
    }

    private fun insertTranslation() {
        val add = translationText.text.toString()
        if (add.isBlank()) return
        val at = recognized.selectionEnd.takeIf { recognized.hasFocus() && it >= 0 } ?: recognized.text.length
        val before = recognized.text.substring(0, at)
        val joined = (if (before.isNotEmpty() && !before.endsWith("\n")) "\n\n" else "") + add
        recognized.text.insert(at, joined) // through the watcher, so it is auto-saved
        Motion.fade(translationCard, false)
    }

    // ---- Home list ----

    private class HomeEntry(val scan: Scan, val text: String) {
        // Locked scans are found by title only, so their text never shows in search.
        val haystack = (if (scan.vault) scan.title else scan.title + "\n" + text).lowercase(java.util.Locale.getDefault())
    }

    private var homeEntries: List<HomeEntry> = emptyList()
    private var homeQuery = ""
    private var homeFilter = ""          // "" = All, LOCKED = locked scans, otherwise a folder
    private val LOCKED = "\u0000locked"
    private val homeThumbs = android.util.LruCache<String, Bitmap>(40)
    private val homeAdapter = HomeAdapter()

    private fun homeParts(): List<View> = listOf(
        findViewById<View>(R.id.title), findViewById<View>(R.id.search), findViewById<View>(R.id.chipScroll), scanList, scanBtn
    )

    private fun setupHomeList() {
        scanList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        scanList.setHasFixedSize(true)
        scanList.setItemViewCacheSize(8)
        scanList.adapter = homeAdapter
        findViewById<EditText>(R.id.search).doAfterTextChanged {
            homeQuery = it?.toString().orEmpty().trim().lowercase(java.util.Locale.getDefault())
            applyHomeFilter()
        }
        refreshHome()
    }

    private fun refreshHome() {
        background({
            try { Thumbs.trim(this) } catch (_: Exception) {}
            ScanStore.list(this).map { HomeEntry(it, ScanStore.text(it)) }
        }) { entries ->
            val first = homeEntries.isEmpty() && entries.isNotEmpty()
            homeEntries = entries
            buildHomeChips()
            applyHomeFilter()
            if (first && !Motion.reduced(this)) scanList.scheduleLayoutAnimation()
        }
    }

    /** All, then each folder, then Locked when any scan is locked. */
    private fun buildHomeChips() {
        val folders = homeEntries.map { it.scan.folder }.filter { it.isNotEmpty() }.distinct().sorted()
        val keys = listOf("") + folders + (if (homeEntries.any { it.scan.vault }) listOf(LOCKED) else emptyList())
        if (homeFilter !in keys) homeFilter = ""
        chips.setOnCheckedStateChangeListener(null)
        chips.removeAllViews()
        findViewById<View>(R.id.chipScroll).visibility = if (keys.size > 1) View.VISIBLE else View.GONE
        val stroke = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(getColor(R.color.accent), getColor(R.color.card_stroke))
        )
        val fill = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(getColor(R.color.accent_soft), android.graphics.Color.TRANSPARENT)
        )
        keys.forEach { key ->
            val chip = com.google.android.material.chip.Chip(this).apply {
                text = when (key) { "" -> getString(R.string.all); LOCKED -> getString(R.string.locked); else -> key }
                isCheckable = true
                isCheckedIconVisible = false
                tag = key
                id = View.generateViewId()
                chipBackgroundColor = fill
                chipStrokeColor = stroke
                chipStrokeWidth = 1f * dp
                chipMinHeight = 40f * dp
                shapeAppearanceModel = shapeAppearanceModel.withCornerSize(20f * dp)
                setTextColor(getColor(R.color.ink))
                textSize = 15f
                chipStartPadding = 6f * dp
                chipEndPadding = 6f * dp
            }
            chips.addView(chip)
            if (key == homeFilter) chip.isChecked = true
        }
        chips.setOnCheckedStateChangeListener { group, ids ->
            homeFilter = ids.firstOrNull()?.let { group.findViewById<View>(it)?.tag as? String }.orEmpty()
            applyHomeFilter()
        }
    }

    private fun applyHomeFilter() {
        val shown = homeEntries.filter { e ->
            val inFilter = when (homeFilter) {
                "" -> true
                LOCKED -> e.scan.vault
                else -> e.scan.folder == homeFilter
            }
            inFilter && (homeQuery.isEmpty() || e.haystack.contains(homeQuery))
        }
        homeAdapter.submit(shown)
        homeEmpty.setText(if (homeEntries.isEmpty()) R.string.home_empty else R.string.no_results)
        Motion.fade(homeEmpty, shown.isEmpty())
    }

    private fun openFromHome(scan: Scan) {
        if (!scan.vault) { openScan(scan.id); return }
        Lock.prompt(this, getString(R.string.vault_unlock)) { ok -> if (ok) openScan(scan.id) }
    }

    /** "Today · 2 pages", "Yesterday · 1 page", or the date as 2026-12-03. */
    private fun scanMeta(scan: Scan): String {
        val day = when {
            android.text.format.DateUtils.isToday(scan.date) -> getString(R.string.today)
            android.text.format.DateUtils.isToday(scan.date + 24 * 60 * 60 * 1000L) -> getString(R.string.yesterday)
            else -> java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(scan.date))
        }
        val pages = resources.getQuantityString(R.plurals.pages, scan.pageCount, scan.pageCount)
        return getString(R.string.page_tag, day, pages)
    }

    private fun homeThumb(scan: Scan, target: ImageView) {
        val key = scan.id + ":" + (scan.pages.firstOrNull()?.lastModified() ?: 0)
        target.tag = key
        target.setImageDrawable(null)
        if (scan.vault) return // a blank page: nothing of a locked scan shows on home
        homeThumbs.get(key)?.let { target.setImageBitmap(it); return }
        Thumbs.pool.execute {
            val bmp = try { scan.pages.firstOrNull()?.let { Thumbs.load(this, it, 300) } } catch (_: Exception) { null }
                ?: return@execute
            runOnUiThread {
                homeThumbs.put(key, bmp)
                if (target.tag == key) target.setImageBitmap(bmp)
            }
        }
    }

    private inner class HomeAdapter : androidx.recyclerview.widget.RecyclerView.Adapter<HomeAdapter.Holder>() {
        private var items: List<HomeEntry> = emptyList()

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun submit(list: List<HomeEntry>) {
            items = list
            notifyDataSetChanged()
        }

        inner class Holder(v: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val title: TextView = v.findViewById(R.id.title)
            val meta: TextView = v.findViewById(R.id.meta)
            val badge: com.google.android.material.button.MaterialButton = v.findViewById(R.id.menuBtn)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int) = Holder(
            android.view.LayoutInflater.from(parent.context).inflate(R.layout.item_scan, parent, false).apply {
                background = getDrawable(R.drawable.bg_row)
                findViewById<ImageView>(R.id.thumb).apply {
                    setBackgroundColor(getColor(R.color.page_white))
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) =
                            outline.setRoundRect(0, 0, view.width, view.height, 6f * dp)
                    }
                }
            }
        )

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val scan = items[position].scan
            holder.title.text = scan.title
            holder.meta.text = scanMeta(scan)
            homeThumb(scan, holder.thumb)
            holder.badge.setIconResource(R.drawable.ic_lock)
            holder.badge.isClickable = false
            holder.badge.visibility = if (scan.vault) View.VISIBLE else View.INVISIBLE
            holder.itemView.setOnClickListener { openFromHome(scan) }
            // Long-press opens the full manager: select, merge, compare, move, delete.
            holder.itemView.setOnLongClickListener {
                historyLauncher.launch(Intent(this@MainActivity, HistoryActivity::class.java))
                true
            }
        }
    }

    // ---- New scan sheet ----

    private var receiptNext = false

    private fun showNewScanSheet() {
        val (dialog, view) = Sheets.open(this, R.layout.sheet_new_scan)
        val grid = view.findViewById<android.widget.GridLayout>(R.id.grid)
        val options = listOf(
            Triple(R.string.opt_document, R.string.opt_document_sub) { startScan() },
            Triple(R.string.opt_batch, R.string.opt_batch_sub) { startScan(CaptureMode.BATCH) },
            Triple(R.string.opt_id, R.string.opt_id_sub) { startScan(CaptureMode.ID_CARD) },
            Triple(R.string.opt_receipt, R.string.opt_receipt_sub) { receiptNext = true; startScan() },
            Triple(R.string.opt_qr, R.string.opt_qr_sub) { scanCode() },
            Triple(R.string.opt_note, R.string.opt_note_sub) {
                historyLauncher.launch(Intent(this, NotesActivity::class.java).putExtra(NotesActivity.EXTRA_NEW, true))
            },
            Triple(R.string.opt_import, R.string.opt_import_sub) {
                try {
                    Lock.expectingReturn = true
                    openFileLauncher.launch(DocKind.openable)
                } catch (_: Exception) { toast(R.string.cant_open) }
            }
        )
        options.forEach { (title, sub, action) ->
            Sheets.option(this, grid, getString(title), getString(sub), centered = false).setOnClickListener {
                dialog.dismiss()
                action()
            }
        }
        dialog.show()
    }

    private fun hideKeyboard() {
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(recognized.windowToken, 0)
    }

    // ---- More menu ----

    private fun showMoreMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        // Page tools, text tools and Export have their own places on screen; the rest live here.
        val items = listOf(
            R.string.translate, R.string.quick_send, R.string.smart_details, R.string.amounts,
            R.string.add_expense, R.string.save_contact, R.string.watermark, R.string.table_csv,
            R.string.move_to_folder, R.string.rename
        )
        val sendTo = Prefs.quickSend(this).second
        items.forEachIndexed { i, res ->
            val label = if (res == R.string.quick_send && sendTo.isNotEmpty()) getString(R.string.quick_send_to, sendTo) else getString(res)
            popup.menu.add(0, res, i, label)
        }
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                R.string.quick_send -> quickSend()
                R.string.smart_details -> showDetails()
                R.string.amounts -> showAmounts()
                R.string.find_replace -> findReplace()
                R.string.redact -> redact()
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
        R.string.scan_business_card to R.drawable.m_card, R.string.reader to R.drawable.m_book, R.string.scan_code to R.drawable.m_qr,
        R.string.expenses to R.drawable.m_receipt, R.string.ocr_language to R.drawable.m_lang_text,
        R.string.lock_toggle to R.drawable.m_lock, R.string.theme to R.drawable.m_theme,
        R.string.language to R.drawable.m_globe, R.string.backup to R.drawable.m_backup,
        R.string.restore to R.drawable.m_restore, R.string.read_aloud to R.drawable.m_speaker,
        R.string.stop_reading to R.drawable.m_stop, R.string.manage_pages to R.drawable.m_grid,
        R.string.annotate to R.drawable.m_pen, R.string.filters to R.drawable.m_filter,
        R.string.sign to R.drawable.m_sign, R.string.translate to R.drawable.m_translate,
        R.string.add_expense to R.drawable.m_receipt, R.string.save_contact to R.drawable.m_contact,
        R.string.watermark to R.drawable.m_watermark, R.string.export_word to R.drawable.m_doc,
        R.string.export_as to R.drawable.m_share, R.string.open_file to R.drawable.m_folder,
        R.string.manage_scans to R.drawable.m_grid, R.string.scan_settings to R.drawable.m_filter, R.string.sync_title to R.drawable.m_backup, R.string.crash_reports to R.drawable.m_info,
        R.string.table_csv to R.drawable.m_table, R.string.export_images to R.drawable.m_image,
        R.string.share_images to R.drawable.m_share, R.string.protect to R.drawable.m_lock,
        R.string.move_to_folder to R.drawable.m_folder, R.string.rename to R.drawable.m_rename,
        R.string.trash to R.drawable.m_trash, R.string.vocabulary to R.drawable.m_book,
        R.string.quick_send to R.drawable.m_send, R.string.quick_send_setup to R.drawable.m_send,
        R.string.storage to R.drawable.m_storage, R.string.add_tile to R.drawable.m_tile,
        R.string.feedback to R.drawable.m_feedback, R.string.tour to R.drawable.m_info,
        R.string.smart_details to R.drawable.m_link, R.string.amounts to R.drawable.m_sum,
        R.string.find_replace to R.drawable.m_replace, R.string.redact to R.drawable.m_redact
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
        m.add(0, R.string.scan_business_card, 0, R.string.scan_business_card)
        m.add(0, R.string.manage_scans, 0, R.string.manage_scans)
        m.add(0, R.string.reader, 0, R.string.reader)
        m.add(0, R.string.notes, 0, R.string.notes)
        m.add(0, R.string.expenses, 1, R.string.expenses)
        m.add(0, R.string.vocabulary, 1, R.string.vocabulary)
        m.add(0, R.string.trash, 1, R.string.trash)
        m.add(1, R.string.scan_settings, 2, R.string.scan_settings)
        m.add(1, R.string.ocr_language, 2, R.string.ocr_language)
        m.add(1, R.string.lock_toggle, 2, R.string.lock_toggle).apply {
            isCheckable = true
            isChecked = Lock.isEnabled(this@MainActivity)
        }
        m.add(1, R.string.theme, 3, R.string.theme)
        m.add(1, R.string.language, 4, R.string.language)
        m.add(1, R.string.quick_send_setup, 4, R.string.quick_send_setup)
        if (android.os.Build.VERSION.SDK_INT >= 33) m.add(1, R.string.add_tile, 4, R.string.add_tile)
        m.add(2, R.string.backup, 5, R.string.backup)
        m.add(2, R.string.restore, 6, R.string.restore)
        m.add(2, R.string.sync_title, 6, R.string.sync_title)
        m.add(2, R.string.storage, 6, R.string.storage)
        m.add(3, R.string.feedback, 7, R.string.feedback)
        m.add(3, R.string.crash_reports, 7, R.string.crash_reports)
        m.add(3, R.string.tour, 7, R.string.tour)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                R.string.scan_code -> scanCode()
                R.string.scan_batch -> startScan(CaptureMode.BATCH)
                R.string.scan_id_card -> startScan(CaptureMode.ID_CARD)
                R.string.scan_business_card -> startScan(CaptureMode.BUSINESS_CARD)
                R.string.ocr_language -> chooseOcrLanguage()
                R.string.scan_settings -> scanSettings()
                R.string.sync_title -> startActivity(Intent(this, SyncActivity::class.java))
                R.string.expenses -> startActivity(Intent(this, ExpensesActivity::class.java))
                R.string.lock_toggle -> toggleLock()
                R.string.theme -> chooseTheme()
                R.string.language -> chooseLanguage()
                R.string.vocabulary -> showVocabulary()
                R.string.trash -> showTrash()
                R.string.quick_send_setup -> setupQuickSend(null)
                R.string.add_tile -> addTile()
                R.string.storage -> showStorage()
                R.string.feedback -> sendFeedback()
                R.string.crash_reports -> showCrashReports()
                R.string.tour -> Tour.show(this)
                R.string.manage_scans -> historyLauncher.launch(Intent(this, HistoryActivity::class.java))
                R.string.notes -> historyLauncher.launch(Intent(this, NotesActivity::class.java))
                R.string.reader -> startActivity(Intent(this, ReaderActivity::class.java))
                R.string.open_file -> try {
                    Lock.expectingReturn = true
                    openFileLauncher.launch(DocKind.openable)
                } catch (_: Exception) { toast(R.string.cant_open) }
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
        val ownCodes = { try { codeLauncher.launch(CameraScanActivity.codesIntent(this)) } catch (_: Exception) { toast(R.string.code_failed) } }
        if (!CameraScanActivity.hasPlayServices(this)) { ownCodes(); return }
        try {
            Lock.expectingReturn = true
            com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(this).startScan()
                .addOnSuccessListener { showCode(it) }
                .addOnCanceledListener { }
                .addOnFailureListener { ownCodes() }
        } catch (e: Exception) {
            ownCodes()
        }
    }

    private fun showCode(code: com.google.mlkit.vision.barcode.common.Barcode) {
        val raw = code.rawValue ?: code.displayValue ?: return
        showCodeParts(raw, code.url?.url, code.format, code.wifi != null, code.wifi?.ssid, code.wifi?.password)
    }

    private fun showCodeParts(raw: String, codeUrl: String?, format: Int, isWifi: Boolean, ssid: String?, pass: String?) {
        val url = codeUrl ?: raw.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        val (title, body, copyValue) = when {
            isWifi -> Triple(getString(R.string.code_wifi),
                getString(R.string.code_wifi_value, ssid.orEmpty(), pass.orEmpty()), pass ?: raw)
            url != null -> Triple(getString(R.string.code_link), url, url)
            format in listOf(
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
            } else Unit // an upcoming date shows as a chip in the Text tab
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

    /** Scan settings: the filter new pages get, auto-rotate and the blur check. */
    private fun scanSettings() {
        val kinds = intArrayOf(Filters.MAGIC, Filters.MAGIC_GRAY, Filters.GRAY, Filters.BW, Filters.ORIGINAL)
        val filterLabels = arrayOf(
            getString(R.string.filter_magic), getString(R.string.filter_magic_gray), getString(R.string.filter_gray),
            getString(R.string.filter_bw), getString(R.string.filter_original)
        )
        val current = kinds.indexOf(Prefs.scanFilter(this)).coerceAtLeast(0)
        val labels = arrayOf(
            getString(R.string.default_filter_value, filterLabels[current]),
            getString(R.string.auto_rotate), getString(R.string.blur_check)
        )
        val checked = booleanArrayOf(Prefs.scanFilter(this) != Filters.ORIGINAL, Prefs.autoRotate(this), Prefs.blurCheck(this))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.scan_settings)
            .setMultiChoiceItems(labels, checked) { d, which, on ->
                when (which) {
                    0 -> {
                        d.dismiss()
                        // Original means no clean-up.
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.default_filter)
                            .setSingleChoiceItems(filterLabels, current) { d2, k ->
                                d2.dismiss()
                                Prefs.setScanFilter(this, kinds[k])
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    1 -> Prefs.setAutoRotate(this, on)
                    2 -> Prefs.setBlurCheck(this, on)
                }
            }
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    // ---- Crash reports: kept on the phone, shared only if the user chooses ----

    private fun showCrashReports() {
        background({ Feedback.crashReports(this) }) { reports ->
            if (reports.isEmpty()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.crash_reports)
                    .setMessage(R.string.crash_reports_none)
                    .setPositiveButton(R.string.ok, null)
                    .show()
                return@background
            }
            val labels = reports.map { Sync.formatDate(it.time) + "\n" + it.summary }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.crash_reports)
                .setItems(labels) { _, which -> showCrashReport(reports[which]) }
                .setNeutralButton(R.string.crash_delete_all) { _, _ ->
                    background({ Feedback.deleteAllReports(this) }) { toast(R.string.crash_deleted) }
                }
                .setNegativeButton(R.string.close, null)
                .show()
        }
    }

    private fun showCrashReport(report: Feedback.CrashReport) {
        background({ report.file.readText().take(12_000) }) { text ->
            val view = TextView(this).apply {
                this.text = text
                setTextIsSelectable(true)
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(getColor(R.color.ink))
                val pad = (20 * dp).toInt()
                setPadding(pad, (8 * dp).toInt(), pad, 0)
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(Sync.formatDate(report.time))
                .setView(android.widget.ScrollView(this).apply { addView(view) })
                .setPositiveButton(R.string.share) { _, _ ->
                    background({ Feedback.shareCopy(this, report.file) }) { copy ->
                        try {
                            Lock.expectingReturn = true
                            startActivity(Intent.createChooser(Exporter.shareFileIntent(this, copy, "text/plain"), null))
                        } catch (_: Exception) { toast(R.string.error_generic) }
                    }
                }
                .setNeutralButton(R.string.delete) { _, _ ->
                    background({ report.file.delete() }) { toast(R.string.crash_deleted) }
                }
                .setNegativeButton(R.string.close, null)
                .show()
        }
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
            getString(R.string.filter_magic), getString(R.string.filter_magic_gray), getString(R.string.filter_gray),
            getString(R.string.filter_bw), getString(R.string.filter_original)
        )
        val kinds = intArrayOf(Filters.MAGIC, Filters.MAGIC_GRAY, Filters.GRAY, Filters.BW, Filters.ORIGINAL)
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

    // ---- Open and export documents ----

    /**
     * Opens one file. PDFs with real text keep it (see importPdf); images and image-only PDFs are
     * read with OCR as before; HTML
     * Word (.docx) and Excel (.xlsx, first sheet) become a scan whose pages are its text laid out on A4. A damaged file only shows a message.
     */
    private fun openDocument(uri: Uri) {
        io.execute {
            val kind = try { Formats.detect(this, uri) } catch (_: Exception) { null }
            if (kind == DocKind.PDF) {
                runOnUiThread { if (!isFinishing && !isDestroyed) importPdf(uri) }
                return@execute
            }
            val text = try {
                if (kind == null) throw IllegalStateException("Unknown")
                Formats.readText(this, uri, kind)
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) toast(R.string.cant_open) }
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (text == null) buildSearchablePdf(listOf(uri))
                else importText(text, Formats.displayName(this, uri).substringBeforeLast('.'))
            }
        }
    }

    /**
     * A PDF with real text keeps it: pages are rendered for the preview, the extracted text is used
     * as is, and the original file stays the scan's PDF. Image-only PDFs go through OCR instead.
     */
    private fun importPdf(uri: Uri) {
        saveTextNow()
        stopReading()
        setBusy(true)
        val name = Formats.displayName(this, uri).substringBeforeLast('.')
        setStatus(getString(R.string.opening), name)
        thread {
            val work = File(cacheDir, "incoming").apply { deleteRecursively(); mkdirs() }
            try {
                val raw = File(work, "source.pdf")
                contentResolver.openInputStream(uri)?.use { input -> raw.outputStream().use { input.copyTo(it) } }
                    ?: throw IllegalStateException("No stream")
                val texts = Formats.pdfPageTexts(this, raw)
                if (texts == null) {
                    work.deleteRecursively()
                    runOnUiThread { setBusy(false); buildSearchablePdf(listOf(uri)) }
                    return@thread
                }
                val images = Capture.toPageFiles(this, listOf(Uri.fromFile(raw)), work)
                if (images.isEmpty()) throw IllegalStateException("No pages")
                var thumb: Bitmap? = null
                val read = images.mapIndexed { i, jpg ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(jpg.path, bounds)
                    if (thumb == null) thumb = Ocr.loadBitmap(jpg, 900)
                    jpg to (texts.getOrNull(i)?.toOcr(bounds.outWidth, bounds.outHeight)
                        ?: PageOcr(bounds.outWidth, bounds.outHeight, "", emptyList()))
                }
                val text = texts.joinToString("\n\n") { it.text }.trim()
                val scan = ScanStore.create(this, read, text = text, title = name.ifBlank { null })
                raw.copyTo(scan.pdf, overwrite = true) // the original already has selectable text
                work.deleteRecursively()
                runOnUiThread {
                    setBusy(false)
                    showResult(scan, text, thumb, fresh = true)
                }
            } catch (e: Exception) {
                work.deleteRecursively()
                runOnUiThread {
                    setBusy(false)
                    setStatus(getString(R.string.ready), getString(R.string.ready_detail))
                    toast(R.string.cant_open)
                }
            }
        }
    }

    /** A text document becomes a scan: its text on rendered pages, OCR'd so the PDF stays searchable. */
    private fun importText(text: String, name: String) {
        if (text.isBlank()) { toast(R.string.cant_open); return }
        saveTextNow()
        stopReading()
        setBusy(true)
        setStatus(getString(R.string.opening), name)
        val started = System.currentTimeMillis()
        thread {
            val work = File(cacheDir, "incoming").apply { deleteRecursively(); mkdirs() }
            try {
                val pages = Formats.renderPages(text, work)
                var thumb: Bitmap? = null
                val read = pages.mapNotNull { jpg ->
                    val bmp = Ocr.loadBitmap(jpg) ?: return@mapNotNull null
                    val ocr = try { Ocr.recognize(bmp) } catch (_: Exception) { PageOcr(bmp.width, bmp.height, "", emptyList()) }
                    if (thumb == null) thumb = scaledCopy(bmp, 900)
                    bmp.recycle()
                    jpg to ocr
                }
                if (read.isEmpty()) throw IllegalStateException("No pages")
                val scan = ScanStore.create(this, read, text = text, title = name.ifBlank { null })
                work.deleteRecursively()
                val elapsed = System.currentTimeMillis() - started
                if (elapsed < 1200) Thread.sleep(1200 - elapsed)
                runOnUiThread {
                    setBusy(false)
                    showResult(scan, text, thumb, fresh = true)
                }
            } catch (e: Exception) {
                work.deleteRecursively()
                runOnUiThread {
                    setBusy(false)
                    setStatus(getString(R.string.ready), getString(R.string.ready_detail))
                    toast(R.string.cant_open)
                }
            }
        }
    }

    // ---- Export sheet ----

    private enum class ExportFormat(val label: Int, val ext: String, val mime: String) {
        PDF(R.string.fmt_pdf_short, "pdf", "application/pdf"),
        WORD(R.string.fmt_word_short, "docx", DocKind.DOCX.mime),
        EXCEL(R.string.fmt_excel_short, "xlsx", DocKind.XLSX.mime),
        HTML(R.string.fmt_html_short, "html", "text/html"),
        IMAGES(R.string.fmt_images_short, "jpg", "image/jpeg"),
        TEXT(R.string.fmt_text_short, "txt", "text/plain")
    }

    private var exportFormat = ExportFormat.PDF
    private var exportSize = PdfSize.ORIGINAL

    private fun showExportSheet() {
        val scan = current ?: return
        saveTextNow()
        val (dialog, view) = Sheets.open(this, R.layout.sheet_export)
        val grid = view.findViewById<android.widget.GridLayout>(R.id.grid)
        val sizeRow = view.findViewById<View>(R.id.sizeRow)
        val protectRow = view.findViewById<View>(R.id.protectRow)
        val protect = view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.protectSwitch)
        val sizes = listOf(R.id.sizeOriginal, R.id.sizeMedium, R.id.sizeSmall)
            .map { view.findViewById<com.google.android.material.button.MaterialButton>(it) }
        val sizeValues = listOf(PdfSize.ORIGINAL, PdfSize.MEDIUM, PdfSize.SMALL)
        var password: String? = null

        fun pdfOnly() {
            val pdf = exportFormat == ExportFormat.PDF
            sizeRow.visibility = if (pdf) View.VISIBLE else View.GONE
            protectRow.visibility = if (pdf) View.VISIBLE else View.GONE
        }
        val tiles = ExportFormat.entries.map { f ->
            Sheets.option(this, grid, getString(f.label), ".${f.ext}", centered = true)
        }
        tiles.forEachIndexed { i, tile ->
            tile.setOnClickListener {
                exportFormat = ExportFormat.entries[i]
                Sheets.choose(tiles, tile)
                pdfOnly()
            }
        }
        Sheets.choose(tiles, tiles[exportFormat.ordinal])
        sizes.forEachIndexed { i, b ->
            Motion.press(b)
            b.setOnClickListener { exportSize = sizeValues[i]; Sheets.segment(sizes, i) }
        }
        Sheets.segment(sizes, sizeValues.indexOf(exportSize))
        protect.setOnCheckedChangeListener { sw, on ->
            if (!on) { password = null; return@setOnCheckedChangeListener }
            askExportPassword { pw ->
                if (pw == null) sw.isChecked = false else password = pw
            }
        }
        pdfOnly()

        view.findViewById<View>(R.id.saveBtn).setOnClickListener {
            dialog.dismiss()
            exportSave(scan, exportFormat, exportSize, password)
        }
        view.findViewById<View>(R.id.shareBtn).setOnClickListener {
            dialog.dismiss()
            exportShare(scan, exportFormat, exportSize, password)
        }
        Motion.press(view.findViewById(R.id.saveBtn), view.findViewById(R.id.shareBtn))
        dialog.show()
    }

    private fun askExportPassword(done: (String?) -> Unit) {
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
        var given: String? = null
        val dialog: AlertDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.protect)
            .setMessage(R.string.protect_note)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok, null)
            .setOnDismissListener { done(given) }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pw = pass.text.toString()
            if (pw.length < 4 || pw != confirm.text.toString()) {
                toast(R.string.protect_mismatch)
                return@setOnClickListener
            }
            given = pw
            dialog.dismiss()
        }
    }

    /** The pages' OCR with line boxes, when [text] is still what OCR read; null after edits. Blocking. */
    private fun ocrIfUnedited(scan: Scan, text: String): List<PageOcr>? = try {
        val pages = ScanStore.pageOcr(scan)
        if (pages.isNotEmpty() && pages.any { it.lines.isNotEmpty() } && Ocr.joinText(pages).trim() == text.trim()) pages else null
    } catch (_: Exception) {
        null
    }

    /** Writes the chosen format. Blocking: runs in the background. */
    private fun writeExport(scan: Scan, f: ExportFormat, size: PdfSize, password: String?, text: String, out: java.io.OutputStream) {
        when (f) {
            ExportFormat.PDF -> {
                val base = ScanStore.compressed(this, scan, size)
                if (password != null) Exporter.writeProtected(this, base, password, out)
                else base.inputStream().use { it.copyTo(out) }
            }
            ExportFormat.WORD -> {
                // Unedited OCR text: paragraphs and page breaks come from the page layout.
                val pages = ocrIfUnedited(scan, text)
                if (pages != null) Exporter.writeDocxParagraphs(pages.map { Layout.paragraphs(it.lines) }, out)
                else Exporter.writeDocx(text, out)
            }
            ExportFormat.EXCEL -> {
                // Unedited OCR text: columns are found from where text starts on each row.
                val pages = ocrIfUnedited(scan, text)
                val rows = pages?.flatMapIndexed { i, p -> (if (i > 0) listOf(emptyList<String>()) else emptyList()) + Layout.table(p.lines) }
                Formats.writeXlsx(rows?.takeIf { it.isNotEmpty() } ?: Formats.splitRows(text), out)
            }
            ExportFormat.HTML -> Formats.writeHtml(text, scan.title, emptyList(), out)
            ExportFormat.TEXT -> out.write(text.toByteArray(Charsets.UTF_8))
            ExportFormat.IMAGES -> throw IllegalStateException("Images are saved as separate files")
        }
    }

    private fun exportSave(scan: Scan, f: ExportFormat, size: PdfSize, password: String?) {
        if (f == ExportFormat.IMAGES) { saveImages(); return }
        val text = currentText
        exportTo(f.mime, f.ext, scan.title) { out -> writeExport(scan, f, size, password, text, out) }
    }

    private fun exportShare(scan: Scan, f: ExportFormat, size: PdfSize, password: String?) {
        if (f == ExportFormat.IMAGES) { shareImages(); return }
        val text = currentText
        if (f != ExportFormat.PDF || size != PdfSize.ORIGINAL || password != null) toast(R.string.preparing)
        background({
            val dir = File(cacheDir, "share").apply { mkdirs() }
            val file = File(dir, "${Exporter.safeName(scan.title)}.${f.ext}")
            file.outputStream().use { writeExport(scan, f, size, password, text, it) }
            file
        }) { file ->
            if (f == ExportFormat.PDF) sharePdf(file)
            else try {
                Lock.expectingReturn = true
                startActivity(Intent.createChooser(Exporter.shareFileIntent(this, file, f.mime), null))
            } catch (_: Exception) { toast(R.string.error_generic) }
        }
    }

    private fun exportTo(mime: String, ext: String, title: String, write: (java.io.OutputStream) -> Unit) {
        pendingExport = write
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime)
            .putExtra(Intent.EXTRA_TITLE, "${Exporter.safeName(title)}.$ext")
        try {
            Lock.expectingReturn = true
            exportLauncher.launch(i)
        } catch (_: Exception) {
            pendingExport = null
            toast(R.string.error_generic)
        }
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
    private fun promptText(
        titleRes: Int, initial: String,
        type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        onOk: (String) -> Unit
    ) {
        val input = EditText(this).apply {
            setText(initial)
            setSelectAllOnFocus(true)
            inputType = type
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
                            if (!cancelled && !isFinishing) showTranslation(translated, from, to)
                        }
                        .addOnFailureListener(fail)
                }
                .addOnFailureListener(fail)
        } catch (e: Exception) {
            fail(e)
        }
    }

    /** The translation sits under the text in its own card, ready to insert. */
    private fun showTranslation(translated: String, from: String, to: String) {
        translationLabel.text = getString(R.string.translation_pair, langName(from), langName(to))
        translationText.text = translated
        if (!textMode) selectTab(text = true)
        Motion.fade(translationCard, true)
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

    // ---- Recycle bin ----

    private fun showTrash() {
        background({
            Trash.purgeExpired(this)
            Trash.list(this)
        }) { items ->
            if (items.isEmpty()) {
                toast(R.string.trash_empty)
                return@background
            }
            val labels = items.map {
                getString(R.string.page_tag, it.scan.title, resources.getQuantityString(R.plurals.days_left, it.daysLeft, it.daysLeft))
            }.toTypedArray()
            val checked = BooleanArray(items.size)
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.trash)
                .setMultiChoiceItems(labels, checked) { _, which, on -> checked[which] = on }
                .setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.delete_forever, null)
                .setPositiveButton(R.string.restore_selected, null)
                .show()
            fun chosen() = items.filterIndexed { i, _ -> checked[i] }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pick = chosen()
                if (pick.isEmpty()) {
                    toast(R.string.select_some)
                    return@setOnClickListener
                }
                dialog.dismiss()
                background({ pick.mapNotNull { Trash.restore(this, it.scan) }.size }) { n ->
                    Toast.makeText(this, resources.getQuantityString(R.plurals.restored, n, n), Toast.LENGTH_SHORT).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val pick = chosen().ifEmpty { items }
                MaterialAlertDialogBuilder(this)
                    .setTitle(resources.getQuantityString(R.plurals.delete_forever_count, pick.size, pick.size))
                    .setMessage(R.string.delete_forever_note)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.delete_forever) { _, _ ->
                        dialog.dismiss()
                        background({ pick.forEach { Trash.purge(it.scan) } }) { toast(R.string.deleted_forever) }
                    }
                    .show()
            }
        }
    }

    // ---- Smart details: links, emails, phones, addresses, dates ----

    private fun showDetails() {
        val text = currentText
        background({ Detect.all(text) }) { items ->
            if (items.isEmpty()) {
                toast(R.string.details_none)
                return@background
            }
            val labels = items.map { getString(R.string.page_tag, kindLabel(it.kind), it.text) }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.smart_details)
                .setItems(labels) { _, which -> actOn(items[which], text) }
                .setNegativeButton(R.string.close, null)
                .show()
        }
    }

    private fun kindLabel(kind: Detect.Kind) = getString(
        when (kind) {
            Detect.Kind.LINK -> R.string.kind_link
            Detect.Kind.EMAIL -> R.string.kind_email
            Detect.Kind.PHONE -> R.string.kind_phone
            Detect.Kind.ADDRESS -> R.string.kind_address
            Detect.Kind.DATE -> R.string.kind_date
        }
    )

    private fun actOn(item: Detect.Item, text: String) {
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        when (item.kind) {
            Detect.Kind.LINK -> actions += R.string.open to {
                openUri(if (item.text.startsWith("http", ignoreCase = true)) item.text else "https://${item.text}")
            }
            Detect.Kind.EMAIL -> {
                actions += R.string.write_email to { openUri("mailto:${item.text}") }
                actions += R.string.save_contact to { insertContact(email = item.text) }
            }
            Detect.Kind.PHONE -> {
                val number = item.text.filter { it.isDigit() || it == '+' }
                actions += R.string.call to { launch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))) }
                actions += R.string.save_contact to { insertContact(phone = number) }
            }
            Detect.Kind.ADDRESS -> actions += R.string.open_map to { openUri("geo:0,0?q=" + Uri.encode(item.text)) }
            Detect.Kind.DATE -> {
                actions += R.string.add_to_calendar to { addToCalendar(item, text) }
                actions += R.string.remind_me to { askReminder(item, text) }
            }
        }
        actions += R.string.copy to { copyToClipboard(item.text) }
        MaterialAlertDialogBuilder(this)
            .setTitle(item.text)
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun launch(i: Intent) {
        try {
            Lock.expectingReturn = true
            startActivity(i)
        } catch (e: Exception) {
            toast(R.string.no_app)
        }
    }

    private fun openUri(u: String) = launch(Intent(Intent.ACTION_VIEW, Uri.parse(u)))

    private fun insertContact(phone: String? = null, email: String? = null) = launch(
        Intent(android.provider.ContactsContract.Intents.Insert.ACTION).apply {
            type = android.provider.ContactsContract.RawContacts.CONTENT_TYPE
            phone?.let { putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, it) }
            email?.let { putExtra(android.provider.ContactsContract.Intents.Insert.EMAIL, it) }
        }
    )

    /** The line of text a detected item sits on. */
    private fun lineAround(item: Detect.Item, text: String): String {
        if (text.isEmpty()) return ""
        val ls = text.lastIndexOf('\n', (item.start - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val le = text.indexOf('\n', item.end.coerceAtMost(text.length)).let { if (it < 0) text.length else it }
        return if (ls <= le) text.substring(ls, le).trim() else ""
    }

    /** Offers reminder times for a date: the morning of, the day before, a week before (9:00). */
    private fun askReminder(item: Detect.Item, text: String) {
        val scan = current ?: return
        val now = System.currentTimeMillis()
        fun morning(daysBefore: Int) = java.util.Calendar.getInstance().apply {
            timeInMillis = item.time
            add(java.util.Calendar.DAY_OF_YEAR, -daysBefore)
            set(java.util.Calendar.HOUR_OF_DAY, 9)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val options = mutableListOf<Pair<Int, Long>>()
        if (item.hasTime) options += R.string.remind_hour_before to item.time - 60 * 60 * 1000L
        options += R.string.remind_morning_of to morning(0)
        options += R.string.remind_day_before to morning(1)
        options += R.string.remind_week_before to morning(7)
        val open = options.filter { it.second > now }
        if (open.isEmpty()) { toast(R.string.remind_past); return }
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(item.time))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.remind_me)
            .setItems(open.map { getString(it.first) }.toTypedArray()) { _, which ->
                val at = open[which].second
                val line = lineAround(item, text)
                val title = if (scan.vault) getString(R.string.reminder_locked) else scan.title.ifBlank { getString(R.string.app_name) }
                val body = if (scan.vault) iso else listOf(line.take(140), iso).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
                val set = {
                    try {
                        Reminders.add(this, scan.id, title, body, at)
                        val whenText = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(at))
                        Toast.makeText(this, getString(R.string.reminder_set, whenText), Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                        toast(R.string.error_generic)
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    pendingReminder = set
                    Lock.expectingReturn = true
                    notifyPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                } else set()
            }
            .show()
    }

    /** Opens the calendar's new-event screen; the title is the line the date sits on. */
    private fun addToCalendar(item: Detect.Item, text: String) {
        val line = lineAround(item, text)
        val scanTitle = current?.title.orEmpty()
        val i = Intent(Intent.ACTION_INSERT, android.provider.CalendarContract.Events.CONTENT_URI).apply {
            putExtra(android.provider.CalendarContract.Events.TITLE, line.ifEmpty { scanTitle }.take(120))
            if (scanTitle.isNotEmpty()) putExtra(android.provider.CalendarContract.Events.DESCRIPTION, getString(R.string.calendar_from, scanTitle))
            if (item.hasTime) {
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, item.time)
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, item.time + 60 * 60 * 1000L)
            } else {
                val day = java.util.Calendar.getInstance().apply {
                    timeInMillis = item.time
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                }.timeInMillis
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, true)
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, day)
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, day + 24 * 60 * 60 * 1000L)
            }
        }
        launch(i)
    }

    /** After a scan: offers the first upcoming date it mentions. */
    // ---- Amounts ----

    private val currencies = listOf("", "¥", "€", "$", "FCFA", "£")

    private fun showAmounts() {
        val text = currentText
        background({ Amounts.find(text) }) { list ->
            if (list.isEmpty()) {
                toast(R.string.amounts_none)
                return@background
            }
            val cur = Prefs.currency(this).ifEmpty { Amounts.mainCurrency(list) }
            val checked = BooleanArray(list.size) { true }
            fun total() = list.filterIndexed { i, _ -> checked[i] }.sumOf { it.value }
            fun title() = getString(R.string.amounts_total, Amounts.format(total(), cur))
            MaterialAlertDialogBuilder(this)
                .setTitle(title())
                .setMultiChoiceItems(list.map { it.text }.toTypedArray(), checked) { d, which, on ->
                    checked[which] = on
                    (d as? AlertDialog)?.setTitle(title())
                }
                .setPositiveButton(R.string.copy_total) { _, _ -> copyToClipboard(Amounts.format(total(), cur)) }
                .setNeutralButton(R.string.currency) { _, _ -> chooseCurrency { showAmounts() } }
                .setNegativeButton(R.string.close, null)
                .show()
        }
    }

    private fun chooseCurrency(then: () -> Unit) {
        val labels = currencies.map { if (it.isEmpty()) getString(R.string.currency_auto) else it }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.currency)
            .setSingleChoiceItems(labels, currencies.indexOf(Prefs.currency(this)).coerceAtLeast(0)) { d, which ->
                d.dismiss()
                Prefs.setCurrency(this, currencies[which])
                then()
            }
            .show()
    }

    // ---- Find and replace ----

    private fun findReplace() {
        val find = EditText(this).apply {
            setHint(R.string.find_hint)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val repl = EditText(this).apply {
            setHint(R.string.replace_hint)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val matchCase = android.widget.CheckBox(this).apply { setText(R.string.match_case) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            listOf(find, repl, matchCase).forEach { addView(it, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT) }
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.find_replace)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.replace_all, null)
            .show()
        find.requestFocus()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val f = find.text.toString()
            if (f.isEmpty()) return@setOnClickListener
            val rx = if (matchCase.isChecked) Regex(Regex.escape(f)) else Regex(Regex.escape(f), RegexOption.IGNORE_CASE)
            val n = rx.findAll(currentText).count()
            if (n == 0) {
                toast(R.string.not_found)
                return@setOnClickListener
            }
            dialog.dismiss()
            recognized.setText(rx.replace(currentText, Regex.escapeReplacement(repl.text.toString())))
            Toast.makeText(this, resources.getQuantityString(R.plurals.replaced, n, n), Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Redaction ----

    private fun redact() {
        val scan = current ?: return
        val text = currentText
        background({ Detect.sensitive(text + "\n" + Ocr.joinText(ScanStore.pageOcr(scan))) }) { found ->
            if (found.isEmpty()) {
                toast(R.string.redact_none)
                return@background
            }
            val checked = BooleanArray(found.size) { true }
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.redact_title)
                .setMultiChoiceItems(found.toTypedArray(), checked) { _, which, on -> checked[which] = on }
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.redact_action, null)
                .show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pick = found.filterIndexed { i, _ -> checked[i] }
                if (pick.isEmpty()) {
                    toast(R.string.select_some)
                    return@setOnClickListener
                }
                dialog.dismiss()
                toast(R.string.redact_working)
                background({
                    val pdf = Redactor.redact(this, scan, pick)
                    Exporter.savePdf(this, pdf, getString(R.string.redacted_title, scan.title))
                    pdf
                }) { pdf ->
                    toast(R.string.redact_saved)
                    try {
                        Lock.expectingReturn = true
                        startActivity(Intent.createChooser(
                            Exporter.sharePdfIntent(this, pdf, getString(R.string.redacted_title, scan.title), Redactor.redactText(text, pick)), null))
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    // ---- Word lookup and vocabulary ----

    private val lookupTargets = listOf("en", "fr", "zh", "es", "de", "pt", "ar", "ru", "ja")

    /** Double-tap a word in the text, then Look up in the selection bar. */
    private fun setupLookup() {
        recognized.customSelectionActionModeCallback = object : android.view.ActionMode.Callback {
            override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
                menu.add(0, R.string.look_up, 0, R.string.look_up).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM)
                return true
            }

            override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu) = false

            override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem): Boolean {
                if (item.itemId != R.string.look_up) return false
                val all = recognized.text?.toString().orEmpty()
                val s = minOf(recognized.selectionStart, recognized.selectionEnd).coerceIn(0, all.length)
                val e = maxOf(recognized.selectionStart, recognized.selectionEnd).coerceIn(0, all.length)
                val word = all.substring(s, e).trim()
                mode.finish()
                if (word.isNotEmpty()) lookUp(word.take(80))
                return true
            }

            override fun onDestroyActionMode(mode: android.view.ActionMode) {}
        }
    }

    private fun lookUp(word: String) {
        val context = currentText
        background({ Lang.detect(context).ifEmpty { Lang.detect(word) } }) { detected ->
            val from = detected.ifEmpty { "en" }
            var to = Prefs.lookupTarget(this).ifEmpty { Prefs.language().ifEmpty { java.util.Locale.getDefault().language } }
            if (to == from) to = if (from == "en") "fr" else "en"
            val fromCode = Lang.translateCode(from)
            val toCode = Lang.translateCode(to)
            if (fromCode == null || toCode == null) {
                toast(R.string.translate_failed)
                return@background
            }
            val translator = try {
                Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(fromCode).setTargetLanguage(toCode).build())
            } catch (e: Exception) {
                toast(R.string.translate_failed)
                return@background
            }
            val progress = MaterialAlertDialogBuilder(this).setTitle(word).setMessage(R.string.looking_up).show()
            try {
                translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                    .onSuccessTask { translator.translate(word) }
                    .addOnSuccessListener { t ->
                        translator.close()
                        if (isFinishing || isDestroyed) return@addOnSuccessListener
                        progress.dismiss()
                        showLookup(word, t, from, to)
                    }
                    .addOnFailureListener {
                        translator.close()
                        if (isFinishing || isDestroyed) return@addOnFailureListener
                        progress.dismiss()
                        toast(R.string.translate_failed)
                    }
            } catch (e: Exception) {
                progress.dismiss()
                translator.close()
                toast(R.string.translate_failed)
            }
        }
    }

    private fun showLookup(word: String, translation: String, from: String, to: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(word)
            .setMessage(getString(R.string.lookup_result, translation, langName(from), langName(to)))
            .setPositiveButton(R.string.save_word) { _, _ ->
                val w = Word(word, translation, from, to, current?.title.orEmpty(), System.currentTimeMillis())
                background({ VocabStore.add(this, w) }) { toast(R.string.word_saved_vocab) }
            }
            .setNeutralButton(R.string.lookup_language) { _, _ -> chooseLookupTarget { lookUp(word) } }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun chooseLookupTarget(then: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.lookup_language)
            .setItems(lookupTargets.map { langName(it) }.toTypedArray()) { _, which ->
                Prefs.setLookupTarget(this, lookupTargets[which])
                then()
            }
            .show()
    }

    private fun showVocabulary() {
        background({ VocabStore.list(this) }) { words ->
            if (words.isEmpty()) {
                Toast.makeText(this, R.string.vocab_empty, Toast.LENGTH_LONG).show()
                return@background
            }
            val labels = words.map { "${it.word}  →  ${it.translation}" }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle(resources.getQuantityString(R.plurals.vocab_count, words.size, words.size))
                .setItems(labels) { _, which -> wordActions(words[which]) }
                .setPositiveButton(R.string.export) { _, _ -> exportVocab(words) }
                .setNeutralButton(R.string.clear_all) { _, _ ->
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.clear_vocab)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.clear_all) { _, _ -> background({ VocabStore.clear(this) }) {} }
                        .show()
                }
                .setNegativeButton(R.string.close, null)
                .show()
        }
    }

    private fun wordActions(w: Word) {
        MaterialAlertDialogBuilder(this)
            .setTitle(w.word)
            .setMessage(if (w.source.isNotEmpty()) "${w.translation}\n\n${w.source}" else w.translation)
            .setNegativeButton(R.string.remove) { _, _ -> background({ VocabStore.remove(this, w) }) { showVocabulary() } }
            .setNeutralButton(R.string.copy) { _, _ -> copyToClipboard("${w.word} — ${w.translation}") }
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun exportVocab(words: List<Word>) {
        val labels = arrayOf(getString(R.string.vocab_csv), getString(R.string.vocab_flashcards))
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.export)
            .setItems(labels) { _, which ->
                val mime = if (which == 0) "text/csv" else "text/plain"
                background({
                    if (which == 0) Exporter.saveTextFile(this, VocabStore.toCsv(words), "ScanX_vocabulary_$day.csv", mime)
                    else Exporter.saveTextFile(this, VocabStore.toFlashcards(words), "ScanX_flashcards_$day.txt", mime)
                }) { file ->
                    toast(R.string.vocab_saved)
                    launch(Intent.createChooser(Exporter.shareFileIntent(this, file, mime), null))
                }
            }
            .show()
    }

    // ---- Quick send ----

    private fun setupQuickSend(then: (() -> Unit)?) {
        val labels = arrayOf(getString(R.string.quick_send_email), "WhatsApp")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.quick_send_setup)
            .setItems(labels) { _, which ->
                val kind = if (which == 0) Prefs.SEND_EMAIL else Prefs.SEND_WHATSAPP
                val (oldKind, oldTo) = Prefs.quickSend(this)
                val type = if (which == 0) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                else InputType.TYPE_CLASS_PHONE
                promptText(
                    if (which == 0) R.string.quick_send_email_hint else R.string.quick_send_phone_hint,
                    if (oldKind == kind) oldTo else "", type
                ) { to ->
                    val ok = if (kind == Prefs.SEND_EMAIL) android.util.Patterns.EMAIL_ADDRESS.matcher(to).matches()
                    else to.count(Char::isDigit) >= 7
                    if (!ok) {
                        toast(R.string.quick_send_invalid)
                        return@promptText
                    }
                    Prefs.setQuickSend(this, kind, to)
                    toast(R.string.quick_send_saved)
                    then?.invoke()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** One tap: the PDF goes to the saved email address or WhatsApp chat. */
    private fun quickSend() {
        val scan = current ?: return
        val (kind, to) = Prefs.quickSend(this)
        if (to.isEmpty()) {
            setupQuickSend { quickSend() }
            return
        }
        saveTextNow()
        val uri = try {
            Exporter.uriFor(this, scan.pdf)
        } catch (e: Exception) {
            toast(R.string.error_generic)
            return
        }
        Lock.expectingReturn = true
        if (kind == Prefs.SEND_EMAIL) {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
                putExtra(Intent.EXTRA_SUBJECT, scan.title)
                if (currentText.isNotBlank()) putExtra(Intent.EXTRA_TEXT, currentText)
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            }
            try {
                startActivity(i)
            } catch (e: Exception) {
                toast(R.string.no_email_app)
            }
        } else {
            val digits = to.filter(Char::isDigit)
            val base = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra("jid", "$digits@s.whatsapp.net")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val sent = listOf("com.whatsapp", "com.whatsapp.w4b").any { pkg ->
                try {
                    startActivity(Intent(base).setPackage(pkg))
                    true
                } catch (e: Exception) {
                    false
                }
            }
            if (!sent) toast(R.string.no_whatsapp)
        }
    }

    // ---- Storage, feedback, Quick Settings tile ----

    private fun showStorage() {
        background({ Storage.report(this) }) { r ->
            fun f(b: Long) = android.text.format.Formatter.formatShortFileSize(this, b)
            val msg = buildString {
                append(getString(R.string.storage_scans, f(r.scans), resources.getQuantityString(R.plurals.scan_count, r.scanCount, r.scanCount)))
                append('\n').append(getString(R.string.storage_trash, f(r.trash)))
                append('\n').append(getString(R.string.storage_temp, f(r.temp)))
                append('\n').append(getString(R.string.storage_backups, f(r.backups)))
                if (r.largest.isNotEmpty()) {
                    append("\n\n").append(getString(R.string.storage_largest))
                    r.largest.forEach { (s, b) -> append('\n').append(s.title).append(" · ").append(f(b)) }
                }
            }
            val d = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.storage)
                .setMessage(msg)
                .setNegativeButton(R.string.close, null)
            if (r.cleanable > 0) d.setPositiveButton(getString(R.string.clean_up, f(r.cleanable))) { _, _ ->
                MaterialAlertDialogBuilder(this)
                    .setTitle(getString(R.string.clean_up, f(r.cleanable)))
                    .setMessage(R.string.clean_up_note)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.clean) { _, _ ->
                        background({ Storage.cleanUp(this) }) { freed ->
                            Toast.makeText(this, getString(R.string.cleaned, f(freed)), Toast.LENGTH_SHORT).show()
                        }
                    }
                    .show()
            }
            d.show()
        }
    }

    private fun sendFeedback() {
        toast(R.string.preparing)
        background({ Feedback.buildReport(this) }) { file ->
            try {
                Lock.expectingReturn = true
                startActivity(Feedback.emailIntent(this, file))
            } catch (e: Exception) {
                launch(Intent.createChooser(Exporter.shareFileIntent(this, file, "text/plain"), null))
            }
        }
    }

    private fun addTile() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        try {
            getSystemService(android.app.StatusBarManager::class.java).requestAddTileService(
                android.content.ComponentName(this, ScanTileService::class.java),
                getString(R.string.tile_label),
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.m_scan),
                mainExecutor
            ) { code ->
                when (code) {
                    android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> toast(R.string.tile_added)
                    android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> toast(R.string.tile_already)
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, R.string.tile_manual, Toast.LENGTH_LONG).show()
        }
    }

    // ---- Motion: short, quiet, and always ending at rest. ----

    private var introStarted = false

    /**
     * The launch screen's mark flies to where the home logo sits and shrinks to its size, while the
     * launch background fades away. The home intro then picks up with the mark already drawn.
     */
    private fun handOffFromSplash(provider: androidx.core.splashscreen.SplashScreenViewProvider) {
        try {
            val splashView = provider.view
            val icon = provider.iconView
            val iconLoc = IntArray(2).also { icon.getLocationOnScreen(it) }
            val logoLoc = IntArray(2).also { logo.getLocationOnScreen(it) }
            if (icon.width == 0 || logo.width == 0) throw IllegalStateException("not laid out")
            // The X spans 33.6 of 108 units in the splash icon and 33.6 of 72 in the home mark.
            val scale = (logo.width * 108f / 72f) / icon.width
            val dx = (logoLoc[0] + logo.width / 2f) - (iconLoc[0] + icon.width / 2f)
            val dy = (logoLoc[1] + logo.height / 2f) - (iconLoc[1] + icon.height / 2f)
            playIntro(drawMark = false)
            icon.animate().translationX(dx).translationY(dy).scaleX(scale).scaleY(scale)
                .setDuration(520).setInterpolator(Motion.ease).start()
            splashView.animate().alpha(0f).setStartDelay(260).setDuration(320)
                .withEndAction { provider.remove() }.start()
        } catch (e: Exception) {
            try { provider.remove() } catch (_: Exception) {}
            if (!introStarted) playIntro(drawMark = true)
        }
    }

    /**
     * The intro: the logo card opens up, the X draws itself stroke by stroke (unless the launch
     * screen already drew it), the scan line passes over it once and settles, then the title,
     * status and Scan button rise into place one after another.
     */
    private fun playIntro(drawMark: Boolean) {
        if (introStarted) return
        introStarted = true
        val title = findViewById<View>(R.id.title)
        if (Motion.reduced(this)) {
            logo.alpha = 1f
            homeParts().forEach { it.alpha = 1f }
            if (!isBusy) busy.visibility = View.GONE
            return
        }
        val mark = findViewById<ImageView>(R.id.mark)
        val logoDelay = if (drawMark) 80L else 260L

        logo.alpha = 0f
        logo.scaleX = 0.86f
        logo.scaleY = 0.86f
        logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(logoDelay)
            .setDuration(560).setInterpolator(Motion.ease).start()

        if (drawMark) {
            try {
                val avd = androidx.vectordrawable.graphics.drawable.AnimatedVectorDrawableCompat.create(this, R.drawable.avd_mark)
                if (avd != null) {
                    mark.setImageDrawable(avd)
                    mark.postDelayed({ avd.start() }, logoDelay + 120)
                    // Back to the static mark once drawn, so theme changes and reuse stay simple.
                    mark.postDelayed({ mark.setImageResource(R.drawable.ic_mark) }, logoDelay + 1000)
                }
            } catch (_: Exception) { mark.setImageResource(R.drawable.ic_mark) }
        } else {
            // The flying splash mark lands on top; this one appears under it as it fades.
            mark.alpha = 0f
            mark.animate().alpha(1f).setStartDelay(420).setDuration(200).start()
        }

        // The scan line grows out from the centre, makes one pass down and back, and rests.
        val travel = 148f * dp * 0.3f
        scanLine.scaleX = 0f
        scanLine.translationY = 0f
        scanLine.animate().scaleX(1f).setStartDelay(logoDelay + 380).setDuration(420)
            .setInterpolator(Motion.ease).withEndAction {
                if (sweep != null) return@withEndAction
                ObjectAnimator.ofFloat(scanLine, View.TRANSLATION_Y, 0f, travel, -travel * 0.35f, 0f).apply {
                    duration = 900
                    interpolator = Motion.ease
                    start()
                }
            }.start()

        // Then the logo screen lifts away and home rises in: wordmark, search, folders, list, New scan.
        val reveal = logoDelay + 1500L
        main.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (!isBusy) Motion.fade(busy, false)
            (title as? android.view.ViewGroup)?.getChildAt(0)?.let { word ->
                if (word is TextView) {
                    val end = word.letterSpacing
                    ValueAnimator.ofFloat(0.3f, end).apply {
                        duration = 700
                        interpolator = Motion.ease
                        addUpdateListener { word.letterSpacing = it.animatedValue as Float }
                        start()
                    }
                }
            }
            homeParts().forEachIndexed { i, v ->
                v.alpha = 0f
                v.translationY = 28f * dp
                v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(120L + i * 80L).setDuration(520)
                    .setInterpolator(Motion.ease).start()
            }
        }, reveal)
    }

    /** One accent pass down a freshly read page, then it fades. */
    private fun sweepPreview() {
        if (Motion.reduced(this)) return
        val line = findViewById<View>(R.id.previewSweep)
        val card = findViewById<View>(R.id.previewCard)
        card.post {
            line.animate().cancel()
            line.translationY = 18f * dp
            line.alpha = 0f
            line.animate().alpha(0.9f).setStartDelay(260).setDuration(120).withEndAction {
                line.animate().translationY(card.height - 20f * dp).setDuration(700)
                    .setInterpolator(Motion.ease).withEndAction {
                        line.animate().alpha(0f).setDuration(200).start()
                    }.start()
            }.start()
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
            interpolator = Motion.ease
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

    private fun addPressFeedback(v: View) = Motion.press(v)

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
