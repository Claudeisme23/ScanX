package com.scanx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrientationTest {
    @Test
    fun snapsAnglesToQuarterTurns() {
        assertEquals(0, Orientation.snap(3f))
        assertEquals(90, Orientation.snap(88f))
        assertEquals(180, Orientation.snap(-179f))
        assertEquals(270, Orientation.snap(-91f))
        assertEquals(0, Orientation.snap(Float.NaN))
    }

    @Test
    fun scoresRealWordsAboveGibberish() {
        val good = Orientation.textScore("Invoice number 2041\nTotal amount due before the date")
        val bad = Orientation.textScore("pXq ʇ ssrt ,, lll wvwv 0 1 1")
        assertTrue(good > 30)
        assertTrue(bad < 5)
        assertEquals(8, Orientation.textScore("发票号码"))
    }

    @Test
    fun sidewaysLines() {
        val tall = (0 until 5).map { OcrLine("line text", 10, 0, 30, 300) }
        val wide = (0 until 5).map { OcrLine("line text", 0, 10, 300, 30) }
        assertTrue(Orientation.looksSideways(tall))
        assertTrue(!Orientation.looksSideways(wide))
    }

    @Test
    fun candidatesAndPick() {
        assertEquals(emptyList<Int>(), Orientation.candidates(200, 0, false))
        assertEquals(listOf(90, 270), Orientation.candidates(200, 90, false))
        assertEquals(listOf(180, 90, 270), Orientation.candidates(5, 0, false))
        // Clearly better upside down: turn it.
        assertEquals(180, Orientation.pick(10, 0, mapOf(180 to 120, 90 to 3, 270 to 0)))
        // Only a little better: leave it.
        assertEquals(0, Orientation.pick(100, 0, mapOf(180 to 110)))
        // OCR said the text runs sideways: the better of the two turns wins.
        assertEquals(270, Orientation.pick(150, 90, mapOf(90 to 20, 270 to 140)))
        // Nothing readable anywhere: leave it.
        assertEquals(0, Orientation.pick(0, 0, mapOf(180 to 5)))
    }
}
