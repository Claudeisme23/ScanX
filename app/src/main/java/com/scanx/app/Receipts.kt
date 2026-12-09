package com.scanx.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Expense(val id: Long, val vendor: String, val date: String, val amount: Double, val scanId: String)

data class ReceiptGuess(val vendor: String, val date: String, val total: String)

/** Best guesses for a receipt's vendor, date (yyyy-MM-dd) and total. The user confirms them. */
object ReceiptParser {

    private val amountRx = Regex("""(?<![\d.,])(\d{1,3}(?:[ ,.\u00A0]\d{3})+[.,]\d{2}|\d+[.,]\d{2})(?![\d])""")
    private val totalWords = Regex(
        """(?i)(grand\s*total|total\s*ttc|net\s*[àa]\s*payer|[àa]\s*payer|montant|amount\s*due|balance\s*due|total|合计|总计|实付|应付|实收)"""
    )
    private val notTotal = Regex("""(?i)(sub\s*-?\s*total|sous\s*-?\s*total|total\s*ht|tva|vat|tax|change|rendu|monnaie|items?|articles?)""")

    /** A total line with an amount, plus a few other amounts: likely a receipt or invoice. */
    fun looksLikeReceipt(text: String): Boolean {
        val lines = text.lines()
        val hasTotal = lines.any { totalWords.containsMatchIn(it) && !notTotal.containsMatchIn(it) && amountRx.containsMatchIn(it) } ||
            lines.zipWithNext().any { (a, b) -> totalWords.containsMatchIn(a) && amountRx.containsMatchIn(b) }
        return hasTotal && amountRx.findAll(text).count() >= 3
    }

    fun parse(text: String): ReceiptGuess {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return ReceiptGuess(vendor(lines), date(text), total(lines))
    }

    /** "1 234,50" or "1,234.50" -> 1234.5 */
    fun toNumber(raw: String): Double? {
        var s = raw.trim().replace(Regex("[^0-9.,]"), "")
        if (s.isEmpty()) return null
        val lastSep = maxOf(s.lastIndexOf('.'), s.lastIndexOf(','))
        s = if (lastSep >= 0 && s.length - lastSep - 1 in 1..2) {
            s.substring(0, lastSep).replace(Regex("[.,]"), "") + "." + s.substring(lastSep + 1)
        } else s.replace(Regex("[.,]"), "")
        return s.toDoubleOrNull()
    }

    private fun total(lines: List<String>): String {
        for (i in lines.indices.reversed()) {
            val line = lines[i]
            if (!totalWords.containsMatchIn(line) || notTotal.containsMatchIn(line)) continue
            amountRx.findAll(line).lastOrNull()?.let { return it.value }
            lines.getOrNull(i + 1)?.let { next -> amountRx.find(next)?.let { return it.value } }
        }
        // Fallback: the largest amount on the receipt.
        return lines.flatMap { l -> amountRx.findAll(l).map { it.value }.toList() }
            .maxByOrNull { toNumber(it) ?: 0.0 }.orEmpty()
    }

