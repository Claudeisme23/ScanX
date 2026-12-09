package com.scanx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageCleanTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    private fun r(c: Int) = c shr 16 and 0xFF

    /** A page with a shadow falling from left (dark) to right (bright) and a few "text" bars. */
    private fun shadowedPage(w: Int, h: Int): IntArray = IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        val light = 0.45 + 0.55 * x / w
        val ink = (y % 40 in 10..14) && (x % 60 in 5..45)
        val base = if (ink) 30.0 else 235.0
        val v = (base * light).toInt()
        rgb(v, v, (v * 0.95).toInt())
    }

    @Test
    fun magicEvensOutShadowsAndKeepsTextDark() {
        val w = 400; val h = 300
        val px = shadowedPage(w, h)
        val leftPaperBefore = r(px[5 * w + 2])
        val rightPaperBefore = r(px[5 * w + w - 3])
        assertTrue(rightPaperBefore - leftPaperBefore > 80)
        assertTrue(ImageClean.magic(px, w, h))
        val leftPaper = r(px[5 * w + 2])
        val rightPaper = r(px[5 * w + w - 3])
        assertTrue("paper should be near white, was $leftPaper / $rightPaper", leftPaper > 225 && rightPaper > 225)
        assertTrue(kotlin.math.abs(leftPaper - rightPaper) < 20)
        val inkLeft = r(px[12 * w + 20])
        val inkRight = r(px[12 * w + w - 20])
        assertTrue("text should stay dark, was $inkLeft / $inkRight", inkLeft < 90 && inkRight < 90)
    }

    @Test
    fun magicGrayHasNoColour() {
        val w = 120; val h = 90
        val px = IntArray(w * h) { rgb(220, 180, 120) }
        for (x in 20..100) px[40 * w + x] = rgb(200, 20, 20)
        ImageClean.magic(px, w, h, gray = true)
        px.forEach { c -> assertEquals(c shr 16 and 0xFF, c and 0xFF); assertEquals(c shr 8 and 0xFF, c and 0xFF) }
    }

    @Test
    fun tinyImagesAreLeftAlone() {
        val px = IntArray(4 * 4) { rgb(10, 20, 30) }
        val copy = px.copyOf()
        assertTrue(!ImageClean.magic(px, 4, 4))
        assertTrue(px.contentEquals(copy))
    }

    private fun textGray(w: Int, h: Int): IntArray = IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        if ((y % 24 in 8..11) && ((x / 3) % 3 != 0) && x in 40 until w - 40) 20 else 235
    }

    private fun boxBlur(g: IntArray, w: Int, h: Int, r: Int, passes: Int): IntArray {
        var a = g
        repeat(passes) {
            val b = IntArray(a.size)
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0; var n = 0
                for (dy in -r..r) for (dx in -r..r) {
                    val nx = x + dx; val ny = y + dy
                    if (nx in 0 until w && ny in 0 until h) { s += a[ny * w + nx]; n++ }
                }
                b[y * w + x] = s / n
            }
            a = b
        }
        return a
    }

    @Test
    fun sharpTextIsNotBlurryAndSoftTextIs() {
        val w = 400; val h = 500
        val sharp = textGray(w, h)
        val sharpScore = ImageClean.sharpness(sharp, w, h)
        val soft = boxBlur(sharp, w, h, 2, 3)
        val softScore = ImageClean.sharpness(soft, w, h)
        assertTrue("sharp $sharpScore", !ImageClean.isBlurry(sharpScore))
        assertTrue("soft $softScore", ImageClean.isBlurry(softScore))
        assertTrue(sharpScore > softScore * 5)
    }

    @Test
    fun blankPageIsNotCalledBlurry() {
        val w = 300; val h = 400
        val score = ImageClean.sharpness(IntArray(w * h) { 240 }, w, h)
        assertEquals(-1.0, score, 0.0)
        assertTrue(!ImageClean.isBlurry(score))
    }
}
