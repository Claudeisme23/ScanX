package com.scanx.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One saved scan: filesDir/scans/<id>/ holding scan.pdf, page_N.jpg (+ page_N.json OCR), text.txt and meta.json. */
data class Scan(
    val id: String,
    val title: String,
    val date: Long,
    val pageCount: Int,
    val folder: String,
    val dir: File,
    val vault: Boolean = false
) {
    val pdf get() = File(dir, "scan.pdf")
    val textFile get() = File(dir, "text.txt")
    val pages: List<File>
        get() = (1..pageCount).map { File(dir, "page_$it.jpg") }.filter { it.exists() }
}

/** Plain-file scan history. Every call does disk work, so run them off the main thread. */
object ScanStore {

    private fun root(ctx: Context) = File(ctx.filesDir, "scans").apply { mkdirs() }

    /** A fresh, empty folder for a scan that is about to be written. */
    fun newDir(ctx: Context): Pair<String, File> {
        var id = System.currentTimeMillis()
        while (File(root(ctx), id.toString()).exists()) id++
        return id.toString() to File(root(ctx), id.toString()).apply { mkdirs() }
    }

    /** "First line of the text · 7 Dec", or "Scan · 7 Dec, 04:31" when there is no usable text. */
    fun autoTitle(text: String, date: Long): String {
        val day = SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(date))
        val first = text.lineSequence()
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .firstOrNull { line -> line.count { it.isLetter() } >= 3 }
        if (first == null) {
            val time = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(date))
            return "Scan · $time"
        }
        var head = first
        if (head.length > 32) {
            head = head.take(32)
            val cut = head.lastIndexOf(' ')
            if (cut > 16) head = head.take(cut)
            head = head.trimEnd(',', '.', ':', ';', '-') + "…"
        }
        return "$head · $day"
    }

    fun writeMeta(dir: File, title: String, date: Long, pageCount: Int, folder: String, vault: Boolean = false) {
        val json = JSONObject().put("title", title).put("date", date)
            .put("pageCount", pageCount).put("folder", folder).put("vault", vault)
        val tmp = File(dir, "meta.tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(File(dir, "meta.json"))
    }

    private fun writeMeta(scan: Scan) = writeMeta(scan.dir, scan.title, scan.date, scan.pageCount, scan.folder, scan.vault)

    fun get(ctx: Context, id: String): Scan? = read(File(root(ctx), id))

    fun read(dir: File): Scan? = try {
        val json = JSONObject(File(dir, "meta.json").readText())
        Scan(dir.name, json.getString("title"), json.getLong("date"), json.getInt("pageCount"),
            json.optString("folder", ""), dir, json.optBoolean("vault", false))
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

    fun rename(scan: Scan, title: String) = scan.copy(title = title).also { writeMeta(it) }

    fun setFolder(scan: Scan, folder: String) = scan.copy(folder = folder).also { writeMeta(it) }

    /** Moves the scan to the recycle bin, where it stays for 30 days. */
    fun delete(ctx: Context, scan: Scan) = Trash.move(ctx, scan)

    fun setVault(scan: Scan, on: Boolean) = scan.copy(vault = on).also { writeMeta(it) }

    fun pageOcr(scan: Scan): List<PageOcr> = scan.pages.map { Ocr.forPage(it) }

    /**
     * Creates a new scan from page images with their OCR, writing the PDF and an auto title.
     * Used by scanning, merging and extracting pages. [originals] holds, per page, the unfiltered
     * image when a filter was applied at capture, so the Original filter can undo it.
     */
    fun create(
        ctx: Context, pages: List<Pair<File, PageOcr>>, text: String? = null, title: String? = null,
        originals: List<File?> = emptyList()
    ): Scan {
        val (id, dir) = newDir(ctx)
        try {
            pages.forEachIndexed { i, (src, ocr) ->
                val jpg = File(dir, "page_${i + 1}.jpg")
                if (src.absolutePath != jpg.absolutePath) src.copyTo(jpg, overwrite = true)
                File(dir, "page_${i + 1}.json").writeText(ocr.toJson())
                originals.getOrNull(i)?.takeIf { it.exists() }?.let { o ->
                    try {
                        o.copyTo(File(File(dir, "orig").apply { mkdirs() }, "page_${i + 1}.jpg"), overwrite = true)
                    } catch (_: Exception) {
                    }
                }
            }
            val finalText = text ?: Ocr.joinText(pages.map { it.second })
            val date = id.toLong()
            val scanPages = pages.indices.map { File(dir, "page_${it + 1}.jpg") to pages[it].second }
            PdfWriter.write(ctx, scanPages, PdfSize.ORIGINAL, File(dir, "scan.pdf"))
            File(dir, "text.txt").writeText(finalText)
            writeMeta(dir, title ?: autoTitle(finalText, date), date, pages.size, "")
            return get(ctx, id) ?: throw IllegalStateException("Not saved")
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    /**
     * Replaces a scan's pages (after reordering, rotating, deleting or signing) and rebuilds its PDF.
     * The edited text is kept unless it still matched the old OCR, in which case it follows the pages.
     */
    fun replacePages(ctx: Context, scan: Scan, pages: List<Pair<File, PageOcr>>): Scan {
        val oldOcr = Ocr.joinText(pageOcr(scan))
        val currentText = text(scan)
        val staging = File(scan.dir, "staging").apply { deleteRecursively(); mkdirs() }
        pages.forEachIndexed { i, (src, ocr) ->
            src.copyTo(File(staging, "page_${i + 1}.jpg"), overwrite = true)
            File(staging, "page_${i + 1}.json").writeText(ocr.toJson())
        }
        val newPdf = File(staging, "scan.pdf")
        PdfWriter.write(ctx, pages.indices.map { File(staging, "page_${it + 1}.jpg") to pages[it].second },
            PdfSize.ORIGINAL, newPdf)

        scan.dir.listFiles()?.filter { it.name.startsWith("page_") }?.forEach { it.delete() }
        File(scan.dir, "orig").deleteRecursively() // filter originals no longer match the pages
        staging.listFiles()?.forEach { it.renameTo(File(scan.dir, it.name)) }
        staging.deleteRecursively()

        if (currentText.trim() == oldOcr.trim()) saveText(scan, Ocr.joinText(pages.map { it.second }))
        return scan.copy(pageCount = pages.size).also { writeMeta(it) }
    }

    /** A smaller copy of the PDF for sharing over slow connections. */
    fun compressed(ctx: Context, scan: Scan, size: PdfSize): File {
        if (size == PdfSize.ORIGINAL) return scan.pdf
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val out = File(dir, "${Exporter.safeName(scan.title)}.pdf")
        PdfWriter.write(ctx, scan.pages.map { it to Ocr.forPage(it) }, size, out)
        return out
    }
}
