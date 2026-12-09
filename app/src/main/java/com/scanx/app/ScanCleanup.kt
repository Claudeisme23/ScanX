package com.scanx.app

import android.graphics.Bitmap
import android.graphics.Matrix
import java.io.File

/**
 * What happens to each new camera or gallery page before it is saved: blur check, the default
 * filter (Magic clean unless changed in Scan settings), auto-rotate, then OCR. Blocking: call off
 * the main thread. Every step fails quietly and leaves the page as it was.
 */
object ScanCleanup {

    /** One processed page. [orig] is the unfiltered page (rotated like [page]) when a filter was applied. */
    class Page(val page: File, val orig: File?, val ocr: PageOcr, val blurry: Boolean, val thumb: Bitmap?)

    /** Variance-of-Laplacian sharpness on a copy scaled to [ImageClean.BLUR_SIDE]; -1 if unknown. */
    fun sharpness(src: Bitmap): Double = try {
        val scale = ImageClean.BLUR_SIDE.toFloat() / maxOf(src.width, src.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(src, maxOf(1, (src.width * scale).toInt()), maxOf(1, (src.height * scale).toInt()), true) else src
        val w = small.width
        val h = small.height
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== src) small.recycle()
        for (i in px.indices) px[i] = ImageClean.luma(px[i])
        ImageClean.sharpness(px, w, h)
    } catch (_: Throwable) {
        -1.0
    }

    fun rotate(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /**
     * Rotation (clockwise degrees) that makes the page read upright, judged by OCR: only tried when
     * the page reads poorly, runs sideways, or OCR reports turned text. Probes run on a small copy.
     */
    fun detectRotation(page: Bitmap, ocr: PageOcr): Int = try {
        val base = Orientation.textScore(ocr.text)
        val tries = Orientation.candidates(base, ocr.textAngle, Orientation.looksSideways(ocr.lines))
        if (tries.isEmpty()) 0 else {
            val scale = 1400f / maxOf(page.width, page.height)
            val small = if (scale < 1f) Bitmap.createScaledBitmap(page, maxOf(1, (page.width * scale).toInt()), maxOf(1, (page.height * scale).toInt()), true) else page
            val scores = HashMap<Int, Int>()
            for (deg in tries) {
                val turned = rotate(small, deg)
                scores[deg] = try { Orientation.textScore(Ocr.recognize(turned).text) } catch (_: Exception) { 0 }
                if (turned !== small) turned.recycle()
            }
            if (small !== page) small.recycle()
            Orientation.pick(base, ocr.textAngle, scores)
        }
    } catch (_: Throwable) {
        0
    }

    private fun save(bmp: Bitmap, f: File, quality: Int = 92) {
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
    }

    /**
     * Processes [src] (a JPEG in a work folder). Writes the result as [outPage] and, when a filter
     * changed it, the unfiltered page as [outOrig]. Never throws for image problems: falls back to
     * plain OCR of the page as it came.
     */
    fun process(
        src: File, outPage: File, outOrig: File,
        filter: Int, autoRotate: Boolean, blurCheck: Boolean, thumbWidth: Int
    ): Page? {
        val bmp = Ocr.loadBitmap(src) ?: return null
        var original: Bitmap = bmp
        var cleaned: Bitmap = bmp
        try {
            val blurry = blurCheck && ImageClean.isBlurry(sharpness(bmp))
            if (filter != Filters.ORIGINAL) cleaned = try { Filters.apply(bmp, filter) } catch (_: Throwable) { bmp }
            var ocr = Ocr.recognize(cleaned)
            var turned = false
            if (autoRotate) {
                val deg = detectRotation(cleaned, ocr)
                if (deg != 0) {
                    try {
                        val c2 = rotate(cleaned, deg)
                        val o2 = if (original === cleaned) c2 else rotate(original, deg)
                        if (cleaned !== bmp) cleaned.recycle()
                        if (original !== bmp && original !== cleaned) original.recycle()
                        cleaned = c2
                        original = o2
                        turned = true
                        ocr = Ocr.recognize(cleaned)
                    } catch (_: Throwable) {
                    }
                }
            }
            val filtered = cleaned !== original
            if (filtered || turned) save(cleaned, outPage) else src.copyTo(outPage, overwrite = true)
            val orig = if (filtered) outOrig.also { save(original, it, 90) } else null
            val thumb = if (thumbWidth > 0) try { scaled(cleaned, thumbWidth) } catch (_: Throwable) { null } else null
            return Page(outPage, orig, ocr, blurry, thumb)
        } finally {
            if (cleaned !== bmp && !cleaned.isRecycled) cleaned.recycle()
            if (original !== bmp && original !== cleaned && !original.isRecycled) original.recycle()
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun scaled(bitmap: Bitmap, maxWidth: Int): Bitmap {
        val w = minOf(maxWidth, bitmap.width)
        if (w == bitmap.width) return bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
        return Bitmap.createScaledBitmap(bitmap, w, maxOf(1, bitmap.height * w / bitmap.width), true)
    }
}
