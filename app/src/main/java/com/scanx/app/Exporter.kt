package com.scanx.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** File exports. Every function here does disk work: call them off the main thread. */
object Exporter {

    private const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    /** A file-name-safe version of the scan title. */
    fun safeName(title: String): String =
        title.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().replace(' ', '_').ifEmpty { "ScanX" }.take(60)

    private fun insertDownload(ctx: Context, name: String, mime: String, write: (OutputStream) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create $name")
        try {
            resolver.openOutputStream(uri)?.use(write) ?: throw IllegalStateException("No stream")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    fun savePdf(ctx: Context, pdf: File, title: String) =
        insertDownload(ctx, "${safeName(title)}.pdf", "application/pdf") { out -> pdf.inputStream().use { it.copyTo(out) } }

    /** Each page JPEG goes to Pictures/ScanX. */
    fun saveImages(ctx: Context, pages: List<File>, title: String) {
        val resolver = ctx.contentResolver
        val base = safeName(title)
        pages.forEachIndexed { i, page ->
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "${base}_${i + 1}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ScanX")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create image")
            resolver.openOutputStream(uri)?.use { out -> page.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        }
    }

    /** Writes a CSV to Downloads and keeps a copy in the cache for sharing. */
    fun saveCsv(ctx: Context, csv: String, name: String): File {
        val fileName = "${safeName(name)}.csv"
        insertDownload(ctx, fileName, "text/csv") { it.write(csv.toByteArray(Charsets.UTF_8)) }
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        return File(dir, fileName).apply { writeText(csv, Charsets.UTF_8) }
    }

    /** Writes a text file to Downloads and keeps a copy in the cache for sharing. */
    fun saveTextFile(ctx: Context, content: String, fileName: String, mime: String): File {
        insertDownload(ctx, fileName, mime) { it.write(content.toByteArray(Charsets.UTF_8)) }
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        return File(dir, fileName).apply { writeText(content, Charsets.UTF_8) }
    }

    fun shareFileIntent(ctx: Context, file: File, mime: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uriFor(ctx, file))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    fun uriFor(ctx: Context, file: File): Uri =
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)

    fun shareImagesIntent(ctx: Context, pages: List<File>): Intent {
        val uris = ArrayList(pages.map { uriFor(ctx, it) })
        return Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/jpeg"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun sharePdfIntent(ctx: Context, pdf: File, title: String, text: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uriFor(ctx, pdf))
            putExtra(Intent.EXTRA_SUBJECT, title)
            if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    // ---- Word ----

    private fun xmlEscape(s: String) = buildString {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> if (c == '\t' || c >= ' ') append(c) // drop control chars Word rejects
        }
    }

    private fun wRun(text: String) = "<w:r><w:t xml:space=\"preserve\">${xmlEscape(text)}</w:t></w:r>"

    /**
     * Text as Word paragraphs: blocks separated by a blank line become paragraphs, and the line
     * breaks inside a block are kept as breaks, so edited text looks as it was typed.
     */
    fun writeDocx(text: String, out: OutputStream) {
        val blocks = text.replace("\r\n", "\n").split(Regex("\n\\s*\n")).map { it.trim('\n') }.filter { it.isNotBlank() }
        val body = blocks.joinToString("") { block ->
            "<w:p>" + block.split('\n').joinToString("<w:r><w:br/></w:r>") { wRun(it) } + "</w:p>"
        }
        writeDocxBody(body, out)
    }

    /** Pages of paragraphs (from the OCR layout), with a page break between pages. */
    fun writeDocxParagraphs(pages: List<List<String>>, out: OutputStream) {
        val body = pages.mapIndexed { i, paras ->
            val breakBefore = if (i > 0) "<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>" else ""
            breakBefore + paras.joinToString("") { "<w:p>${wRun(it)}</w:p>" }
        }.joinToString("")
        writeDocxBody(body, out)
    }

    /** A minimal valid .docx: content types, package rels and one document part. */
    private fun writeDocxBody(body: String, out: OutputStream) {
        val parts = linkedMapOf(
            "[Content_Types].xml" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
                "</Types>",
            "_rels/.rels" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>" +
                "</Relationships>",
            "word/document.xml" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
                "<w:body>$body<w:sectPr/></w:body></w:document>"
        )
        ZipOutputStream(out).use { zip ->
            parts.forEach { (name, xml) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(xml.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    fun saveDocx(ctx: Context, text: String, title: String) =
        insertDownload(ctx, "${safeName(title)}.docx", DOCX_MIME) { writeDocx(text, it) }

    // ---- Password ----

    /** An AES-256 encrypted copy of [pdf] written to [out]; the original is left untouched. */
    fun writeProtected(ctx: Context, pdf: File, password: String, out: OutputStream) {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        PDDocument.load(pdf).use { doc ->
            val policy = StandardProtectionPolicy(password, password, AccessPermission())
            policy.encryptionKeyLength = 256
            doc.protect(policy)
            doc.save(out)
        }
    }

    /** Writes an AES-256 encrypted copy to Downloads; the original file is left untouched. */
    fun saveProtectedPdf(ctx: Context, pdf: File, title: String, password: String) {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        val tmp = File(ctx.cacheDir, "protected.pdf")
        PDDocument.load(pdf).use { doc ->
            val policy = StandardProtectionPolicy(password, password, AccessPermission())
            policy.encryptionKeyLength = 256
            doc.protect(policy)
            doc.save(tmp)
        }
        try {
            insertDownload(ctx, "${safeName(title)}_protected.pdf", "application/pdf") { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
        } finally {
            tmp.delete()
        }
    }

    /** A copy of the PDF with [text] stamped diagonally across every page, saved to Downloads. */
    fun saveWatermarked(ctx: Context, pdf: File, title: String, text: String): File {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        val font = com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA_BOLD
        val stamp = text.filter { c -> try { font.encode(c.toString()); true } catch (e: Exception) { false } }.trim()
        if (stamp.isEmpty()) throw IllegalArgumentException("Nothing to stamp")
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val out = File(dir, "${safeName(title)}_watermark.pdf")
        PDDocument.load(pdf).use { doc ->
            val gs = com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState().apply {
                nonStrokingAlphaConstant = 0.22f
            }
            for (page in doc.pages) {
                val box = page.mediaBox
                val diag = kotlin.math.hypot(box.width, box.height)
                val unit = font.getStringWidth(stamp) / 1000f
                val size = (diag * 0.6f / unit).coerceAtMost(box.width / 4f)
                val angle = kotlin.math.atan2(box.height, box.width)
                com.tom_roush.pdfbox.pdmodel.PDPageContentStream(
                    doc, page, com.tom_roush.pdfbox.pdmodel.PDPageContentStream.AppendMode.APPEND, true, true
                ).use { cs ->
                    cs.setGraphicsStateParameters(gs)
                    cs.setNonStrokingColor(0.85f, 0.1f, 0.1f)
                    cs.beginText()
                    cs.setFont(font, size)
                    val m = com.tom_roush.pdfbox.util.Matrix.getRotateInstance(
                        angle.toDouble(), box.width / 2f, box.height / 2f
                    )
                    m.translate(-unit * size / 2f, -size * 0.35f)
                    cs.setTextMatrix(m)
                    cs.showText(stamp)
                    cs.endText()
                }
            }
            doc.save(out)
        }
        insertDownload(ctx, out.name, "application/pdf") { o -> out.inputStream().use { it.copyTo(o) } }
        return out
    }
}
