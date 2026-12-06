package com.scanx.app

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import java.io.File

enum class PdfSize(val maxWidth: Int, val quality: Float) {
    ORIGINAL(0, 1f), MEDIUM(1600, 0.7f), SMALL(1000, 0.5f)
}

/**
 * Builds a searchable PDF: each page image, with the recognised text laid invisibly over it
 * at the same positions, so readers can search, select and copy it. Blocking: off the main thread.
 */
object PdfWriter {

    private const val PAGE_WIDTH = 595f // A4 width in points; height follows the page's own proportions.

    fun write(ctx: Context, pages: List<Pair<File, PageOcr>>, size: PdfSize, out: File) {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        val font = PDType1Font.HELVETICA
        val canEncode = HashMap<Char, Boolean>()
        fun clean(s: String) = s.filter { c ->
            canEncode.getOrPut(c) {
                try { font.encode(c.toString()); true } catch (e: Exception) { false }
            }
        }

        PDDocument().use { doc ->
            for ((jpg, ocr) in pages) {
                val image = if (size == PdfSize.ORIGINAL) {
                    jpg.inputStream().use { JPEGFactory.createFromStream(doc, it) }
                } else {
                    val bmp = Ocr.loadBitmap(jpg, size.maxWidth) ?: continue
                    JPEGFactory.createFromImage(doc, bmp, size.quality).also { bmp.recycle() }
                }
                val pageH = PAGE_WIDTH * image.height / image.width
                val page = PDPage(PDRectangle(PAGE_WIDTH, pageH))
                doc.addPage(page)
                val scale = PAGE_WIDTH / ocr.w
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(image, 0f, 0f, PAGE_WIDTH, pageH)
                    cs.beginText()
                    cs.setRenderingMode(RenderingMode.NEITHER)
                    for (line in ocr.lines) {
                        val text = clean(line.text)
                        if (text.isBlank()) continue
                        val h = (line.b - line.t) * scale
                        if (h <= 0f) continue
                        val fontSize = h * 0.85f
                        val natural = font.getStringWidth(text) / 1000f * fontSize
                        if (natural <= 0f) continue
                        val stretch = ((line.r - line.l) * scale) / natural * 100f
                        cs.setFont(font, fontSize)
                        cs.setHorizontalScaling(stretch)
                        cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix.getTranslateInstance(
                            line.l * scale, pageH - line.b * scale + h * 0.15f))
                        cs.showText(text)
                    }
                    cs.endText()
                }
            }
            if (doc.numberOfPages == 0) throw IllegalStateException("No pages")
            doc.save(out)
        }
    }
}
