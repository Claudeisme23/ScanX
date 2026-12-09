package com.scanx.app

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/** The list of notes: search, open, and start a new one. */
class NotesActivity : LockedActivity() {

    companion object {
        /** Open straight into a new note. */
        const val EXTRA_NEW = "new_note"
    }

    private val io = Executors.newSingleThreadExecutor()
    private var all: List<Note> = emptyList()
    private var shown: List<Note> = emptyList()
    private var query = ""
    private lateinit var adapter: Adapter
    private lateinit var empty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_notes)
        empty = findViewById(R.id.empty)
        val list = findViewById<RecyclerView>(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        adapter = Adapter()
        list.adapter = adapter
        findViewById<Button>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.newBtn).setOnClickListener { open(null) }
        Motion.press(findViewById(R.id.backBtn), findViewById(R.id.newBtn))
        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim()?.lowercase().orEmpty()
                filter()
            }
        })
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_NEW, false)) open(null)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun load() {
        io.execute {
            val notes = try { NoteStore.list(this) } catch (_: Exception) { emptyList() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                all = notes
                filter()
            }
        }
    }

    private fun filter() {
        shown = if (query.isEmpty()) all else all.filter {
            it.title.lowercase().contains(query) || it.body.lowercase().contains(query)
        }
        adapter.notifyDataSetChanged()
        empty.setText(if (all.isEmpty()) R.string.notes_empty else R.string.notes_no_match)
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun open(id: String?) {
        startActivity(Intent(this, NoteActivity::class.java).apply { id?.let { putExtra(NoteActivity.EXTRA_ID, it) } })
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.title)
            val preview: TextView = v.findViewById(R.id.preview)
            val meta: TextView = v.findViewById(R.id.meta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_note, parent, false))

        override fun getItemCount() = shown.size

        override fun onBindViewHolder(h: Holder, position: Int) {
            val n = shown[position]
            h.title.text = n.displayTitle().ifBlank { getString(R.string.note_untitled) }
            val p = n.preview()
            h.preview.text = p
            h.preview.visibility = if (p.isEmpty()) View.GONE else View.VISIBLE
            val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(n.updated))
            h.meta.text = if (n.pinned) getString(R.string.note_pinned_meta, date) else date
            h.itemView.setOnClickListener { open(n.id) }
        }
    }
}
