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

    // ---- Zip containers (docx, xlsx) ----

    /** Office files are zips; tell them apart by the part inside. */
    private fun zipKind(ctx: Context, uri: Uri): DocKind? = try {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val names = unzip(s) { false }.keys
            when {
                names.any { it == "word/document.xml" } -> DocKind.DOCX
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
