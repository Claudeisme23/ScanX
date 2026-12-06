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
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var canvasView: AnnotateView
    private lateinit var header: TextView
    private var scan: Scan? = null
    private var pageIndex = 0
    private val marks = HashMap<Int, MutableList<Mark>>()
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
        background({ Ocr.loadBitmap(file, 1600) ?: throw IllegalStateException() }) { bmp ->
            if (pageIndex == index) canvasView.page = bmp
        }
    }

    private fun askLabel(at: android.graphics.PointF) {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setHint(R.string.tool_text)
        }
        val box = android.widget.FrameLayout(this).apply {
            val p = (24 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 3, p, 0)
            addView(field)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tool_text)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val t = field.text.toString().trim()
                if (t.isNotEmpty()) {
                    canvasView.marks.add(Mark.Label(t, at))
                    canvasView.invalidate()
                }
            }
            .show()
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
