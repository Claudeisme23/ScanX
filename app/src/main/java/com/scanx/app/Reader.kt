package com.scanx.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.StringReader
import java.util.zip.ZipFile

enum class ReadKind { PDF, WORD, EXCEL, POWERPOINT, TEXT, CSV, OLD_OFFICE, UNKNOWN }

data class RecentFile(val uri: String, val name: String, val kind: ReadKind, val opened: Long, val page: Int)

/** The reader's recent files and the conversion of Office files to a readable page. */
object Reader {
    private const val PREFS = "reader"
    private const val KEY = "recent"
    private const val MAX_RECENT = 30

    // ---- Recent files ----

    fun recent(ctx: Context): List<RecentFile> = try {
        val arr = JSONArray(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            RecentFile(o.getString("uri"), o.optString("name"),
                runCatching { ReadKind.valueOf(o.optString("kind")) }.getOrDefault(ReadKind.UNKNOWN),
                o.optLong("opened"), o.optInt("page"))
        }
    } catch (_: Exception) { emptyList() }

    fun remember(ctx: Context, f: RecentFile) {
        val list = listOf(f) + recent(ctx).filter { it.uri != f.uri }
        save(ctx, list.take(MAX_RECENT))
    }

    fun forget(ctx: Context, uri: String) = save(ctx, recent(ctx).filter { it.uri != uri })

    fun lastPage(ctx: Context, uri: String) = recent(ctx).firstOrNull { it.uri == uri }?.page ?: 0

    fun savePage(ctx: Context, uri: String, page: Int) {
        val list = recent(ctx).map { if (it.uri == uri) it.copy(page = page) else it }
        save(ctx, list)
    }

    private fun save(ctx: Context, list: List<RecentFile>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("uri", it.uri).put("name", it.name).put("kind", it.kind.name)
                .put("opened", it.opened).put("page", it.page))
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    // ---- What a file is ----

