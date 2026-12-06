package com.scanx.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.File
import java.util.Calendar

/** Finds links, emails, phone numbers, addresses and dates in recognized text. Pure text work. */
object Detect {
    enum class Kind { LINK, EMAIL, PHONE, ADDRESS, DATE }

    /** [time] is the date in millis for DATE items, with [hasTime] when a clock time followed it. */
    data class Item(val kind: Kind, val text: String, val start: Int, val end: Int, val time: Long = 0, val hasTime: Boolean = false)

    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val LINK = Regex(
        "(?i)\\b(?:https?://|www\\.)[^\\s<>\"]+|\\b[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.(?:com|org|net|edu|gov|io|cn|fr|cm|co|uk|de|be|ca|info|app|dev)(?:/[^\\s<>\"]*)?\\b"
    )
    private val PHONE = Regex("(?<![\\w+])(?:\\+\\d{1,3}[\\s.-]?)?(?:\\(\\d{1,4}\\)[\\s.-]?)?\\d{2,4}(?:[\\s.-]?\\d{2,4}){2,4}(?![\\w])")
    private val STREET = Regex(
        "(?i)(\\b\\d{1,5}[,]?\\s+[\\p{L} .'-]{2,40}\\b(street|st|avenue|ave|road|rd|boulevard|blvd|lane|ln|drive|dr|way|place|pl|rue|bd|chemin|allée|allee|quai|impasse)\\b)" +
            "|(\\b(rue|avenue|boulevard|chemin|place|allée|quai)\\s+[\\p{L} .'-]{2,40})" +
            "|(\\bB\\.?P\\.?\\s*\\d{2,6}\\b)|([\\p{IsHan}\\d]{2,}(路|街|道)[\\p{IsHan}\\d]*号)"
    )

    private val months = mapOf(
        "january" to 1, "jan" to 1, "janvier" to 1, "janv" to 1,
        "february" to 2, "feb" to 2, "février" to 2, "fevrier" to 2, "févr" to 2, "fevr" to 2,
        "march" to 3, "mar" to 3, "mars" to 3,
        "april" to 4, "apr" to 4, "avril" to 4, "avr" to 4,
        "may" to 5, "mai" to 5,
        "june" to 6, "jun" to 6, "juin" to 6,
        "july" to 7, "jul" to 7, "juillet" to 7, "juil" to 7,
        "august" to 8, "aug" to 8, "août" to 8, "aout" to 8,
        "september" to 9, "sep" to 9, "sept" to 9, "septembre" to 9,
        "october" to 10, "oct" to 10, "octobre" to 10,
        "november" to 11, "nov" to 11, "novembre" to 11,
        "december" to 12, "dec" to 12, "décembre" to 12, "decembre" to 12, "déc" to 12
    )
    private val monthAlt = months.keys.sortedByDescending { it.length }.joinToString("|")
    private val YMD = Regex("\\b(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})\\b")
    private val DMY = Regex("\\b(\\d{1,2})[/.-](\\d{1,2})[/.-](\\d{4}|\\d{2})\\b")
    private val D_MON_Y = Regex("(?i)\\b(\\d{1,2})(?:st|nd|rd|th|er)?\\s+($monthAlt)\\.?,?\\s+(\\d{4})\\b")
    private val MON_D_Y = Regex("(?i)\\b($monthAlt)\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?,?\\s+(\\d{4})\\b")
    private val ZH = Regex("(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]?")
    private val TIME_AFTER = Regex("^[^\\d\\n]{0,12}(\\d{1,2})\\s*[:h]\\s*(\\d{2})")

    private fun dateMillis(y: Int, m: Int, d: Int): Long? {
        val year = if (y < 100) 2000 + y else y
        if (year !in 1900..2100 || m !in 1..12 || d !in 1..31) return null
        return try {
            Calendar.getInstance().apply {
                isLenient = false
                clear()
                set(year, m - 1, d, 9, 0)
            }.timeInMillis
        } catch (e: Exception) {
            null
        }
    }

