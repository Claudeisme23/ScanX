package com.scanx.app

/** Pure helpers for finding pages that were scanned sideways or upside down. */
object Orientation {

    /** An OCR angle (degrees, clockwise, -180..180) snapped to 0, 90, 180 or 270. */
    fun snap(angle: Float): Int {
        if (angle.isNaN()) return 0
        var a = angle % 360f
        if (a < 0) a += 360f
        return ((Math.round(a / 90f) % 4) * 90)
    }

    private val vowels = "aeiouyàâäéèêëîïôöùûüAEIOUYÀÂÄÉÈÊËÎÏÔÖÙÛÜ"

    /**
     * How much real text OCR found: letters in word-like tokens (3+ letters with at least one
     * vowel, which upside-down gibberish often lacks), plus Chinese characters counted double.
     */
    fun textScore(text: String): Int {
        var score = 0
        text.split(Regex("[^\\p{L}]+")).forEach { token ->
            if (token.isEmpty()) return@forEach
            val han = token.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            if (han > 0) { score += han * 2; return@forEach }
            if (token.length >= 3 && token.any { it in vowels } && token.length <= 20) score += token.length
        }
        return score
    }

    /** True when most recognised lines are taller than wide: the page is likely on its side. */
    fun looksSideways(lines: List<OcrLine>): Boolean {
        val long = lines.filter { it.text.length >= 4 }
        if (long.size < 2) return false
        val tall = long.count { (it.b - it.t) > (it.r - it.l) * 1.5 }
        return tall * 2 > long.size
    }

    /**
     * Rotations (clockwise degrees) worth trying on a page, given what OCR found the right way up.
     * Empty when the page already reads well.
     */
    fun candidates(score: Int, textAngle: Int, sideways: Boolean): List<Int> = when {
        textAngle == 90 || textAngle == 270 -> listOf(90, 270)
        textAngle == 180 -> listOf(180)
        sideways -> listOf(90, 270)
        score < 40 -> listOf(180, 90, 270)
        else -> emptyList()
    }

    /**
     * The rotation to apply, from the scores of the rotations [tried]. When OCR itself said the
     * text runs another way ([textAngle] not 0), a rotation that reads about as well is enough;
     * otherwise it has to read clearly better than the page as it is.
     */
    fun pick(baseScore: Int, textAngle: Int, tried: Map<Int, Int>): Int {
        val best = tried.maxByOrNull { it.value } ?: return 0
        if (best.value < 20) return 0
        return if (textAngle != 0) {
            if (best.value >= baseScore * 0.8) best.key else 0
        } else {
            if (best.value > baseScore * 1.6 && best.value > baseScore + 15) best.key else 0
        }
    }
}
