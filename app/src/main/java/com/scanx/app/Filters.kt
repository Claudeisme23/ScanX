package com.scanx.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import java.io.File

/** Page filters. The first filter keeps each page's original in scan/orig, so Original can undo it. */
object Filters {
    const val ORIGINAL = 0
    const val GRAY = 1
    const val BW = 2
    const val MAGIC = 3
    /** Magic clean, in grey. */
    const val MAGIC_GRAY = 4

    fun apply(src: Bitmap, kind: Int): Bitmap = when (kind) {
        GRAY -> matrix(src, ColorMatrix().apply { setSaturation(0f) })
        BW -> blackWhite(src)
        MAGIC -> magic(src, gray = false)
        MAGIC_GRAY -> magic(src, gray = true)
        else -> src
    }

    private fun matrix(src: Bitmap, m: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(m) })
        return out
    }

    private fun luma(c: Int) = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000

    /** Adaptive threshold against the local average, so shadows across the page don't turn black. */
    private fun blackWhite(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val integral = IntArray((w + 1) * (h + 1)) // fits: at most 2200 x 2933 x 255
        for (y in 0 until h) {
            var row = 0
            for (x in 0 until w) {
                row += luma(px[y * w + x])
                integral[(y + 1) * (w + 1) + x + 1] = integral[y * (w + 1) + x + 1] + row
            }
        }
        val r = maxOf(8, w / 32)
        for (y in 0 until h) {
            val y0 = maxOf(0, y - r); val y1 = minOf(h, y + r + 1)
            for (x in 0 until w) {
                val x0 = maxOf(0, x - r); val x1 = minOf(w, x + r + 1)
                val sum = integral[y1 * (w + 1) + x1] - integral[y0 * (w + 1) + x1] -
                    integral[y1 * (w + 1) + x0] + integral[y0 * (w + 1) + x0]
                val mean = sum / ((x1 - x0) * (y1 - y0))
                px[y * w + x] = if (luma(px[y * w + x]) < mean * 0.88) 0xFF000000.toInt() else -1
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Removes shadows and uneven light, evens out the paper to white, stretches contrast and
     * sharpens (see [ImageClean]). If memory runs short the page is left as it was.
     */
    private fun magic(src: Bitmap, gray: Boolean): Bitmap = try {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        if (!ImageClean.magic(px, w, h, gray)) src
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    } catch (e: OutOfMemoryError) {
        src
    } catch (e: Exception) {
        src
    }

    /** Applies [kind] to every page in place and rebuilds the PDF. Keeps OCR as it was. */
    fun applyToScan(ctx: android.content.Context, scan: Scan, kind: Int) {
        val origDir = File(scan.dir, "orig")
        if (kind == ORIGINAL) {
            if (!origDir.exists()) return
            scan.pages.forEach { page -> File(origDir, page.name).takeIf { it.exists() }?.copyTo(page, overwrite = true) }
            origDir.deleteRecursively()
        } else {
            origDir.mkdirs()
            scan.pages.forEach { page ->
                val orig = File(origDir, page.name)
                if (!orig.exists()) page.copyTo(orig)
                val bmp = Ocr.loadBitmap(orig, 2200) ?: return@forEach
                val out = apply(bmp, kind)
                val tmp = File(scan.dir, page.name + ".tmp")
                tmp.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                tmp.renameTo(page)
                if (out !== bmp) out.recycle()
                bmp.recycle()
            }
        }
        PdfWriter.write(ctx, scan.pages.map { it to Ocr.forPage(it) }, PdfSize.ORIGINAL, scan.pdf)
    }
}
