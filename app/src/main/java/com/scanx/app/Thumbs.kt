package com.scanx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.util.concurrent.Executors

/**
 * Small page previews for lists. Each is made once from the full page and kept as a tiny JPEG in the
 * cache folder, so scrolling decodes a few KB instead of a multi-megabyte scan. Uses RGB_565 (half the
 * memory; pages have no transparency) and its own threads, so previews never wait behind a save or OCR.
 */
object Thumbs {
    val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "thumbs").apply { priority = Thread.NORM_PRIORITY - 1 } }

    private fun cacheFile(ctx: Context, page: File, maxSide: Int): File {
        val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
        val key = (page.absolutePath.hashCode().toLong() and 0xffffffffL).toString(16)
        return File(dir, "${key}_${page.lastModified()}_$maxSide.jpg")
    }

    /** Call off the main thread. Returns null when the page can't be read. */
    fun load(ctx: Context, page: File, maxSide: Int): Bitmap? {
        val cached = cacheFile(ctx, page, maxSide)
        if (cached.exists()) {
            try {
                BitmapFactory.decodeFile(cached.path, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                })?.let { return it }
            } catch (_: Exception) {
            }
            cached.delete()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val decoded = BitmapFactory.decodeFile(page.path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }) ?: return null
        val longSide = maxOf(decoded.width, decoded.height)
        val bmp = if (longSide > maxSide) {
            val s = maxSide.toFloat() / longSide
            Bitmap.createScaledBitmap(decoded, (decoded.width * s).toInt().coerceAtLeast(1), (decoded.height * s).toInt().coerceAtLeast(1), true)
                .also { if (it !== decoded) decoded.recycle() }
        } else decoded
        try {
            // Old previews of the same page (before an edit) are left for the system to clear with the cache.
            val tmp = File(cached.parentFile, cached.name + ".tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            tmp.renameTo(cached)
        } catch (_: Exception) {
        }
        return bmp
    }

    /** Removes cached previews of a scan's pages, e.g. when it is deleted. Safe to call anywhere off the main thread. */
    fun trim(ctx: Context, maxFiles: Int = 600) {
        val files = File(ctx.cacheDir, "thumbs").listFiles() ?: return
        if (files.size <= maxFiles) return
        files.sortedBy { it.lastModified() }.take(files.size - maxFiles).forEach { it.delete() }
    }
}
