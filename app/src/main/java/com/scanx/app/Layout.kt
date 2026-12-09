package com.scanx.app

/**
 * Page layout from OCR line boxes, for Word and Excel export: visual rows, paragraphs, and
 * tables (columns found from where cells start). Pure Kotlin, unit tested.
 */
object Layout {

    private fun height(l: OcrLine) = (l.b - l.t).coerceAtLeast(1)

    /** Lines grouped into visual rows (top to bottom), each row's pieces left to right. */
    fun rows(lines: List<OcrLine>): List<List<OcrLine>> {
        val sorted = lines.filter { it.text.isNotBlank() }.sortedBy { (it.t + it.b) / 2 }
        val rows = mutableListOf<MutableList<OcrLine>>()
        var top = 0; var bottom = 0
        for (l in sorted) {
            val row = rows.lastOrNull()
            val overlap = minOf(bottom, l.b) - maxOf(top, l.t)
            if (row != null && overlap >= 0.5 * minOf(bottom - top, height(l))) {
                row.add(l)
                top = minOf(top, l.t); bottom = maxOf(bottom, l.b)
            } else {
                rows.add(mutableListOf(l))
                top = l.t; bottom = l.b
            }
        }
        return rows.map { r -> r.sortedBy { it.l } }
    }

    private fun median(values: List<Int>): Int = if (values.isEmpty()) 0 else values.sorted()[values.size / 2]

    /**
     * Paragraphs: rows are joined while they follow closely; a larger vertical gap, or a short
     * row ending a sentence, starts a new paragraph. A hyphen at a row's end joins the word.
     */
    fun paragraphs(lines: List<OcrLine>): List<String> {
        val rows = rows(lines)
        if (rows.isEmpty()) return emptyList()
        val lineH = median(rows.map { r -> r.maxOf { it.b } - r.minOf { it.t } }).coerceAtLeast(1)
        val fullWidth = rows.maxOf { r -> r.maxOf { it.r } - r.minOf { it.l } }.coerceAtLeast(1)
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var prevBottom = 0
        var prevShortEnd = false
        rows.forEachIndexed { i, r ->
            val text = r.joinToString(" ") { it.text.trim() }.trim()
            val top = r.minOf { it.t }
            val gap = top - prevBottom
            if (i > 0 && (gap > lineH * 0.75 || prevShortEnd)) {
                out.add(current.toString())
                current.setLength(0)
            }
            if (current.isNotEmpty()) {
                if (current.endsWith("-") && text.firstOrNull()?.isLowerCase() == true) current.setLength(current.length - 1)
                else current.append(' ')
            }
            current.append(text)
            prevBottom = r.maxOf { it.b }
            val width = r.maxOf { it.r } - r.minOf { it.l }
            prevShortEnd = width < fullWidth * 0.6 && text.lastOrNull() in setOf('.', ':', '!', '?', '。', '：')
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out
    }

    /**
     * A table: one list of cells per visual row. Columns come from clustering where pieces start
     * across all rows, so a value lines up under its header even when other rows skip a cell.
     */
    fun table(lines: List<OcrLine>): List<List<String>> {
        val rows = rows(lines)
        if (rows.isEmpty()) return emptyList()
        val lineH = median(rows.flatten().map { height(it) }).coerceAtLeast(1)
        val lefts = rows.flatten().map { it.l }.sorted()
        val anchors = mutableListOf<MutableList<Int>>()
        for (x in lefts) {
            val last = anchors.lastOrNull()
            if (last != null && x - last.last() <= lineH * 1.5) last.add(x) else anchors.add(mutableListOf(x))
        }
        val cols = anchors.map { it.average() }
        // Too many starts to be a table (scattered text): one row per line instead.
        if (cols.size > 30) return rows.map { r -> listOf(r.joinToString(" ") { it.text.trim() }) }
        return rows.map { r ->
            val cells = Array(cols.size) { "" }
            r.forEach { piece ->
                val c = cols.indices.minByOrNull { kotlin.math.abs(cols[it] - piece.l) } ?: 0
                cells[c] = if (cells[c].isEmpty()) piece.text.trim() else cells[c] + " " + piece.text.trim()
            }
            cells.toList()
        }.let { trimEmptyColumns(it) }
    }

    private fun trimEmptyColumns(rows: List<List<String>>): List<List<String>> {
        if (rows.isEmpty()) return rows
        val keep = rows[0].indices.filter { c -> rows.any { it[c].isNotEmpty() } }
        return rows.map { r -> keep.map { r[it] } }
    }
}
