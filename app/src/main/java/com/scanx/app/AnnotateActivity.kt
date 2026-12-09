package com.scanx.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.concurrent.Executors

/** Highlight, draw or add text on pages, then burn the marks into the page images. */
class AnnotateActivity : LockedActivity() {

    companion object {
        const val EXTRA_ID = "scan_id"
        private const val CHECK = "\u2713"
        private const val CROSS = "X"
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var canvasView: AnnotateView
    private lateinit var header: TextView
    private var scan: Scan? = null
    private var pageIndex = 0
    private val marks = HashMap<Int, MutableList<Mark>>()
    /** The current page's recognized lines, used to size typed text like the form's own print. */
    private var pageLines: PageOcr? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_annotate)
        canvasView = findViewById(R.id.canvas)
        header = findViewById(R.id.header)
        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.prevBtn).setOnClickListener { showPage(pageIndex - 1) }
        findViewById<Button>(R.id.nextBtn).setOnClickListener { showPage(pageIndex + 1) }
        findViewById<Button>(R.id.undoBtn).setOnClickListener {
            canvasView.marks.removeLastOrNull()
            canvasView.invalidate()
        }
        findViewById<Button>(R.id.saveBtn).setOnClickListener { save() }
        findViewById<MaterialButtonToggleGroup>(R.id.tools).addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            canvasView.tool = when (id) {
                R.id.toolPen -> AnnotateView.Tool.PEN
                R.id.toolText -> AnnotateView.Tool.TEXT
                else -> AnnotateView.Tool.HIGHLIGHT
            }
        }
        canvasView.onTextTap = { at -> askLabel(at) }
        canvasView.onLabelTap = { label -> editLabel(label) }

        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        background({ ScanStore.get(this, id) ?: throw IllegalStateException() }) {
            scan = it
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

    private fun showPage(index: Int) {
        val s = scan ?: return
        if (index !in s.pages.indices) return
        pageIndex = index
        header.text = getString(R.string.page_of, index + 1, s.pages.size)
        findViewById<Button>(R.id.prevBtn).isEnabled = index > 0
        findViewById<Button>(R.id.nextBtn).isEnabled = index < s.pages.size - 1
        canvasView.marks = marks.getOrPut(index) { mutableListOf() }
        val file = s.pages[index]
        pageLines = null
        background({ Ocr.loadBitmap(file, 1600) ?: throw IllegalStateException() }) { bmp ->
            if (pageIndex == index) canvasView.page = bmp
        }
        io.execute {
            val ocr = try { Ocr.forPage(file) } catch (_: Exception) { null }
            runOnUiThread { if (pageIndex == index) pageLines = ocr }
        }
    }

    /** Text height for a tap, as a fraction of the page height: the nearest printed line's, else the page's typical one. */
    private fun sizeAt(at: android.graphics.PointF): Float {
        val ocr = pageLines ?: return 0f
        if (ocr.h <= 0 || ocr.lines.isEmpty()) return 0f
        val heights = ocr.lines.map { (it.b - it.t).toFloat() / ocr.h }.filter { it > 0f }.sorted()
        if (heights.isEmpty()) return 0f
        val typical = heights[heights.size / 2]
        val y = at.y * ocr.h
        val near = ocr.lines.minByOrNull { Math.abs((it.t + it.b) / 2f - y) }
        val nearH = near?.let { (it.b - it.t).toFloat() / ocr.h } ?: typical
        val close = near != null && Math.abs((near.t + near.b) / 2f - y) < typical * ocr.h * 2.5f
        // Keep one odd line (a big heading) from setting the size.
        val h = if (close && nearH < typical * 1.6f) nearH else typical
        return h * 0.8f
    }

    private fun recent(): List<String> =
        getSharedPreferences("fill", MODE_PRIVATE).getString("recent", "").orEmpty()
            .split('\n').filter { it.isNotBlank() }

    private fun remember(text: String) {
        if (text.length > 60 || text == CHECK || text == CROSS) return
        val list = (listOf(text) + recent().filter { it != text }).take(6)
        getSharedPreferences("fill", MODE_PRIVATE).edit().putString("recent", list.joinToString("\n")).apply()
    }

    private fun labelDialog(initial: String, title: Int, onDone: (String) -> Unit, onDelete: (() -> Unit)? = null) {
        val d = resources.displayMetrics.density
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setHint(R.string.fill_hint)
            setText(initial)
            setSelection(initial.length)
        }
        val quick = listOf(
            getString(R.string.fill_today) to java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()),
            CHECK to CHECK,
            CROSS to CROSS
        ) + recent().map { it to it }
        val chips = com.google.android.material.chip.ChipGroup(this).apply {
            isSingleLine = true
            chipSpacingHorizontal = (8 * d).toInt()
            quick.forEach { (label, value) ->
                addView(com.google.android.material.chip.Chip(context).apply {
                    text = label
                    setOnClickListener {
                        field.setText(value)
                        field.setSelection(field.text.length)
                    }
                })
            }
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (24 * d).toInt()
            setPadding(p, p / 3, p, 0)
            addView(field)
            addView(android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, (8 * d).toInt(), 0, 0)
                addView(chips)
            })
        }
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val t = field.text.toString().trim()
                if (t.isNotEmpty()) {
                    remember(t)
                    onDone(t)
                }
            }
        if (onDelete != null) b.setNeutralButton(R.string.delete) { _, _ -> onDelete() }
        b.show()
    }

    private fun askLabel(at: android.graphics.PointF) {
        labelDialog("", R.string.fill_title, { t ->
            canvasView.marks.add(Mark.Label(t, at, sizeAt(at)))
            canvasView.invalidate()
        })
    }

    private fun editLabel(label: Mark.Label) {
        labelDialog(label.text, R.string.fill_edit, { t ->
            val i = canvasView.marks.indexOf(label)
            if (i >= 0) canvasView.marks[i] = label.copy(text = t)
            canvasView.invalidate()
        }, onDelete = {
            canvasView.marks.remove(label)
            canvasView.invalidate()
        })
    }

    private fun save() {
        val s = scan ?: return
        if (busy) return
        if (marks.values.all { it.isEmpty() }) { finish(); return }
        busy = true
        Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        val snapshot = marks.mapValues { it.value.toList() }
        background({
            val work = File(cacheDir, "annotate").apply { deleteRecursively(); mkdirs() }
            val pages = s.pages.mapIndexed { i, f ->
                val ocr = Ocr.forPage(f) // marks don't change the page's text
                val list = snapshot[i].orEmpty()
                if (list.isEmpty()) return@mapIndexed f to ocr
                val full = Ocr.loadBitmap(f, 4000, mutable = true) ?: return@mapIndexed f to ocr
                AnnotateView.draw(Canvas(full), list, full.width.toFloat(), full.height.toFloat())
                val out = File(work, "page_$i.jpg")
                out.outputStream().use { full.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                full.recycle()
                out to ocr
            }
            ScanStore.replacePages(this, s, pages).also { work.deleteRecursively() }
        }) {
            setResult(RESULT_OK)
            finish()
        }
    }
}
