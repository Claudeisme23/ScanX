package com.scanx.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/** A typed note. [updated] is when it last changed, in millis. */
data class Note(val id: String, val title: String, val body: String, val updated: Long, val pinned: Boolean = false) {
    /** The title, or the first line of the body when the title is empty. */
    fun displayTitle(): String = title.ifBlank { body.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty() }
    fun preview(): String {
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return (if (title.isBlank()) lines.drop(1) else lines).joinToString("  ").take(160)
    }
}

/** Notes live as one small JSON file each under files/notes, so backups pick them up as a folder. */
object NoteStore {
    private fun root(ctx: Context) = File(ctx.filesDir, "notes").apply { mkdirs() }

    fun newId(): String = System.currentTimeMillis().toString()

    fun list(ctx: Context): List<Note> =
        root(ctx).listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { read(it) }
            .sortedWith(compareByDescending<Note> { it.pinned }.thenByDescending { it.updated })

    fun get(ctx: Context, id: String): Note? = read(File(root(ctx), "$id.json"))

    fun read(f: File): Note? = try {
        val o = JSONObject(f.readText())
        Note(f.nameWithoutExtension, o.optString("title"), o.optString("body"), o.optLong("updated"), o.optBoolean("pinned"))
    } catch (_: Exception) {
        null
    }

    /** Saves the note; an empty note is removed instead of kept. Writes through a temp file so a crash can't cut it. */
    fun save(ctx: Context, note: Note) {
        val f = File(root(ctx), "${note.id}.json")
        if (note.title.isBlank() && note.body.isBlank()) { f.delete(); return }
        val tmp = File(root(ctx), "${note.id}.tmp")
        tmp.writeText(
            JSONObject().put("title", note.title).put("body", note.body)
                .put("updated", note.updated).put("pinned", note.pinned).toString()
        )
        if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
    }

    fun delete(ctx: Context, id: String) {
        File(root(ctx), "$id.json").delete()
    }

    /** Copies notes from a restored backup folder, keeping any note already on this phone. */
    fun merge(ctx: Context, dir: File): Int {
        var added = 0
        dir.listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
            val dest = File(root(ctx), f.name)
            if (!dest.exists() && read(f) != null) { f.copyTo(dest); added++ }
        }
        return added
    }
}
