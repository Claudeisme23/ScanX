package com.scanx.app

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.concurrent.Executors

/** Reading one file: PDF pages, or a Word, Excel, PowerPoint, text or CSV file shown as a readable page. */
class DocReaderActivity : LockedActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var uri: Uri
    private var name = ""
    private var kind = ReadKind.UNKNOWN
    private lateinit var pdf: PdfPagesView
    private var web: WebView? = null
    private var html: Reader.Html? = null
    private var plainBody: String? = null
    private lateinit var pageBtn: Button
    private lateinit var findBtn: Button
    private lateinit var findBar: View
    private lateinit var findText: EditText
    private lateinit var findCount: TextView
    private lateinit var bar: View
    private lateinit var busy: View
    private var night = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_doc_reader)
        val data = intent.data
        if (data == null) { finish(); return }
        uri = data
        pdf = findViewById(R.id.pdf)
        pageBtn = findViewById(R.id.pageBtn)
        findBtn = findViewById(R.id.findBtn)
        findBar = findViewById(R.id.findBar)
        findText = findViewById(R.id.findText)
        findCount = findViewById(R.id.findCount)
        bar = findViewById(R.id.bar)
        busy = findViewById(R.id.busy)
        night = getSharedPreferences("reader", MODE_PRIVATE).getBoolean("night", false)

        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.moreBtn).setOnClickListener { showMenu(it) }
        findViewById<Button>(R.id.otherAppBtn).setOnClickListener { openElsewhere() }
        pageBtn.setOnClickListener { askPage() }
        findBtn.setOnClickListener { showFind(true) }
        findViewById<Button>(R.id.findClose).setOnClickListener { showFind(false) }
        findViewById<Button>(R.id.findNext).setOnClickListener { web?.findNext(true) }
        Motion.press(findViewById(R.id.backBtn), findViewById(R.id.moreBtn), pageBtn, findBtn)
        findText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                if (q.isEmpty()) { web?.clearMatches(); findCount.text = "" } else web?.findAllAsync(q)
            }
        })
        pdf.onPageChanged = { p -> pageBtn.text = getString(R.string.reader_page_of, p + 1, pdf.pageCount) }
        pdf.onTap = { Motion.fade(bar, bar.visibility != View.VISIBLE) }

        // Keep access to files opened from other apps, so they reopen from the recent list.
        if (intent.action == Intent.ACTION_VIEW) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        load()
    }

    override fun onPause() {
        super.onPause()
        if (kind == ReadKind.PDF && pdf.pageCount > 0) {
            val page = pdf.currentPage
            io.execute { Reader.savePage(this, uri.toString(), page) }
        }
    }

    override fun onDestroy() {
        pdf.release()
        web?.destroy()
        io.shutdown()
        super.onDestroy()
    }

    private fun load() {
        io.execute {
            name = Reader.displayName(this, uri)
            kind = Reader.kindOf(this, uri, name)
            runOnUiThread { findViewById<TextView>(R.id.title).text = name }
            try {
                when (kind) {
                    ReadKind.PDF -> openPdf()
                    ReadKind.WORD, ReadKind.EXCEL, ReadKind.POWERPOINT, ReadKind.UNKNOWN -> openOffice()
                    ReadKind.TEXT, ReadKind.CSV -> openText()
                    ReadKind.OLD_OFFICE -> fail(getString(R.string.reader_old_office))
                }
            } catch (e: SecurityException) {
                fail(getString(R.string.reader_no_access))
            } catch (e: java.io.FileNotFoundException) {
                Reader.forget(this, uri.toString())
                fail(getString(R.string.reader_gone))
            } catch (e: OutOfMemoryError) {
                fail(getString(R.string.reader_too_big))
            } catch (e: Exception) {
                fail(getString(R.string.reader_cant_open))
            }
        }
    }

    private fun remember() {
        Reader.remember(this, RecentFile(uri.toString(), name, kind, System.currentTimeMillis(), Reader.lastPage(this, uri.toString())))
    }

    private fun openPdf() {
        val start = Reader.lastPage(this, uri.toString())
        val descriptor: ParcelFileDescriptor = try {
            contentResolver.openFileDescriptor(uri, "r")?.takeIf { seekable(it) } ?: throw java.io.IOException()
        } catch (e: SecurityException) { throw e } catch (e: java.io.FileNotFoundException) { throw e } catch (_: Exception) {
            ParcelFileDescriptor.open(Reader.copyToCache(this, uri, name), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        runOnUiThread {
            pdf.setNight(night)
            pdf.open(descriptor, start) { err ->
                if (isFinishing || isDestroyed) return@open
                if (err != null) {
                    busy.visibility = View.GONE
                    showMessage(getString(if (err is SecurityException) R.string.reader_locked_pdf else R.string.reader_cant_open))
                    return@open
                }
                io.execute { remember() }
                busy.visibility = View.GONE
                pdf.visibility = View.VISIBLE
                pageBtn.visibility = View.VISIBLE
            }
        }
    }

    private fun seekable(pfd: ParcelFileDescriptor): Boolean = try {
        android.system.Os.lseek(pfd.fileDescriptor, 0, android.system.OsConstants.SEEK_SET); true
    } catch (_: Exception) { try { pfd.close() } catch (_: Exception) {}; false }

    private fun openOffice() {
        val file = Reader.copyToCache(this, uri, name)
        if (kind == ReadKind.UNKNOWN) kind = Reader.kindOfZip(file)
        if (kind == ReadKind.UNKNOWN) { file.delete(); fail(getString(R.string.reader_unknown)); return }
        val converted = Reader.convert(file, kind)
        file.delete()
        html = converted
        remember()
        runOnUiThread { showWeb() }
    }

    private fun openText() {
        val bytes = contentResolver.openInputStream(uri)?.use { s ->
            val buf = java.io.ByteArrayOutputStream(); val chunk = ByteArray(64 * 1024); var total = 0
            while (true) { val n = s.read(chunk); if (n < 0 || total > 5_000_000) break; buf.write(chunk, 0, n); total += n }
            buf.toByteArray()
        } ?: throw java.io.FileNotFoundException()
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        plainBody = if (kind == ReadKind.CSV) Reader.csvHtml(text) else Reader.textHtml(text)
        html = Reader.Html(plainBody!!, emptyList())
        remember()
        runOnUiThread { showWeb() }
    }

    private fun appDark() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun showWeb() {
        if (isFinishing || isDestroyed) return
        val h = html ?: return
        val view = web ?: try {
            WebView(this).also { w ->
                w.settings.apply {
                    javaScriptEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    blockNetworkLoads = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    loadWithOverviewMode = false
                    useWideViewPort = true
                }
                w.setBackgroundColor(if (appDark() != night) 0xFF16161A.toInt() else 0xFFF5F5F7.toInt())
                w.setFindListener { active, count, _ ->
                    findCount.text = if (count == 0) getString(R.string.reader_no_match) else getString(R.string.reader_page_of, active + 1, count)
                }
                findViewById<FrameLayout>(R.id.content).addView(w, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                web = w
            }
        } catch (_: Throwable) {
            busy.visibility = View.GONE
            showMessage(getString(R.string.reader_no_webview)); return
        }
        val dark = appDark() != night
        view.setBackgroundColor(if (dark) 0xFF16161A.toInt() else 0xFFF5F5F7.toInt())
        view.loadDataWithBaseURL(null, Reader.page(h.body, h.sections, dark), "text/html", "utf-8", null)
        busy.visibility = View.GONE
        findBtn.visibility = View.VISIBLE
    }

    private fun fail(msg: String) = runOnUiThread {
        busy.visibility = View.GONE
        showMessage(msg)
    }

    private fun showMessage(msg: String) {
        findViewById<TextView>(R.id.messageText).text = msg
        findViewById<View>(R.id.message).visibility = View.VISIBLE
    }

    private fun showFind(show: Boolean) {
        findBar.visibility = if (show) View.VISIBLE else View.GONE
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (show) { findText.requestFocus(); imm.showSoftInput(findText, 0) }
        else { findText.setText(""); web?.clearMatches(); imm.hideSoftInputFromWindow(findText.windowToken, 0) }
    }

    private fun askPage() {
        if (pdf.pageCount == 0) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 - ${pdf.pageCount}"
            setText((pdf.currentPage + 1).toString()); selectAll()
        }
        val box = FrameLayout(this).apply { val p = (20 * resources.displayMetrics.density).toInt(); setPadding(p, p / 2, p, 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reader_go_to)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.reader_go) { _, _ -> input.text.toString().toIntOrNull()?.let { pdf.goTo(it - 1) } }
            .show()
    }

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val m = popup.menu
        if (kind != ReadKind.OLD_OFFICE) m.add(0, R.string.reader_night, 0, if (night) R.string.reader_day else R.string.reader_night)
        if (kind == ReadKind.PDF && pdf.pageCount > 0) m.add(0, R.string.reader_go_to, 0, R.string.reader_go_to)
        if (kind == ReadKind.PDF || kind == ReadKind.WORD || kind == ReadKind.EXCEL) m.add(0, R.string.reader_add, 1, R.string.reader_add)
        m.add(0, R.string.share, 1, R.string.share)
        m.add(0, R.string.reader_other_app, 1, R.string.reader_other_app)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.string.reader_night -> toggleNight()
                R.string.reader_go_to -> askPage()
                R.string.reader_add -> addToScanX()
                R.string.share -> share()
                R.string.reader_other_app -> openElsewhere()
            }
            true
        }
        popup.show()
    }

    private fun toggleNight() {
        night = !night
        getSharedPreferences("reader", MODE_PRIVATE).edit().putBoolean("night", night).apply()
        if (kind == ReadKind.PDF) pdf.setNight(night) else showWeb()
    }

    private fun mime() = try { contentResolver.getType(uri) } catch (_: Exception) { null } ?: "*/*"

    private fun share() = try {
        Lock.expectingReturn = true
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime())
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .also { it.clipData = android.content.ClipData.newRawUri("", uri) }, null))
    } catch (_: Exception) { Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show() }

    private fun openElsewhere() = try {
        Lock.expectingReturn = true
        startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime())
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
    } catch (_: Exception) { Toast.makeText(this, R.string.reader_no_app, Toast.LENGTH_SHORT).show() }

    /** Brings the file into ScanX as a searchable document. */
    private fun addToScanX() = try {
        startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType(mime())
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .also { it.clipData = android.content.ClipData.newRawUri("", uri) })
    } catch (_: Exception) { Toast.makeText(this, R.string.error_generic, Toast.LENGTH_SHORT).show() }

}
