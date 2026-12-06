package com.scanx.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One saved scan: filesDir/scans/<id>/ holding scan.pdf, page_N.jpg, text.txt and meta.json. */
data class Scan(val id: String, val title: String, val date: Long, val pageCount: Int, val dir: File) {
    val pdf get() = File(dir, "scan.pdf")
    val textFile get() = File(dir, "text.txt")
    val pages: List<File>
        get() = (1..pageCount).map { File(dir, "page_$it.jpg") }.filter { it.exists() }
}

/** Plain-file scan history. All calls do disk work, so run them off the main thread. */
object ScanStore {

    private fun root(ctx: Context) = File(ctx.filesDir, "scans").apply { mkdirs() }

    /** A fresh, empty folder for a scan that is about to be written. */
    fun newDir(ctx: Context): Pair<String, File> {
        val id = System.currentTimeMillis().toString()
        return id to File(root(ctx), id).apply { mkdirs() }
    }

    fun defaultTitle(ctx: Context, date: Long): String =
        ctx.getString(R.string.default_title, SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(date)))

    fun writeMeta(dir: File, title: String, date: Long, pageCount: Int) {
        val json = JSONObject().put("title", title).put("date", date).put("pageCount", pageCount)
        File(dir, "meta.json").writeText(json.toString())
    }

    fun get(ctx: Context, id: String): Scan? = read(File(root(ctx), id))

    private fun read(dir: File): Scan? = try {
        val json = JSONObject(File(dir, "meta.json").readText())
        Scan(dir.name, json.getString("title"), json.getLong("date"), json.getInt("pageCount"), dir)
    } catch (e: Exception) {
        null
    }

    /** Newest first. Folders with missing or broken metadata are skipped. */
    fun list(ctx: Context): List<Scan> =
        root(ctx).listFiles()?.mapNotNull { if (it.isDirectory) read(it) else null }
            ?.sortedByDescending { it.date }.orEmpty()

    fun text(scan: Scan): String = try {
        if (scan.textFile.exists()) scan.textFile.readText() else ""
    } catch (e: Exception) {
        ""
    }

    fun saveText(scan: Scan, text: String) {
        val tmp = File(scan.dir, "text.tmp")
        tmp.writeText(text)
        tmp.renameTo(scan.textFile)
    }

    fun rename(scan: Scan, title: String): Scan {
        writeMeta(scan.dir, title, scan.date, scan.pageCount)
        return scan.copy(title = title)
    }

    fun delete(scan: Scan) {
        scan.dir.deleteRecursively()
    }
}
