package com.scanx.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** The reader's home: open a PDF, Word, Excel or PowerPoint file, or pick up a recent one where you left off. */
class ReaderActivity : LockedActivity() {

    companion object {
        val MIME_TYPES = arrayOf(
            "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
            "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
            "text/plain", "text/csv", "text/comma-separated-values", "text/markdown"
        )

        fun kindLabel(ctx: android.content.Context, k: ReadKind): String = ctx.getString(when (k) {
            ReadKind.PDF -> R.string.reader_kind_pdf
            ReadKind.WORD -> R.string.reader_kind_word
            ReadKind.EXCEL -> R.string.reader_kind_excel
            ReadKind.POWERPOINT -> R.string.reader_kind_ppt
            ReadKind.CSV -> R.string.reader_kind_csv
            ReadKind.TEXT -> R.string.reader_kind_text
            else -> R.string.reader_kind_file
        })
    }

    private var items: List<RecentFile> = emptyList()
    private lateinit var adapter: Adapter
    private lateinit var empty: TextView

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) { /* still readable this time */ }
        open(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_reader)
        empty = findViewById(R.id.empty)
        val list = findViewById<RecyclerView>(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        adapter = Adapter()
        list.adapter = adapter
        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.openBtn).setOnClickListener { pick() }
        Motion.press(findViewById(R.id.backBtn), findViewById(R.id.openBtn))
    }

    override fun onResume() {
        super.onResume()
        items = Reader.recent(this)
        adapter.notifyDataSetChanged()
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun pick() {
        try {
            Lock.expectingReturn = true
            picker.launch(MIME_TYPES)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.error_generic, Toast.LENGTH_LONG).show()
        }
    }

    private fun open(uri: Uri) {
        startActivity(Intent(this, DocReaderActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.title)
            val preview: TextView = v.findViewById(R.id.preview)
            val meta: TextView = v.findViewById(R.id.meta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_note, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: Holder, position: Int) {
            val f = items[position]
            h.title.text = f.name
            h.preview.text = kindLabel(this@ReaderActivity, f.kind)
            h.preview.visibility = View.VISIBLE
            val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(f.opened))
            h.meta.text = if (f.kind == ReadKind.PDF && f.page > 0) getString(R.string.reader_meta_page, date, f.page + 1) else date
            h.itemView.setOnClickListener { open(Uri.parse(f.uri)) }
            h.itemView.setOnLongClickListener {
                MaterialAlertDialogBuilder(this@ReaderActivity)
                    .setTitle(f.name)
                    .setMessage(R.string.reader_remove_q)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.reader_remove) { _, _ ->
                        Reader.forget(this@ReaderActivity, f.uri)
                        try { contentResolver.releasePersistableUriPermission(Uri.parse(f.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                        onResume()
                    }.show()
                true
            }
        }
    }
}
