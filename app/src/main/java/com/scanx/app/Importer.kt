package com.scanx.app

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File

/**
 * Turns a received file (PDF or image) into a scan without any screen, for Wi-Fi transfer.
 * PDFs with real text keep it and stay as they are; images get the same clean-up as new scans.
 * Blocking: call off the main thread.
 */
object Importer {
    fun isPdf(f: File): Boolean = try {
        f.inputStream().use { s -> ByteArray(5).also { s.read(it) } }.let { String(it, Charsets.US_ASCII).startsWith("%PDF") }
    } catch (_: Exception) {
        false
    }

    fun importFile(ctx: Context, file: File, name: String): Scan {
        val title = name.substringBeforeLast('.').ifBlank { null }
        val work = File(ctx.cacheDir, "import_" + System.nanoTime()).apply { mkdirs() }
        try {
            val pdf = isPdf(file)
            if (pdf) {
                val texts = Formats.pdfPageTexts(ctx, file)
                if (texts != null) {
                    val images = Capture.toPageFiles(ctx, listOf(Uri.fromFile(file)), work)
                    if (images.isEmpty()) throw IllegalStateException("No pages")
                    val read = images.mapIndexed { i, jpg ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(jpg.path, bounds)
                        jpg to (texts.getOrNull(i)?.toOcr(bounds.outWidth, bounds.outHeight)
                            ?: PageOcr(bounds.outWidth, bounds.outHeight, "", emptyList()))
                    }
                    val text = texts.joinToString("\n\n") { it.text }.trim()
                    val scan = ScanStore.create(ctx, read, text = text, title = title)
                    file.copyTo(scan.pdf, overwrite = true) // keeps its selectable text as made
                    return scan
                }
            }
            val pages = Capture.toPageFiles(ctx, listOf(Uri.fromFile(file)), work)
            if (pages.isEmpty()) throw IllegalStateException("No pages")
            val filter = Prefs.scanFilter(ctx)
            val rotate = Prefs.autoRotate(ctx)
            val originals = mutableListOf<File?>()
            val read = pages.mapIndexedNotNull { i, jpg ->
                val cleaned = if (pdf) null else try {
                    ScanCleanup.process(jpg, File(work, "clean_$i.jpg"), File(work, "orig_$i.jpg"), filter, rotate, false, 0)
                } catch (_: Throwable) { null }
                if (cleaned != null) {
                    originals.add(cleaned.orig)
                    cleaned.page to cleaned.ocr
                } else {
                    val bmp = Ocr.loadBitmap(jpg) ?: return@mapIndexedNotNull null
                    val ocr = try { Ocr.recognize(bmp) } finally { bmp.recycle() }
                    originals.add(null)
                    jpg to ocr
                }
            }
            if (read.isEmpty()) throw IllegalStateException("No pages")
            return ScanStore.create(ctx, read, title = title, originals = originals)
        } finally {
            work.deleteRecursively()
        }
    }
}
