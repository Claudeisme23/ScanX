package com.scanx.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Finds a page in a photo and flattens it. Works fully on the phone with no Google services:
 * the page is taken as the largest bright region (paper against a darker surface), and its
 * four corners are the region's extreme points along the two diagonals.
 */
object PageDetect {

    /** Corners in 0..1 image coordinates, clockwise from top-left, or null when no clear page is found. */
    fun corners(src: Bitmap): List<PointF>? {
        val long = 360
        val s = long.toFloat() / max(src.width, src.height)
        val w = (src.width * s).roundToInt().coerceAtLeast(8)
        val h = (src.height * s).roundToInt().coerceAtLeast(8)
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== src) small.recycle()

        val gray = IntArray(w * h) { i ->
            val c = px[i]
            ((c shr 16 and 0xff) * 30 + (c shr 8 and 0xff) * 59 + (c and 0xff) * 11) / 100
        }
        // 3x3 box blur keeps text strokes from splitting the page.
        val blur = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0; var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) { sum += gray[yy * w + xx]; n++ }
            }
            blur[y * w + x] = sum / n
        }
        val t = otsu(blur)
        val bright = BooleanArray(w * h) { blur[it] > t }

        // Largest 4-connected bright region.
        val label = IntArray(w * h)
        val queue = IntArray(w * h)
        var best = -1; var bestSize = 0; var next = 1
        for (start in 0 until w * h) {
            if (!bright[start] || label[start] != 0) continue
            var head = 0; var tail = 0
            queue[tail++] = start; label[start] = next
            while (head < tail) {
                val p = queue[head++]
                val x = p % w; val y = p / w
                if (x > 0) { val q = p - 1; if (bright[q] && label[q] == 0) { label[q] = next; queue[tail++] = q } }
                if (x < w - 1) { val q = p + 1; if (bright[q] && label[q] == 0) { label[q] = next; queue[tail++] = q } }
                if (y > 0) { val q = p - w; if (bright[q] && label[q] == 0) { label[q] = next; queue[tail++] = q } }
                if (y < h - 1) { val q = p + w; if (bright[q] && label[q] == 0) { label[q] = next; queue[tail++] = q } }
            }
            if (tail > bestSize) { bestSize = tail; best = next }
            next++
        }
        val total = w * h
        if (best < 0 || bestSize < total * 0.12 || bestSize > total * 0.97) return null

        var tl = 0; var tr = 0; var br = 0; var bl = 0
        var minSum = Int.MAX_VALUE; var maxSum = Int.MIN_VALUE; var minDiff = Int.MAX_VALUE; var maxDiff = Int.MIN_VALUE
        for (p in 0 until total) {
            if (label[p] != best) continue
            val x = p % w; val y = p / w
            val sum = x + y; val diff = x - y
            if (sum < minSum) { minSum = sum; tl = p }
            if (sum > maxSum) { maxSum = sum; br = p }
            if (diff > maxDiff) { maxDiff = diff; tr = p }
            if (diff < minDiff) { minDiff = diff; bl = p }
        }
        val pts = listOf(tl, tr, br, bl).map { PointF((it % w + 0.5f) / w, (it / w + 0.5f) / h) }
        if (area(pts) < 0.12f) return null
        return pts
    }

    /** A centered frame for when nothing was found, so the user can drag the corners. */
    fun fallback(): List<PointF> = listOf(PointF(0.06f, 0.06f), PointF(0.94f, 0.06f), PointF(0.94f, 0.94f), PointF(0.06f, 0.94f))

    /** Warps the quad (0..1 coordinates, clockwise from top-left) to a flat upright page. */
    fun flatten(src: Bitmap, quad: List<PointF>): Bitmap {
        val p = quad.map { PointF(it.x * src.width, it.y * src.height) }
        val outW = ((dist(p[0], p[1]) + dist(p[3], p[2])) / 2).roundToInt().coerceAtLeast(16)
        val outH = ((dist(p[0], p[3]) + dist(p[1], p[2])) / 2).roundToInt().coerceAtLeast(16)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val m = Matrix()
        m.setPolyToPoly(
            floatArrayOf(p[0].x, p[0].y, p[1].x, p[1].y, p[2].x, p[2].y, p[3].x, p[3].y), 0,
            floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat()), 0, 4
        )
        Canvas(out).apply {
            drawColor(android.graphics.Color.WHITE)
            drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        return out
    }

    private fun dist(a: PointF, b: PointF) = hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble()).toFloat()

    private fun area(p: List<PointF>): Float {
        var a = 0f
        for (i in p.indices) { val j = (i + 1) % p.size; a += p[i].x * p[j].y - p[j].x * p[i].y }
        return kotlin.math.abs(a) / 2f
    }

    private fun otsu(v: IntArray): Int {
        val hist = IntArray(256)
        v.forEach { hist[it.coerceIn(0, 255)]++ }
        val total = v.size
        var sum = 0.0
        for (i in 0..255) sum += i * hist[i].toDouble()
        var sumB = 0.0; var wB = 0; var best = 0.0; var t = 127
        for (i in 0..255) {
            wB += hist[i]; if (wB == 0) continue
            val wF = total - wB; if (wF == 0) break
            sumB += i * hist[i].toDouble()
            val mB = sumB / wB; val mF = (sum - sumB) / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; t = i }
        }
        return t
    }
}
