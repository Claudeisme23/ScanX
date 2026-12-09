package com.scanx.app

/**
 * Scan clean-up maths on plain ARGB pixel arrays, with no Android classes, so it runs in JVM unit
 * tests and stays small (no OpenCV). [Filters] wraps these for Bitmaps.
 *
 * Magic clean: estimate the paper's colour across the page (shadows, uneven light, glare) on a
 * coarse grid, divide every pixel by it so the paper comes out evenly white, stretch the contrast,
 * then sharpen the brightness with an unsharp mask. Colour ink keeps its colour.
 */
object ImageClean {

    fun luma(c: Int) = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000

    /**
     * Paper colour per grid cell, as three channel planes of [gw] x [gh]. Each cell takes the
     * average colour of its brightest pixels (top ~15% by brightness), which is the paper under
     * text. A max filter then carries paper colour over cells filled by large dark areas, and two
     * box blurs smooth the result so the correction has no visible seams.
     */
    class Background(val gw: Int, val gh: Int, val cell: Int, val r: FloatArray, val g: FloatArray, val b: FloatArray)

    fun estimateBackground(px: IntArray, w: Int, h: Int): Background {
        val cell = maxOf(8, maxOf(w, h) / 64)
        val gw = (w + cell - 1) / cell
        val gh = (h + cell - 1) / cell
        val n = gw * gh
        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n); val y = FloatArray(n)
        val hist = IntArray(256)
        val step = maxOf(1, cell / 16) // sample ~16x16 points per cell
        for (cy in 0 until gh) for (cx in 0 until gw) {
            java.util.Arrays.fill(hist, 0)
            val x0 = cx * cell; val y0 = cy * cell
            val x1 = minOf(w, x0 + cell); val y1 = minOf(h, y0 + cell)
            var count = 0
            var yy = y0
            while (yy < y1) {
                var xx = x0
                val row = yy * w
                while (xx < x1) { hist[luma(px[row + xx])]++; count++; xx += step }
                yy += step
            }
            // Brightness above which the top 15% of samples lie.
            var acc = 0; var cut = 255
            val want = maxOf(1, count * 15 / 100)
            for (v in 255 downTo 0) { acc += hist[v]; if (acc >= want) { cut = v; break } }
            var sr = 0L; var sg = 0L; var sb = 0L; var k = 0
            yy = y0
            while (yy < y1) {
                var xx = x0
                val row = yy * w
                while (xx < x1) {
                    val c = px[row + xx]
                    if (luma(c) >= cut) { sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF; k++ }
                    xx += step
                }
                yy += step
            }
            val i = cy * gw + cx
            if (k == 0) { r[i] = 255f; g[i] = 255f; b[i] = 255f } else {
                r[i] = sr.toFloat() / k; g[i] = sg.toFloat() / k; b[i] = sb.toFloat() / k
            }
            y[i] = (r[i] * 299 + g[i] * 587 + b[i] * 114) / 1000f
        }
        // Paper is light and nearly neutral, and lighting changes smoothly. Cells that are strongly
        // coloured, or much darker than nearby paper (photos, filled boxes, dark headings), are
        // treated as holes and filled in from the paper around them.
        val valid = BooleanArray(n)
        for (i in 0 until n) {
            val chroma = maxOf(r[i], g[i], b[i]) - minOf(r[i], g[i], b[i])
            valid[i] = chroma < 0.22f * y[i] + 12f && y[i] > 40f
        }
        val near = FloatArray(n)
        for (cy in 0 until gh) for (cx in 0 until gw) {
            var m = 0f
            for (dy in -3..3) for (dx in -3..3) {
                val nx = cx + dx; val ny = cy + dy
                if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                val j = ny * gw + nx
                if (valid[j] && y[j] > m) m = y[j]
            }
            near[cy * gw + cx] = m
        }
        for (i in 0 until n) if (valid[i] && y[i] < 0.72f * near[i]) valid[i] = false
        val mr = r.copyOf(); val mg = g.copyOf(); val mb = b.copyOf()
        if (valid.none { it }) {
            // Nothing looks like paper (a photo, a dark card): leave the colours alone.
            java.util.Arrays.fill(mr, 255f); java.util.Arrays.fill(mg, 255f); java.util.Arrays.fill(mb, 255f)
        } else {
            val filled = valid.copyOf()
            var pending = filled.count { !it }
            var guard = 0
            while (pending > 0 && guard++ < gw + gh) {
                val next = filled.copyOf()
                for (cy in 0 until gh) for (cx in 0 until gw) {
                    val i = cy * gw + cx
                    if (filled[i]) continue
                    var sr = 0f; var sg = 0f; var sb = 0f; var k = 0
                    for (dy in -1..1) for (dx in -1..1) {
                        val nx = cx + dx; val ny = cy + dy
                        if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                        val j = ny * gw + nx
                        if (filled[j]) { sr += mr[j]; sg += mg[j]; sb += mb[j]; k++ }
                    }
                    if (k > 0) { mr[i] = sr / k; mg[i] = sg / k; mb[i] = sb / k; next[i] = true; pending-- }
                }
                System.arraycopy(next, 0, filled, 0, n)
            }
        }
        repeat(2) { boxBlurGrid(mr, gw, gh); boxBlurGrid(mg, gw, gh); boxBlurGrid(mb, gw, gh) }
        return Background(gw, gh, cell, mr, mg, mb)
    }

    private fun boxBlurGrid(a: FloatArray, gw: Int, gh: Int) {
        val t = FloatArray(a.size)
        for (y in 0 until gh) for (x in 0 until gw) {
            var s = 0f; var k = 0
            for (d in -1..1) { val nx = x + d; if (nx in 0 until gw) { s += a[y * gw + nx]; k++ } }
            t[y * gw + x] = s / k
        }
        for (y in 0 until gh) for (x in 0 until gw) {
            var s = 0f; var k = 0
            for (d in -1..1) { val ny = y + d; if (ny in 0 until gh) { s += t[ny * gw + x]; k++ } }
            a[y * gw + x] = s / k
        }
    }

    /**
     * Cleans [px] in place. [gray] turns the result grey. Returns false (pixels untouched or
     * partly processed but still valid) only when the image is too small to work on.
     */
    fun magic(px: IntArray, w: Int, h: Int, gray: Boolean = false, sharpen: Float = 0.7f): Boolean {
        if (w < 16 || h < 16 || px.size < w * h) return false
        val bg = estimateBackground(px, w, h)
        val cell = bg.cell.toFloat()

        // 1. Divide by the paper colour (bilinear across the grid). Gain is capped so dark photos
        //    and very dark corners aren't blown out.
        val hist = IntArray(256)
        for (yy in 0 until h) {
            val gy = ((yy + 0.5f) / cell - 0.5f).coerceIn(0f, (bg.gh - 1).toFloat())
            val y0 = gy.toInt(); val y1 = minOf(bg.gh - 1, y0 + 1); val fy = gy - y0
            val row = yy * w
            for (xx in 0 until w) {
                val gx = ((xx + 0.5f) / cell - 0.5f).coerceIn(0f, (bg.gw - 1).toFloat())
                val x0 = gx.toInt(); val x1 = minOf(bg.gw - 1, x0 + 1); val fx = gx - x0
                val i00 = y0 * bg.gw + x0; val i01 = y0 * bg.gw + x1; val i10 = y1 * bg.gw + x0; val i11 = y1 * bg.gw + x1
                val w00 = (1 - fx) * (1 - fy); val w01 = fx * (1 - fy); val w10 = (1 - fx) * fy; val w11 = fx * fy
                val br = bg.r[i00] * w00 + bg.r[i01] * w01 + bg.r[i10] * w10 + bg.r[i11] * w11
                val bgg = bg.g[i00] * w00 + bg.g[i01] * w01 + bg.g[i10] * w10 + bg.g[i11] * w11
                val bb = bg.b[i00] * w00 + bg.b[i01] * w01 + bg.b[i10] * w10 + bg.b[i11] * w11
                val c = px[row + xx]
                val nr = div(c shr 16 and 0xFF, br)
                val ng = div(c shr 8 and 0xFF, bgg)
                val nb = div(c and 0xFF, bb)
                val v = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                px[row + xx] = v
                hist[luma(v)]++
            }
        }

        // 2. Contrast stretch: the darkest ~0.5% becomes black, near-paper becomes clean white,
        //    with a slight gamma that darkens faint text.
        val total = w.toLong() * h
        var acc = 0L; var lo = 0
        for (v in 0..255) { acc += hist[v]; if (acc > total / 200) { lo = v; break } }
        lo = lo.coerceAtMost(90)
        val hi = 236
        val lut = IntArray(256) { v ->
            val t = ((v - lo).toFloat() / (hi - lo)).coerceIn(0f, 1f)
            (255f * Math.pow(t.toDouble(), 1.25).toFloat() + 0.5f).toInt().coerceIn(0, 255)
        }
        for (i in 0 until w * h) {
            val c = px[i]
            val r = lut[c shr 16 and 0xFF]; val g = lut[c shr 8 and 0xFF]; val b = lut[c and 0xFF]
            px[i] = if (gray) {
                val l = (r * 299 + g * 587 + b * 114) / 1000
                (0xFF shl 24) or (l shl 16) or (l shl 8) or l
            } else (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // 3. Unsharp mask on brightness only (one byte per pixel of extra memory, twice).
        if (sharpen > 0f) unsharp(px, w, h, sharpen)
        return true
    }

    private fun div(v: Int, bg: Float): Int {
        val b = bg.coerceAtLeast(1f)
        // Up to 3x brighter on paper; dark areas (bg < 80) get at most 1.6x so they don't wash out.
        val maxGain = if (b < 80f) 1.6f else 3f
        val gain = (255f / b).coerceAtMost(maxGain)
        return (v * gain + 0.5f).toInt().coerceIn(0, 255)
    }

    /** Sharpens by adding [amount] x (brightness - blurred brightness) to each channel. */
    fun unsharp(px: IntArray, w: Int, h: Int, amount: Float) {
        val n = w * h
        val y = ByteArray(n)
        for (i in 0 until n) y[i] = luma(px[i]).toByte()
        val blur = ByteArray(n)
        // 3x3 box blur, separable: rows into blur, then columns back from blur using a small rolling sum.
        for (yy in 0 until h) {
            val row = yy * w
            for (xx in 0 until w) {
                val a = y[row + maxOf(0, xx - 1)].toInt() and 0xFF
                val b = y[row + xx].toInt() and 0xFF
                val c = y[row + minOf(w - 1, xx + 1)].toInt() and 0xFF
                blur[row + xx] = ((a + b + c) / 3).toByte()
            }
        }
        val prev = ByteArray(w); val cur = ByteArray(w)
        System.arraycopy(blur, 0, prev, 0, w)
        for (yy in 0 until h) {
            val row = yy * w
            System.arraycopy(blur, row, cur, 0, w)
            val nextRow = minOf(h - 1, yy + 1) * w
            for (xx in 0 until w) {
                val v = ((prev[xx].toInt() and 0xFF) + (cur[xx].toInt() and 0xFF) + (blur[nextRow + xx].toInt() and 0xFF)) / 3
                val d = (((y[row + xx].toInt() and 0xFF) - v) * amount).toInt()
                if (d != 0) {
                    val c = px[row + xx]
                    val r = ((c shr 16 and 0xFF) + d).coerceIn(0, 255)
                    val g = ((c shr 8 and 0xFF) + d).coerceIn(0, 255)
                    val b = ((c and 0xFF) + d).coerceIn(0, 255)
                    px[row + xx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            System.arraycopy(cur, 0, prev, 0, w)
        }
    }

    // ---- Blur detection ----

    /**
     * Sharpness of a grey image ([gray] values 0..255): the variance of the Laplacian over tiles
     * that hold content (text or edges), taking the 80th percentile so a few sharp tiles carry a
     * page with wide margins. Returns -1 when the image has no content at all (a blank page is not
     * "blurry").
     */
    fun sharpness(gray: IntArray, w: Int, h: Int): Double {
        if (w < 32 || h < 32) return -1.0
        val tile = maxOf(16, maxOf(w, h) / 24)
        val tw = (w + tile - 1) / tile; val th = (h + tile - 1) / tile
        val lapSum = DoubleArray(tw * th); val lapSq = DoubleArray(tw * th)
        val gSum = DoubleArray(tw * th); val gSq = DoubleArray(tw * th); val cnt = IntArray(tw * th)
        for (y in 1 until h - 1) {
            val row = y * w
            val ti = (y / tile) * tw
            for (x in 1 until w - 1) {
                val c = gray[row + x]
                val lap = (gray[row + x - 1] + gray[row + x + 1] + gray[row - w + x] + gray[row + w + x] - 4 * c).toDouble()
                val t = ti + x / tile
                lapSum[t] += lap; lapSq[t] += lap * lap
                gSum[t] += c.toDouble(); gSq[t] += c.toDouble() * c
                cnt[t]++
            }
        }
        val vars = ArrayList<Double>()
        for (t in 0 until tw * th) {
            val k = cnt[t]
            if (k < 64) continue
            val gMean = gSum[t] / k
            val gStd = Math.sqrt((gSq[t] / k - gMean * gMean).coerceAtLeast(0.0))
            if (gStd < 12.0) continue // flat paper or flat colour: nothing to judge
            val lMean = lapSum[t] / k
            vars.add(lapSq[t] / k - lMean * lMean)
        }
        if (vars.size < 3) return -1.0
        vars.sort()
        return vars[((vars.size - 1) * 0.8).toInt()]
    }

    /** The long side the image is scaled to before [sharpness], so the threshold means the same on every phone. */
    const val BLUR_SIDE = 1000

    /** Below this (at [BLUR_SIDE]) a page reads as blurry. Calibrated on synthetic pages; tune on device. */
    const val BLUR_THRESHOLD = 150.0

    fun isBlurry(score: Double) = score in 0.0..BLUR_THRESHOLD

    /** ARGB to grey values 0..255, in a new array. */
    fun toGray(px: IntArray): IntArray = IntArray(px.size) { luma(px[it]) }
}