    fun dates(text: String): List<Item> {
        val found = mutableListOf<Item>()
        fun add(r: MatchResult, millis: Long?) {
            val base: Long = millis ?: return
            if (found.any { r.range.first < it.end && it.start < r.range.last + 1 }) return
            var t = base
            var hasTime = false
            TIME_AFTER.find(text.substring(r.range.last + 1, minOf(text.length, r.range.last + 30)))?.let { tm ->
                val h = tm.groupValues[1].toInt()
                val min = tm.groupValues[2].toInt()
                if (h in 0..23 && min in 0..59) {
                    t = Calendar.getInstance().apply { timeInMillis = base; set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, min) }.timeInMillis
                    hasTime = true
                }
            }
            found += Item(Kind.DATE, r.value.trim(), r.range.first, r.range.last + 1, t, hasTime)
        }
        ZH.findAll(text).forEach { add(it, dateMillis(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt())) }
        YMD.findAll(text).forEach { add(it, dateMillis(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt())) }
        D_MON_Y.findAll(text).forEach {
            add(it, months[it.groupValues[2].lowercase()]?.let { m -> dateMillis(it.groupValues[3].toInt(), m, it.groupValues[1].toInt()) })
        }
        MON_D_Y.findAll(text).forEach {
            add(it, months[it.groupValues[1].lowercase()]?.let { m -> dateMillis(it.groupValues[3].toInt(), m, it.groupValues[2].toInt()) })
        }
        DMY.findAll(text).forEach {
            var d = it.groupValues[1].toInt()
            var m = it.groupValues[2].toInt()
            if (m > 12 && d <= 12) d = m.also { m = d } // 03/25/2026 is month first
            add(it, dateMillis(it.groupValues[3].toInt(), m, d))
        }
        return found.sortedBy { it.start }
    }

    /** Everything tappable, in reading order, without overlaps. */
    fun all(text: String): List<Item> {
        val out = mutableListOf<Item>()
        fun free(s: Int, e: Int) = out.none { s < it.end && it.start < e }
        EMAIL.findAll(text).forEach { out += Item(Kind.EMAIL, it.value, it.range.first, it.range.last + 1) }
        LINK.findAll(text).forEach {
            val v = it.value.trimEnd('.', ',', ')', ';', ':')
            if (free(it.range.first, it.range.first + v.length)) out += Item(Kind.LINK, v, it.range.first, it.range.first + v.length)
        }
        dates(text).forEach { if (free(it.start, it.end)) out += it }
        PHONE.findAll(text).forEach {
            val digits = it.value.count(Char::isDigit)
            if (digits in 7..15 && free(it.range.first, it.range.last + 1)) out += Item(Kind.PHONE, it.value.trim(), it.range.first, it.range.last + 1)
        }
        STREET.findAll(text).forEach {
            // Use the whole line the address sits on.
            val ls = text.lastIndexOf('\n', it.range.first).let { i -> if (i < 0) 0 else i + 1 }
            val le = text.indexOf('\n', it.range.last).let { i -> if (i < 0) text.length else i }
            val line = text.substring(ls, le).trim()
            if (line.length in 6..120 && free(ls, le)) out += Item(Kind.ADDRESS, line, ls, le)
        }
        return out.sortedBy { it.start }.distinctBy { it.kind to it.text }
    }

    // ---- Sensitive details for redaction ----

    private val CARD = Regex("\\b(?:\\d[ -]?){12,19}\\b")
    private val IBAN = Regex("\\b[A-Z]{2}\\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,3})?\\b")
    private val ID = Regex("\\b(?=[A-Z0-9-]*\\d{4})[A-Z0-9][A-Z0-9-]{5,}[A-Z0-9]\\b")

    /** Emails, phone numbers and ID-style numbers (cards, IBANs, passport and ID numbers). */
    fun sensitive(text: String): List<String> {
        val out = linkedSetOf<String>()
        val dateSpans = dates(text)
        fun isDate(r: IntRange) = dateSpans.any { r.first < it.end && it.start < r.last + 1 }
        EMAIL.findAll(text).forEach { out += it.value }
        IBAN.findAll(text).forEach { out += it.value.trim() }
        CARD.findAll(text).forEach { if (!isDate(it.range)) out += it.value.trim() }
        PHONE.findAll(text).forEach { if (it.value.count(Char::isDigit) in 7..15 && !isDate(it.range)) out += it.value.trim() }
        ID.findAll(text).forEach { if (it.value.count(Char::isDigit) >= 6 && !isDate(it.range)) out += it.value }
        // Drop pieces that are part of a longer find.
        return out.filter { s -> out.none { it != s && it.contains(s) } }
    }
}

/** Money amounts with their currency, and a running total. */
object Amounts {
    data class Amount(val text: String, val value: Double, val currency: String)

    private const val CUR = "(?:[$€£¥₹]|RMB|CNY|USD|EUR|GBP|XAF|FCFA|CFA|CHF|CAD|JPY|元)"
    private val WITH_CUR = Regex("(?i)($CUR)\\s?(\\d[\\d ,.']*\\d|\\d)|(\\d[\\d ,.']*\\d|\\d)\\s?($CUR)(?![A-Za-z])")
    private val DECIMAL = Regex("(?<![\\d.,])\\d{1,3}(?:[ ,.]\\d{3})*[.,]\\d{2}(?![\\d.,])")

    fun normalize(cur: String): String = when (cur.uppercase()) {
        "$", "USD" -> "$"
        "€", "EUR" -> "€"
        "£", "GBP" -> "£"
        "¥", "RMB", "CNY", "元", "JPY" -> "¥"
        "XAF", "FCFA", "CFA" -> "FCFA"
        else -> cur.uppercase()
    }

