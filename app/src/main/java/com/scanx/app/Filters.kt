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

    fun apply(src: Bitmap, kind: Int): Bitmap = when (kind) {
        GRAY -> matrix(src, ColorMatrix().apply { setSaturation(0f) })
        BW -> blackWhite(src)
        MAGIC -> magic(src)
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

    /** Stretches each colour channel to full range, then lifts contrast and saturation. */
    private fun magic(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val lo = IntArray(3); val hi = IntArray(3)
        for (ch in 0..2) {
            val hist = IntArray(256)
            val shift = 16 - ch * 8
            var i = 0
            while (i < px.size) { hist[px[i] shr shift and 0xFF]++; i += 7 }
            val total = hist.sum()
            var acc = 0; lo[ch] = 0
            for (v in 0..255) { acc += hist[v]; if (acc > total * 0.01) { lo[ch] = v; break } }
            acc = 0; hi[ch] = 255
            for (v in 255 downTo 0) { acc += hist[v]; if (acc > total * 0.04) { hi[ch] = v; break } }
            if (hi[ch] - lo[ch] < 32) { lo[ch] = 0; hi[ch] = 255 }
        }
        val lut = Array(3) { ch -> IntArray(256) { v -> ((v - lo[ch]) * 255 / (hi[ch] - lo[ch])).coerceIn(0, 255) } }
        for (i in px.indices) {
            val c = px[i]
            px[i] = (0xFF shl 24) or (lut[0][c shr 16 and 0xFF] shl 16) or (lut[1][c shr 8 and 0xFF] shl 8) or lut[2][c and 0xFF]
        }
        val stretched = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val m = ColorMatrix().apply { setSaturation(1.35f) }
        val contrast = 1.15f
        val t = (1f - contrast) * 128f
        m.postConcat(ColorMatrix(floatArrayOf(contrast, 0f, 0f, 0f, t, 0f, contrast, 0f, 0f, t, 0f, 0f, contrast, 0f, t, 0f, 0f, 0f, 1f, 0f)))
        return matrix(stretched, m).also { stretched.recycle() }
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
