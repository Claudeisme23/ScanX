package com.scanx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Document formats ScanX can open and save. Legacy .doc and .xls are not supported. */
enum class DocKind(val mime: String, val ext: String) {
    PDF("application/pdf", "pdf"),
    HTML("text/html", "html"),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
    IMAGE("image/*", "jpg");

    companion object {
        /** Mime types offered in the Open file picker and accepted from other apps. */
        val openable get() = entries.map { it.mime }.toTypedArray()
    }
}

/** Reading and writing documents. Everything here blocks: call it off the main thread. */
object Formats {
    /** Large files are refused rather than read into memory whole. */
    private const val MAX_TEXT_BYTES = 8L * 1024 * 1024
    const val MAX_RENDER_PAGES = 40

    fun displayName(ctx: Context, uri: Uri): String = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty()
    } catch (_: Exception) { uri.lastPathSegment.orEmpty() }

    /** By the mime type the provider reports, then the file name, then the first bytes. */
    fun detect(ctx: Context, uri: Uri): DocKind? {
        val type = try { ctx.contentResolver.getType(uri) } catch (_: Exception) { null }.orEmpty()
        DocKind.entries.firstOrNull { it != DocKind.IMAGE && it.mime == type }?.let { return it }
        if (type.startsWith("image/")) return DocKind.IMAGE
        val ext = displayName(ctx, uri).substringAfterLast('.', "").lowercase()
        when (ext) {
            "pdf" -> return DocKind.PDF
            "html", "htm", "xhtml" -> return DocKind.HTML
            "docx" -> return DocKind.DOCX
            "xlsx" -> return DocKind.XLSX
            "jpg", "jpeg", "png", "webp", "heic", "heif" -> return DocKind.IMAGE
        }
        val head = try {
            ctx.contentResolver.openInputStream(uri)?.use { s -> ByteArray(512).let { b -> b.copyOf(s.read(b).coerceAtLeast(0)) } }
        } catch (_: Exception) { null } ?: return null
        val start = String(head, Charsets.ISO_8859_1).trimStart().lowercase()
        return when {
            start.startsWith("%pdf") -> DocKind.PDF
            start.startsWith("<!doctype html") || start.startsWith("<html") -> DocKind.HTML
            start.startsWith("pk") -> zipKind(ctx, uri)
            else -> null
        }
    }

    /** Text of a text-based document, or null when the kind has no text to read directly. */
    fun readText(ctx: Context, uri: Uri, kind: DocKind): String? {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw IllegalStateException("No stream")
        return input.use { s ->
            when (kind) {
                DocKind.HTML -> readHtml(String(readCapped(s), Charsets.UTF_8))
                DocKind.DOCX -> readDocx(s)
                DocKind.XLSX -> readXlsx(s)
                else -> null
            }
        }
    }

    fun readCapped(s: InputStream, max: Long = MAX_TEXT_BYTES): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IllegalStateException("Too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // ---- PDF text ----

    /** A page's real text, and its lines with boxes in PDF points from the top-left of the page. */
    class PdfPageText(val text: String, val w: Float, val h: Float, val lines: List<OcrLine>) {
        /** As OCR for a page image [imgW] x [imgH], so rebuilt PDFs keep a selectable text layer. */
        fun toOcr(imgW: Int, imgH: Int): PageOcr {
            val sx = if (w > 0f) imgW / w else 1f
            val sy = if (h > 0f) imgH / h else 1f
            return PageOcr(imgW, imgH, text, lines.map {
                OcrLine(it.text, (it.l * sx).toInt(), (it.t * sy).toInt(), (it.r * sx).toInt(), (it.b * sy).toInt())
            })
        }
    }

    /** Collects each written line of a page with the box around its glyphs. */
    private class LineStripper : com.tom_roush.pdfbox.text.PDFTextStripper() {
        val lines = mutableListOf<OcrLine>()
        override fun writeString(text: String, positions: MutableList<com.tom_roush.pdfbox.text.TextPosition>) {
            super.writeString(text, positions)
            if (text.isBlank() || positions.isEmpty()) return
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = 0f; var b = 0f
            for (p in positions) {
                val h = p.heightDir.takeIf { it > 0f } ?: p.fontSizeInPt
                l = minOf(l, p.xDirAdj); r = maxOf(r, p.xDirAdj + p.widthDirAdj)
                t = minOf(t, p.yDirAdj - h); b = maxOf(b, p.yDirAdj + h * 0.2f)
            }
            if (r > l && b > t) lines.add(OcrLine(text.trim(), l.toInt(), t.toInt(), r.toInt().coerceAtLeast(l.toInt() + 1), b.toInt().coerceAtLeast(t.toInt() + 1)))
        }
    }

    /**
     * The real text of each page, when the PDF has some (made by a word processor, or already
     * searchable). Null when it is image-only, locked or damaged, so the caller falls back to OCR.
     */
    fun pdfPageTexts(ctx: Context, pdf: File): List<PdfPageText>? = try {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext)
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(pdf).use { doc ->
            val pages = (1..doc.numberOfPages).map { n ->
                val stripper = LineStripper().apply { sortByPosition = true; startPage = n; endPage = n }
                val text = stripper.getText(doc).lines().joinToString("\n") { it.trimEnd() }.trim()
                val box = doc.getPage(n - 1).cropBox
                val rotated = (doc.getPage(n - 1).rotation % 180) != 0
                val w = if (rotated) box.height else box.width
                val h = if (rotated) box.width else box.height
                PdfPageText(text, w, h, stripper.lines)
            }
            val chars = pages.sumOf { p -> p.text.count { it.isLetterOrDigit() } }
            // A few stray characters per page (page numbers, a stamp) still means "scanned".
            if (pages.isEmpty() || chars < 20 || chars < pages.size * 10) null else pages
        }
    } catch (_: Throwable) { null }

    // ---- Zip containers (docx, xlsx) ----

    /** Office files are zips; tell them apart by the part inside. */
    private fun zipKind(ctx: Context, uri: Uri): DocKind? = try {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val names = unzip(s) { false }.keys
            when {
                names.any { it == "word/document.xml" } -> DocKind.DOCX
                names.any { it == "xl/workbook.xml" } -> DocKind.XLSX
                else -> null
            }
        }
    } catch (_: Exception) { null }

    /**
     * Reads the zip's entries, keeping the bytes only of those [want] accepts (others are listed with
     * empty contents). Each kept entry and the whole archive are size-capped against zip bombs.
     */
    fun unzip(s: InputStream, want: (String) -> Boolean): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        var total = 0L
        java.util.zip.ZipInputStream(s.buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (!e.isDirectory) {
                    if (want(e.name)) {
                        val bytes = readCapped(zip, MAX_TEXT_BYTES * 4)
                        total += bytes.size
                        if (total > MAX_TEXT_BYTES * 8) throw IllegalStateException("Too large")
                        out[e.name] = bytes
                    } else out[e.name] = ByteArray(0)
                }
                if (out.size > 5000) throw IllegalStateException("Too many entries")
            }
        }
        return out
    }

    private fun xmlParser(bytes: ByteArray): org.xmlpull.v1.XmlPullParser =
        android.util.Xml.newPullParser().apply {
            setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(java.io.ByteArrayInputStream(bytes), "UTF-8")
        }

    // ---- Word (.docx) ----

    /** The text of word/document.xml: w:t runs, a new line per w:p paragraph. Images and styling are ignored. */
    fun readDocx(s: InputStream): String {
        val doc = unzip(s) { it == "word/document.xml" }["word/document.xml"]
        if (doc == null || doc.isEmpty()) throw IllegalStateException("Not a Word document")
        val p = xmlParser(doc)
        val sb = StringBuilder()
        var inText = false
        var ev = p.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (ev) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> when (p.name) {
                    "w:t" -> inText = true
                    "w:tab" -> sb.append('\t')
                    "w:br", "w:cr" -> sb.append('\n')
                }
                org.xmlpull.v1.XmlPullParser.END_TAG -> when (p.name) {
                    "w:t" -> inText = false
                    "w:p" -> sb.append('\n')
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> if (inText) sb.append(p.text)
            }
            ev = p.next()
        }
        return sb.toString().trimEnd()
    }

    // ---- Excel (.xlsx) ----

    private const val MAX_ROWS = 5000
    private const val MAX_COLS = 200

    /**
     * The first sheet as text: one line per row, cells separated by tabs. Cells with t="s" point
     * into xl/sharedStrings.xml; inline and plain values are read as they are.
     */
    fun readXlsx(s: InputStream): String {
        val parts = unzip(s) { it.startsWith("xl/") && it.endsWith(".xml") || it == "xl/_rels/workbook.xml.rels" }
        val shared = parts["xl/sharedStrings.xml"]?.takeIf { it.isNotEmpty() }?.let { sharedStrings(it) }.orEmpty()
        val sheetPath = firstSheetPath(parts)
        val sheet = parts[sheetPath]?.takeIf { it.isNotEmpty() } ?: throw IllegalStateException("No sheet")

        val rows = sortedMapOf<Int, MutableMap<Int, String>>()
        val p = xmlParser(sheet)
        var rowIndex = 0
        var col = 0
        var type = ""
        var value = StringBuilder()
        var inValue = false
        var ev = p.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (ev) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> when (p.name) {
                    "row" -> rowIndex = p.getAttributeValue(null, "r")?.toIntOrNull() ?: (rowIndex + 1)
                    "c" -> {
                        val ref = p.getAttributeValue(null, "r").orEmpty()
                        col = if (ref.isNotEmpty()) columnIndex(ref) else col + 1
                        type = p.getAttributeValue(null, "t").orEmpty()
                        value = StringBuilder()
                    }
                    "v", "t" -> inValue = true
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> if (inValue) value.append(p.text)
                org.xmlpull.v1.XmlPullParser.END_TAG -> when (p.name) {
                    "v", "t" -> inValue = false
                    "c" -> {
                        val raw = value.toString()
                        val text = when (type) {
                            "s" -> raw.trim().toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                            "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
                            else -> raw
                        }
                        if (text.isNotEmpty() && rowIndex <= MAX_ROWS && col <= MAX_COLS)
                            rows.getOrPut(rowIndex) { mutableMapOf() }[col] = text.replace('\t', ' ').replace('\n', ' ')
                    }
                }
            }
            ev = p.next()
        }
        return rows.values.joinToString("\n") { cells ->
            val last = cells.keys.maxOrNull() ?: 0
            (1..last).joinToString("\t") { cells[it].orEmpty() }.trimEnd()
        }.trim()
    }

    private fun sharedStrings(bytes: ByteArray): List<String> {
        val out = mutableListOf<String>()
        val p = xmlParser(bytes)
        var cur: StringBuilder? = null
        var inT = false
        var inPhonetic = false
        var ev = p.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (ev) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> when (p.name) {
                    "si" -> cur = StringBuilder()
                    "rPh" -> inPhonetic = true
                    "t" -> inT = true
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> if (inT && !inPhonetic) cur?.append(p.text)
                org.xmlpull.v1.XmlPullParser.END_TAG -> when (p.name) {
                    "t" -> inT = false
                    "rPh" -> inPhonetic = false
                    "si" -> { out.add(cur?.toString().orEmpty()); cur = null }
                }
            }
            ev = p.next()
        }
        return out
    }

    /** The first sheet listed in the workbook, through its relationship; sheet1.xml when that fails. */
    private fun firstSheetPath(parts: Map<String, ByteArray>): String {
        try {
            val wb = parts["xl/workbook.xml"]?.takeIf { it.isNotEmpty() } ?: throw IllegalStateException()
            var rid: String? = null
            val p = xmlParser(wb)
            var ev = p.eventType
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && rid == null) {
                if (ev == org.xmlpull.v1.XmlPullParser.START_TAG && p.name == "sheet") rid = p.getAttributeValue(null, "r:id")
                ev = p.next()
            }
            val rels = parts["xl/_rels/workbook.xml.rels"]?.takeIf { it.isNotEmpty() } ?: throw IllegalStateException()
            val r = xmlParser(rels)
            ev = r.eventType
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (ev == org.xmlpull.v1.XmlPullParser.START_TAG && r.name == "Relationship" && r.getAttributeValue(null, "Id") == rid) {
                    val target = r.getAttributeValue(null, "Target").orEmpty()
                    val path = if (target.startsWith("/")) target.drop(1) else "xl/" + target.removePrefix("./")
                    if (parts.containsKey(path)) return path
                }
                ev = r.next()
            }
        } catch (_: Exception) {}
        if (parts.containsKey("xl/worksheets/sheet1.xml")) return "xl/worksheets/sheet1.xml"
        return parts.keys.filter { it.matches(Regex("xl/worksheets/sheet\\d+\\.xml")) }
            .minByOrNull { it.filter(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE } ?: ""
    }

    /** "C12" -> 3. */
    private fun columnIndex(ref: String): Int {
        var n = 0
        for (c in ref) {
            if (!c.isLetter()) break
            n = n * 26 + (c.uppercaseChar() - 'A' + 1)
        }
        return n.coerceAtLeast(1)
    }

    private fun columnName(index: Int): String {
        var n = index
        val sb = StringBuilder()
        while (n > 0) {
            val r = (n - 1) % 26
            sb.insert(0, 'A' + r)
            n = (n - 1) / 26
        }
        return sb.toString()
    }

    /** Experimental: each line is a row, split into cells on tabs or on runs of two or more spaces. */
    fun splitRows(text: String): List<List<String>> =
        text.lines().filter { it.isNotBlank() }.take(MAX_ROWS).map { line ->
            (if ('\t' in line) line.split('\t') else line.trim().split(Regex(" {2,}"))).map { it.trim() }.take(MAX_COLS)
        }

    /** A minimal workbook with one sheet; inline strings, so no sharedStrings part is needed. */
    fun writeXlsx(rows: List<List<String>>, out: OutputStream) {
        val number = Regex("-?(0|[1-9]\\d{0,14})(\\.\\d{1,10})?") // no leading zeros, so codes like 007 stay text
        val sheet = StringBuilder()
        sheet.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        sheet.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>")
        rows.forEachIndexed { r, cells ->
            sheet.append("<row r=\"${r + 1}\">")
            cells.forEachIndexed { c, v ->
                if (v.isEmpty()) return@forEachIndexed
                val ref = "${columnName(c + 1)}${r + 1}"
                if (number.matches(v)) sheet.append("<c r=\"$ref\"><v>$v</v></c>")
                else sheet.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${xmlEscape(v)}</t></is></c>")
            }
            sheet.append("</row>")
        }
        sheet.append("</sheetData></worksheet>")
        val head = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
        val parts = linkedMapOf(
            "[Content_Types].xml" to head +
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "</Types>",
            "_rels/.rels" to head +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>" +
                "</Relationships>",
            "xl/workbook.xml" to head +
                "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
                "<sheets><sheet name=\"Sheet1\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to head +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
                "</Relationships>",
            "xl/worksheets/sheet1.xml" to sheet.toString()
        )
        val zip = java.util.zip.ZipOutputStream(out)
        parts.forEach { (name, xml) ->
            zip.putNextEntry(java.util.zip.ZipEntry(name))
            zip.write(xml.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        zip.finish()
    }

    private fun xmlEscape(s: String) = buildString {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> if (c == '\t' || c >= ' ') append(c)
        }
    }

    // ---- HTML ----

    /** Visible text only: scripts, styles and images are dropped, and nothing is ever run. */
    fun readHtml(html: String): String {
        val cleaned = html
            .replace(Regex("(?is)<(script|style|noscript|template)[^>]*>.*?</\\1\\s*>"), " ")
            .replace(Regex("(?is)<!--.*?-->"), " ")
            .replace(Regex("(?is)<img[^>]*>"), " ")
        val spanned = android.text.Html.fromHtml(cleaned, android.text.Html.FROM_HTML_MODE_LEGACY)
        return spanned.toString()
            .replace('\uFFFC', ' ')
            .replace('\u00A0', ' ')
            .lines().joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    fun htmlEscape(s: String) = buildString {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(c)
        }
    }

    /** A plain page: one <p> per line of text, optionally with the scan's pages embedded as images. */
    fun writeHtml(text: String, title: String, pages: List<File>, out: OutputStream) {
        val w = out.bufferedWriter(Charsets.UTF_8)
        w.write("<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\">")
        w.write("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        w.write("<title>${htmlEscape(title)}</title>")
        w.write("<style>body{font-family:sans-serif;max-width:46em;margin:2em auto;padding:0 1em;line-height:1.5}img{max-width:100%;margin:1em 0;box-shadow:0 1px 4px #0003}</style>")
        w.write("</head><body>\n")
        pages.forEach { page ->
            val bytes = page.readBytes()
            w.write("<img alt=\"\" src=\"data:image/jpeg;base64,")
            w.write(Base64.encodeToString(bytes, Base64.NO_WRAP))
            w.write("\">\n")
        }
        text.lines().forEach { line ->
            if (line.isNotBlank()) w.write("<p>${htmlEscape(line)}</p>\n")
        }
        w.write("</body></html>\n")
        w.flush()
    }

    // ---- Text to page images ----

    /**
     * Lays text out on white A4 pages (150 dpi) so an opened document becomes a normal scan,
     * with a preview, a PDF and a page grid like any other.
     */
    fun renderPages(text: String, work: File): List<File> {
        val pageW = 1240
        val pageH = 1754
        val margin = 110
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 26f
        }
        val body = text.ifBlank { " " }
        val layout = StaticLayout.Builder.obtain(body, 0, body.length, paint, pageW - margin * 2)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(6f, 1f)
            .build()
        val usable = pageH - margin * 2
        val out = mutableListOf<File>()
        var line = 0
        while (line < layout.lineCount && out.size < MAX_RENDER_PAGES) {
            val top = layout.getLineTop(line)
            var last = line
            while (last + 1 < layout.lineCount && layout.getLineBottom(last + 1) - top <= usable) last++
            val bottom = layout.getLineBottom(last)
            val bmp = Bitmap.createBitmap(pageW, pageH, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            val c = Canvas(bmp)
            c.save()
            c.translate(margin.toFloat(), (margin - top).toFloat())
            c.clipRect(0, top, pageW - margin * 2, bottom)
            layout.draw(c)
            c.restore()
            val jpg = File(work, "text_${out.size}.jpg")
            jpg.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle()
            out.add(jpg)
            line = last + 1
        }
        return out
    }
}