    fun displayName(ctx: Context, uri: Uri): String = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) { null } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Document"

    fun kindOf(ctx: Context, uri: Uri, name: String): ReadKind {
        val mime = try { ctx.contentResolver.getType(uri) } catch (_: Exception) { null }.orEmpty()
        return kindFromName(name, mime) ?: sniff(ctx, uri)
    }

    /** The kind from the file name and mime type alone; null when they don't tell. Pure, unit tested. */
    fun kindFromName(name: String, mime: String): ReadKind? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            ext == "pdf" || mime == "application/pdf" -> ReadKind.PDF
            ext in setOf("docx", "docm", "dotx") || mime.contains("wordprocessingml") -> ReadKind.WORD
            ext in setOf("xlsx", "xlsm", "xltx") || mime.contains("spreadsheetml") -> ReadKind.EXCEL
            ext in setOf("pptx", "pptm", "ppsx", "potx") || mime.contains("presentationml") -> ReadKind.POWERPOINT
            ext in setOf("doc", "xls", "ppt", "pps") || mime == "application/msword" ||
                mime == "application/vnd.ms-excel" || mime == "application/vnd.ms-powerpoint" -> ReadKind.OLD_OFFICE
            ext == "csv" || mime == "text/csv" || mime == "text/comma-separated-values" -> ReadKind.CSV
            ext in setOf("txt", "md", "log", "json", "xml") || mime.startsWith("text/") -> ReadKind.TEXT
            else -> null
        }
    }

    /** Looks inside a file with no useful name or type. */
    private fun sniff(ctx: Context, uri: Uri): ReadKind = try {
        val head = ctx.contentResolver.openInputStream(uri)?.use { s -> ByteArray(4).also { s.read(it) } } ?: ByteArray(0)
        when {
            head.size >= 4 && head[0] == '%'.code.toByte() && head[1] == 'P'.code.toByte() && head[2] == 'D'.code.toByte() -> ReadKind.PDF
            head.size >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() -> ReadKind.UNKNOWN // zip: decided after copying
            else -> ReadKind.UNKNOWN
        }
    } catch (_: Exception) { ReadKind.UNKNOWN }

    /** For a zip with no telling name: is it Word, Excel or PowerPoint? */
    fun kindOfZip(file: File): ReadKind = try {
        ZipFile(file).use { z ->
            when {
                z.getEntry("word/document.xml") != null -> ReadKind.WORD
                z.getEntry("xl/workbook.xml") != null -> ReadKind.EXCEL
                z.getEntry("ppt/presentation.xml") != null -> ReadKind.POWERPOINT
                else -> ReadKind.UNKNOWN
            }
        }
    } catch (_: Exception) { ReadKind.UNKNOWN }

    /** Copies the file into the cache so it can be opened as a zip or seekable file. */
    fun copyToCache(ctx: Context, uri: Uri, name: String): File {
        val dir = File(ctx.cacheDir, "reader").apply { mkdirs() }
        dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 6 * 3600_000L) it.delete() }
        val out = File(dir, "open_" + name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(80))
        ctx.contentResolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } }
            ?: throw java.io.FileNotFoundException()
        return out
    }

    // ---- Office files to HTML ----

    class Html(val body: String, val sections: List<Pair<String, String>>) // sections: anchor id to label

    private const val IMAGE_BUDGET = 24 * 1024 * 1024

    private class Ctx(val zip: ZipFile) {
        var imageBytes = 0
        fun text(path: String): String? = zip.getEntry(path)?.let { e -> zip.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) } }

        fun rels(path: String): Map<String, String> {
            val dir = path.substringBeforeLast('/', "")
            val relPath = (if (dir.isEmpty()) "" else "$dir/") + "_rels/" + path.substringAfterLast('/') + ".rels"
            val xml = text(relPath) ?: return emptyMap()
            val map = HashMap<String, String>()
            parse(xml) { p ->
                if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship") {
                    val id = p.getAttributeValue(null, "Id"); val target = p.getAttributeValue(null, "Target")
                    val mode = p.getAttributeValue(null, "TargetMode")
                    if (id != null && target != null && mode != "External") map[id] = resolve(dir, target)
                }
            }
            return map
        }

        fun imageTag(path: String?): String {
            if (path == null) return ""
            val e = zip.getEntry(path) ?: return ""
            val ext = path.substringAfterLast('.').lowercase()
            val mime = when (ext) { "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "bmp" -> "image/bmp"; "webp" -> "image/webp"; else -> return "" }
            if (e.size > 6 * 1024 * 1024 || imageBytes + e.size > IMAGE_BUDGET) return ""
            val bytes = zip.getInputStream(e).use { it.readBytes() }
            imageBytes += bytes.size
            return "<img src=\"data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP) + "\">"
        }
    }

    private fun resolve(dir: String, target: String): String {
        if (target.startsWith("/")) return target.removePrefix("/")
        val parts = (if (dir.isEmpty()) emptyList() else dir.split('/')).toMutableList()
        target.split('/').forEach { seg ->
            when (seg) { ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1); ".", "" -> {}; else -> parts.add(seg) }
        }
        return parts.joinToString("/")
    }

    private fun parser(xml: String): XmlPullParser =
        XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser().apply { setInput(StringReader(xml)) }

    private inline fun parse(xml: String, each: (XmlPullParser) -> Unit) {
        val p = parser(xml)
        while (p.next() != XmlPullParser.END_DOCUMENT) each(p)
    }

    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun convert(file: File, kind: ReadKind): Html = ZipFile(file).use { zip ->
        val c = Ctx(zip)
        when (kind) {
            ReadKind.WORD -> word(c)
            ReadKind.EXCEL -> excel(c)
            ReadKind.POWERPOINT -> slides(c)
            else -> Html("", emptyList())
        }
    }

    // Word: paragraphs, headings, bold/italic/underline, lists, tables, pictures.
    private fun word(c: Ctx): Html {
        val path = "word/document.xml"
        val xml = c.text(path) ?: return Html("<p></p>", emptyList())
        val rels = c.rels(path)
        val out = StringBuilder()
        val p = parser(xml)
        var para = StringBuilder()
        var style = ""; var list = false
        var b = false; var i = false; var u = false; var inRun = false; var inRPr = false
        var inT = false
        val cellStack = ArrayList<StringBuilder>() // table output targets
        fun target(): StringBuilder = cellStack.lastOrNull() ?: out
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "w:p" -> { para = StringBuilder(); style = ""; list = false }
                    "w:pStyle" -> style = p.getAttributeValue(null, "w:val").orEmpty()
                    "w:numPr" -> list = true
                    "w:r" -> { inRun = true; b = false; i = false; u = false }
                    "w:rPr" -> inRPr = true
                    "w:b" -> if (inRPr) b = p.getAttributeValue(null, "w:val").let { it == null || it == "1" || it == "true" }
                    "w:i" -> if (inRPr) i = p.getAttributeValue(null, "w:val").let { it == null || it == "1" || it == "true" }
                    "w:u" -> if (inRPr) u = p.getAttributeValue(null, "w:val").let { it != null && it != "none" }
                    "w:t" -> inT = true
                    "w:tab" -> if (inRun) para.append("&emsp;")
                    "w:br", "w:cr" -> para.append("<br>")
                    "a:blip" -> para.append(c.imageTag(rels[p.getAttributeValue(null, "r:embed")]))
                    "w:tbl" -> target().append("<div class=\"tw\"><table>")
                    "w:tr" -> target().append("<tr>")
                    "w:tc" -> cellStack.add(StringBuilder())
                }
                XmlPullParser.END_TAG -> when (p.name) {
                    "w:rPr" -> inRPr = false
                    "w:t" -> inT = false
                    "w:r" -> inRun = false
                    "w:p" -> {
                        val s = style.lowercase()
                        val inner = para.toString()
                        val tag = when {
                            s == "title" -> "h1"
                            s.startsWith("heading") || s.startsWith("titre") -> "h" + (s.filter { it.isDigit() }.toIntOrNull() ?: 2).coerceIn(1, 5).let { (it + 1).coerceAtMost(6) }
                            s == "subtitle" -> "h3"
                            else -> "p"
                        }
                        target().append(if (list && tag == "p") "<p class=\"li\">&bull;&nbsp; $inner</p>" else if (inner.isBlank() && tag == "p") "<p class=\"gap\"></p>" else "<$tag>$inner</$tag>")
                    }
                    "w:tc" -> { val cell = cellStack.removeAt(cellStack.size - 1); target().append("<td>").append(cell).append("</td>") }
                    "w:tr" -> target().append("</tr>")
                    "w:tbl" -> target().append("</table></div>")
                }
                XmlPullParser.TEXT -> if (inT) {
                    var t = esc(p.text)
                    if (b) t = "<b>$t</b>"; if (i) t = "<i>$t</i>"; if (u) t = "<u>$t</u>"
                    para.append(t)
                }
            }
        }
        return Html(out.toString(), emptyList())
    }

    // Excel: every sheet as a table, with dates shown as dates.
    private fun excel(c: Ctx): Html {
        val wbPath = "xl/workbook.xml"
        val wb = c.text(wbPath) ?: return Html("", emptyList())
        val wbRels = c.rels(wbPath)
        val sheets = ArrayList<Pair<String, String>>()
        parse(wb) { p ->
            if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet") {
                val state = p.getAttributeValue(null, "state")
                val target = wbRels[p.getAttributeValue(null, "r:id")]
                if (target != null && state != "hidden" && state != "veryHidden") sheets.add(p.getAttributeValue(null, "name").orEmpty() to target)
            }
        }
        val shared = ArrayList<String>()
        c.text("xl/sharedStrings.xml")?.let { xml ->
            var cur: StringBuilder? = null; var inT = false; var inRPh = false
            parse(xml) { p ->
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) { "si" -> cur = StringBuilder(); "t" -> inT = true; "rPh" -> inRPh = true }
                    XmlPullParser.END_TAG -> when (p.name) { "si" -> { shared.add(cur.toString()); cur = null }; "t" -> inT = false; "rPh" -> inRPh = false }
                    XmlPullParser.TEXT -> if (inT && !inRPh) cur?.append(p.text)
                }
            }
        }
        val dateStyles = dateStyles(c.text("xl/styles.xml"))
        val out = StringBuilder()
        val sections = ArrayList<Pair<String, String>>()
        sheets.forEachIndexed { si, (name, path) ->
            val xml = c.text(path) ?: return@forEachIndexed
            val anchor = "s$si"
            sections.add(anchor to name)
            out.append("<h2 id=\"$anchor\">").append(esc(name)).append("</h2>")
            val rows = sortedMapOf<Int, MutableMap<Int, String>>()
            var maxCol = 0
            var ref = ""; var type = ""; var styleIdx = -1; var value = StringBuilder(); var inV = false; var inIsT = false
            var rowCount = 0
            val p = parser(xml)
            loop@ while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "row" -> if (++rowCount > 3000) break@loop
                        "c" -> { ref = p.getAttributeValue(null, "r").orEmpty(); type = p.getAttributeValue(null, "t").orEmpty()
                            styleIdx = p.getAttributeValue(null, "s")?.toIntOrNull() ?: -1; value = StringBuilder() }
                        "v" -> inV = true
                        "t" -> inIsT = true
                    }
                    XmlPullParser.END_TAG -> when (p.name) {
                        "v" -> inV = false
                        "t" -> inIsT = false
                        "c" -> {
                            val (col, row) = cellRef(ref) ?: continue@loop
                            if (col > 80) continue@loop
                            val raw = value.toString()
                            val shown = when (type) {
                                "s" -> shared.getOrNull(raw.toIntOrNull() ?: -1).orEmpty()
                                "b" -> if (raw == "1") "TRUE" else "FALSE"
                                "inlineStr", "str", "e" -> raw
                                else -> if (styleIdx in dateStyles) excelDate(raw) ?: number(raw) else number(raw)
                            }
                            if (shown.isNotEmpty()) {
                                rows.getOrPut(row) { HashMap() }[col] = shown
                                if (col > maxCol) maxCol = col
                            }
                        }
                    }
                    XmlPullParser.TEXT -> if (inV || inIsT) value.append(p.text)
                }
            }
            if (rows.isEmpty()) { out.append("<p class=\"muted\">Empty sheet</p>"); return@forEachIndexed }
            out.append("<div class=\"tw\"><table class=\"grid\"><tr><th></th>")
            for (col in 1..maxCol) out.append("<th>").append(colName(col)).append("</th>")
            out.append("</tr>")
            rows.forEach { (r, cells) ->
                out.append("<tr><th>").append(r).append("</th>")
                for (col in 1..maxCol) {
                    val v = cells[col]
                    val num = v != null && v.matches(Regex("-?[0-9.,]+%?"))
                    out.append(if (num) "<td class=\"n\">" else "<td>").append(esc(v.orEmpty())).append("</td>")
                }
                out.append("</tr>")
            }
            out.append("</table></div>")
            if (rowCount > 3000) out.append("<p class=\"muted\">Showing the first 3,000 rows.</p>")
        }
        return Html(out.toString(), if (sections.size > 1) sections else emptyList())
    }

    private fun dateStyles(xml: String?): Set<Int> {
        if (xml == null) return emptySet()
        val custom = HashMap<Int, String>()
        val xfFmt = ArrayList<Int>()
        var inXfs = false
        parse(xml) { p ->
            if (p.eventType == XmlPullParser.START_TAG) when (p.name) {
                "numFmt" -> p.getAttributeValue(null, "numFmtId")?.toIntOrNull()?.let { custom[it] = p.getAttributeValue(null, "formatCode").orEmpty() }
                "cellXfs" -> inXfs = true
                "xf" -> if (inXfs) xfFmt.add(p.getAttributeValue(null, "numFmtId")?.toIntOrNull() ?: 0)
            } else if (p.eventType == XmlPullParser.END_TAG && p.name == "cellXfs") inXfs = false
        }
        return xfFmt.indices.filter { i ->
            val id = xfFmt[i]
            id in 14..22 || id in 45..47 || custom[id]?.let { code ->
                val bare = code.replace(Regex("\"[^\"]*\"|\\[[^]]*]"), "").lowercase()
                bare.contains('y') || bare.contains('d') || (bare.contains('h') && bare.contains('m'))
            } == true
        }.toSet()
    }

    private fun excelDate(raw: String): String? {
        val d = raw.toDoubleOrNull() ?: return null
        if (d < 0 || d > 2958465) return null
        val millis = ((d - 25569.0) * 86400000.0).toLong()
        val hasTime = d % 1.0 > 1e-9
        val fmt = java.text.SimpleDateFormat(if (d < 1) "HH:mm" else if (hasTime) "yyyy-MM-dd HH:mm" else "yyyy-MM-dd", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return fmt.format(java.util.Date(millis))
    }

    private fun number(raw: String): String {
        val d = raw.toDoubleOrNull() ?: return raw
        if (d == Math.floor(d) && kotlin.math.abs(d) < 1e15) return d.toLong().toString()
        return java.math.BigDecimal(d).round(java.math.MathContext(12)).stripTrailingZeros().toPlainString()
    }

    private fun cellRef(ref: String): Pair<Int, Int>? {
        val m = Regex("([A-Z]+)([0-9]+)").matchEntire(ref) ?: return null
        var col = 0
        m.groupValues[1].forEach { col = col * 26 + (it - 'A' + 1) }
        return col to m.groupValues[2].toInt()
    }

    private fun colName(n: Int): String {
        var x = n; val sb = StringBuilder()
        while (x > 0) { val r = (x - 1) % 26; sb.insert(0, ('A' + r)); x = (x - 1) / 26 }
        return sb.toString()
    }

    // PowerPoint: each slide as a card with its title, text and pictures.
    private fun slides(c: Ctx): Html {
        val presPath = "ppt/presentation.xml"
        val pres = c.text(presPath) ?: return Html("", emptyList())
        val rels = c.rels(presPath)
        val order = ArrayList<String>()
        parse(pres) { p ->
            if (p.eventType == XmlPullParser.START_TAG && p.name == "p:sldId") rels[p.getAttributeValue(null, "r:id")]?.let { order.add(it) }
        }
        val out = StringBuilder()
        val sections = ArrayList<Pair<String, String>>()
        order.forEachIndexed { idx, path ->
            val xml = c.text(path) ?: return@forEachIndexed
            val srels = c.rels(path)
            val anchor = "s$idx"
            sections.add(anchor to "${idx + 1}")
            val body = StringBuilder()
            var title = ""
            val p = parser(xml)
            var isTitle = false; var para = StringBuilder(); var lvl = 0; var inT = false; var b = false
            var shapeText = StringBuilder()
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "p:sp" -> { isTitle = false; shapeText = StringBuilder() }
                        "p:ph" -> { val t = p.getAttributeValue(null, "type"); if (t == "title" || t == "ctrTitle") isTitle = true }
                        "a:p" -> { para = StringBuilder(); lvl = 0 }
                        "a:pPr" -> lvl = p.getAttributeValue(null, "lvl")?.toIntOrNull() ?: 0
                        "a:rPr" -> b = p.getAttributeValue(null, "b") == "1"
                        "a:t" -> inT = true
                        "a:br" -> para.append("<br>")
                        "a:blip" -> body.append(c.imageTag(srels[p.getAttributeValue(null, "r:embed")]))
                    }
                    XmlPullParser.END_TAG -> when (p.name) {
                        "a:t" -> inT = false
                        "a:r" -> b = false
                        "a:p" -> if (para.isNotBlank()) {
                            if (isTitle) shapeText.append(para).append(' ')
                            else shapeText.append("<p style=\"margin-left:${lvl * 18}px\">").append(para).append("</p>")
                        }
                        "p:sp" -> if (shapeText.isNotBlank()) {
                            if (isTitle && title.isEmpty()) title = shapeText.toString().trim() else body.append(shapeText)
                        }
                    }
                    XmlPullParser.TEXT -> if (inT) para.append(if (b) "<b>${esc(p.text)}</b>" else esc(p.text))
                }
            }
            out.append("<section class=\"slide\" id=\"$anchor\"><div class=\"num\">${idx + 1}</div>")
            if (title.isNotEmpty()) out.append("<h2>").append(title).append("</h2>")
            out.append(body).append("</section>")
        }
        return Html(out.toString(), emptyList())
    }

    // Plain text and CSV.
    fun textHtml(text: String): String = "<pre>" + esc(text) + "</pre>"

    fun csvHtml(text: String): String {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>(); val cell = StringBuilder(); var quoted = false; var i = 0
        val sep = if (text.lineSequence().firstOrNull()?.count { it == ';' } ?: 0 > (text.lineSequence().firstOrNull()?.count { it == ',' } ?: 0)) ';' else ','
        while (i < text.length && rows.size < 5000) {
            val ch = text[i]
            when {
                quoted && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { cell.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                !quoted && ch == sep -> { row.add(cell.toString()); cell.clear() }
                !quoted && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row.add(cell.toString()); cell.clear(); rows.add(row); row = ArrayList()
                }
                else -> cell.append(ch)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        val sb = StringBuilder("<div class=\"tw\"><table class=\"grid\">")
        rows.forEachIndexed { r, cells ->
            sb.append("<tr>")
            cells.forEach { v -> sb.append(if (r == 0) "<th>" else "<td>").append(esc(v)).append(if (r == 0) "</th>" else "</td>") }
            sb.append("</tr>")
        }
        return sb.append("</table></div>").toString()
    }

    /** Wraps converted content in a page styled for the app's light or dark look. */
    fun page(body: String, sections: List<Pair<String, String>>, dark: Boolean): String {
        val bg = if (dark) "#16161A" else "#F5F5F7"
        val ink = if (dark) "#EDEDF0" else "#16161A"
        val muted = if (dark) "#9A9AA5" else "#6B6B75"
        val card = if (dark) "#212126" else "#FFFFFF"
        val line = if (dark) "#33333A" else "#E3E3E8"
        val nav = if (sections.isEmpty()) "" else
            "<nav>" + sections.joinToString("") { (id, label) -> "<a href=\"#$id\">${esc(label)}</a>" } + "</nav>"
        return """<!DOCTYPE html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=6">
<style>
html,body{margin:0;background:$bg;color:$ink;font:16px/1.6 sans-serif;-webkit-text-size-adjust:100%}
main{padding:16px 18px 64px;max-width:900px;margin:0 auto;word-wrap:break-word}
h1,h2,h3,h4,h5,h6{line-height:1.3;margin:1.2em 0 .5em}
h1{font-size:1.6em}h2{font-size:1.3em}h3{font-size:1.12em}
p{margin:.4em 0}p.gap{height:.4em}p.li{padding-left:.6em}
img{max-width:100%;height:auto;border-radius:6px;margin:8px 0;display:block}
.tw{overflow-x:auto;margin:10px 0;-webkit-overflow-scrolling:touch}
table{border-collapse:collapse;font-size:14px;background:$card}
td,th{border:1px solid $line;padding:6px 8px;vertical-align:top;text-align:left}
table.grid th{background:$line;color:$muted;font-weight:500;position:sticky;left:0}
table.grid td{white-space:nowrap;max-width:420px;overflow:hidden;text-overflow:ellipsis}
td.n{text-align:right;font-variant-numeric:tabular-nums}
.slide{background:$card;border:1px solid $line;border-radius:14px;padding:18px;margin:0 0 16px;position:relative}
.slide .num{position:absolute;top:10px;right:14px;color:$muted;font-size:13px}
.slide h2{margin-top:0}
nav{position:sticky;top:0;background:$bg;padding:8px 0;display:flex;gap:8px;overflow-x:auto;z-index:2}
nav a{flex:none;color:$ink;background:$card;border:1px solid $line;border-radius:10px;padding:6px 12px;text-decoration:none;font-size:14px}
pre{white-space:pre-wrap;font:14px/1.55 monospace;margin:0}
.muted{color:$muted}
</style></head><body><main>$nav$body</main></body></html>"""
    }
}