    private fun date(text: String): String {
        Regex("""(20\d{2})[-/.年](\d{1,2})[-/.月](\d{1,2})""").find(text)?.let {
            val (y, m, d) = it.destructured
            return fmt(y.toInt(), m.toInt(), d.toInt())
        }
        // Day first, as in France, Cameroon and most of the world.
        Regex("""(\d{1,2})[-/.](\d{1,2})[-/.](\d{2,4})""").find(text)?.let {
            val (d, m, y) = it.destructured
            val year = y.toInt().let { v -> if (v < 100) 2000 + v else v }
            if (m.toInt() in 1..12 && d.toInt() in 1..31) return fmt(year, m.toInt(), d.toInt())
        }
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun fmt(y: Int, m: Int, d: Int) = String.format(Locale.US, "%04d-%02d-%02d", y, m, d)

    private fun vendor(lines: List<String>): String =
        lines.take(6).firstOrNull { l ->
            l.count { it.isLetter() } >= 3 && !totalWords.containsMatchIn(l) && !amountRx.containsMatchIn(l)
        }?.take(40).orEmpty()
}

/** Expense list kept as a small JSON file; exported as CSV. */
object ExpenseStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "expenses.json")

    fun list(ctx: Context): List<Expense> = try {
        val arr = JSONArray(file(ctx).takeIf { it.exists() }?.readText() ?: "[]")
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Expense(o.getLong("id"), o.getString("vendor"), o.getString("date"), o.getDouble("amount"), o.optString("scanId"))
        }.sortedByDescending { it.date }
    } catch (e: Exception) {
        emptyList()
    }

    private fun write(ctx: Context, items: List<Expense>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(JSONObject().put("id", it.id).put("vendor", it.vendor).put("date", it.date)
                .put("amount", it.amount).put("scanId", it.scanId))
        }
        val tmp = File(ctx.filesDir, "expenses.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file(ctx))
    }

    fun add(ctx: Context, e: Expense) = write(ctx, list(ctx) + e)

    fun delete(ctx: Context, id: Long) = write(ctx, list(ctx).filterNot { it.id == id })

    /** Adds entries from a backup, skipping ones already here. */
    fun merge(ctx: Context, incoming: List<Expense>) {
        val have = list(ctx)
        val ids = have.map { it.id }.toSet()
        write(ctx, have + incoming.filterNot { it.id in ids })
    }

    fun parse(json: String): List<Expense> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Expense(o.getLong("id"), o.getString("vendor"), o.getString("date"), o.getDouble("amount"), o.optString("scanId"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    fun csv(items: List<Expense>): String {
        val sb = StringBuilder("\uFEFFDate,Vendor,Total\r\n")
        items.sortedBy { it.date }.forEach {
            sb.append(Csv.cell(it.date)).append(',').append(Csv.cell(it.vendor)).append(',')
                .append(String.format(Locale.US, "%.2f", it.amount)).append("\r\n")
        }
        return sb.toString()
    }
}

object Csv {
    fun cell(v: String): String =
        if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
}

/**
 * Experimental: rebuilds a table from OCR line boxes. Lines sharing a baseline become a row;
 * left edges that line up across rows become columns.
 */
object TableReader {
    fun toCsv(pages: List<PageOcr>): String? {
        val sb = StringBuilder("\uFEFF")
        var rowsOut = 0
        for (page in pages) {
            val lines = page.lines.filter { it.text.isNotBlank() && it.b > it.t }
            if (lines.size < 4) continue
            val h = lines.map { it.b - it.t }.sorted()[lines.size / 2].toFloat()

            // Rows: group by vertical centre.
            val rows = mutableListOf<MutableList<OcrLine>>()
            for (l in lines.sortedBy { (it.t + it.b) / 2 }) {
                val c = (l.t + l.b) / 2f
                val row = rows.lastOrNull()
                if (row != null && kotlin.math.abs(c - row.map { (it.t + it.b) / 2f }.average()) < h * 0.6f) row.add(l)
                else rows.add(mutableListOf(l))
            }
            val multi = rows.filter { it.size >= 2 }
            if (multi.size < 2) continue

            // Columns: cluster the left edges of cells in multi-cell rows.
            val anchors = mutableListOf<Float>()
            multi.flatten().map { it.l.toFloat() }.sorted().forEach { x ->
                if (anchors.isEmpty() || x - anchors.last() > h * 1.5f) anchors.add(x)
            }
            for (row in rows) {
                val cells = Array(anchors.size) { "" }
                row.sortedBy { it.l }.forEach { l ->
                    val col = anchors.indexOfLast { it <= l.l + h }.coerceAtLeast(0)
                    cells[col] = (cells[col] + " " + l.text).trim()
                }
                sb.append(cells.joinToString(",") { Csv.cell(it) }).append("\r\n")
                rowsOut++
            }
            sb.append("\r\n")
        }
        return if (rowsOut >= 2) sb.toString() else null
    }
}