    fun find(text: String): List<Amount> {
        val out = mutableListOf<Pair<IntRange, Amount>>()
        val skip = Detect.dates(text)
        fun clash(r: IntRange) = out.any { r.first <= it.first.last && it.first.first <= r.last } ||
            skip.any { r.first < it.end && it.start < r.last + 1 }
        WITH_CUR.findAll(text).forEach { m ->
            val num = m.groupValues[2].ifEmpty { m.groupValues[3] }
            val cur = m.groupValues[1].ifEmpty { m.groupValues[4] }
            val v = ReceiptParser.toNumber(num.replace(" ", "").replace("'", "")) ?: return@forEach
            if (v > 0 && !clash(m.range)) out += m.range to Amount(m.value.trim(), v, normalize(cur))
        }
        DECIMAL.findAll(text).forEach { m ->
            val v = ReceiptParser.toNumber(m.value.replace(" ", "")) ?: return@forEach
            if (v > 0 && !clash(m.range)) out += m.range to Amount(m.value, v, "")
        }
        return out.sortedBy { it.first.first }.map { it.second }
    }

    /** The currency seen most often, or "" when none is written. */
    fun mainCurrency(list: List<Amount>) =
        list.map { it.currency }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()

    fun format(value: Double, currency: String): String {
        val n = java.text.NumberFormat.getNumberInstance().apply {
            minimumFractionDigits = if (currency == "FCFA" && value % 1.0 == 0.0) 0 else 2
            maximumFractionDigits = 2
        }.format(value)
        return when (currency) {
            "" -> n
            "$", "£", "¥" -> "$currency$n"
            else -> "$n $currency"
        }
    }
}

/** Line-by-line differences between two texts (longest common subsequence). */
object Diff {
    data class Line(val op: Char, val text: String) // ' ' same, '-' only in the older, '+' only in the newer

    fun lines(oldText: String, newText: String): List<Line> {
        fun split(s: String) = s.lines().map { it.trim().replace(Regex("\\s+"), " ") }.filter { it.isNotEmpty() }
        val a = split(oldText)
        val b = split(newText)
        if (a.size.toLong() * b.size > 4_000_000L) return a.map { Line('-', it) } + b.map { Line('+', it) }
        val dp = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
        val out = mutableListOf<Line>()
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] == b[j] -> { out += Line(' ', a[i]); i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> out += Line('-', a[i++])
                else -> out += Line('+', b[j++])
            }
        }
        while (i < a.size) out += Line('-', a[i++])
        while (j < b.size) out += Line('+', b[j++])
        return out
    }
}

/** Builds a copy of a scan with chosen text blacked out on the page images and removed from the text layer. */
object Redactor {
    fun redact(ctx: Context, scan: Scan, secrets: List<String>): File {
        val work = File(ctx.cacheDir, "redact").apply { deleteRecursively(); mkdirs() }
        val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
        val pages = scan.pages.mapIndexed { i, jpg ->
            val ocr = Ocr.forPage(jpg)
            val bmp = Ocr.loadBitmap(jpg, mutable = true) ?: throw IllegalStateException("Unreadable page")
            val canvas = Canvas(bmp)
            val sx = bmp.width.toFloat() / ocr.w
            val sy = bmp.height.toFloat() / ocr.h
            val lines = ocr.lines.map { line ->
                var text = line.text
                val len = line.text.length.coerceAtLeast(1)
                for (s in secrets) {
                    var at = line.text.indexOf(s)
                    while (at >= 0) {
                        val w = (line.r - line.l).toFloat()
                        val pad = (line.b - line.t) * 0.12f
                        canvas.drawRect(
                            RectF(
                                (line.l + w * at / len - pad) * sx, (line.t - pad) * sy,
                                (line.l + w * (at + s.length) / len + pad) * sx, (line.b + pad) * sy
                            ), paint
                        )
                        at = line.text.indexOf(s, at + s.length)
                    }
                    text = text.replace(s, "*".repeat(s.length))
                }
                line.copy(text = text)
            }
            val out = File(work, "page_${i + 1}.jpg")
            out.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
            bmp.recycle()
            out to PageOcr(ocr.w, ocr.h, redactText(ocr.text, secrets), lines)
        }
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val pdf = File(dir, "${Exporter.safeName(scan.title)}_redacted.pdf")
        PdfWriter.write(ctx, pages, PdfSize.ORIGINAL, pdf)
        work.deleteRecursively()
        return pdf
    }

    fun redactText(text: String, secrets: List<String>) =
        secrets.fold(text) { t, s -> t.replace(s, "█".repeat(s.length)) }
}
