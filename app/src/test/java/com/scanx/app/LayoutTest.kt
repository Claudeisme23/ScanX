package com.scanx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class LayoutTest {
    private fun line(text: String, l: Int, t: Int, r: Int, h: Int = 20) = OcrLine(text, l, t, r, t + h)

    @Test
    fun paragraphsFollowGapsAndHyphens() {
        val lines = listOf(
            line("The quick brown fox jumps over the lazy", 50, 100, 950),
            line("dog and keeps run-", 50, 125, 950),
            line("ning across the field.", 50, 150, 500),
            line("A new paragraph starts after a gap.", 50, 220, 950)
        )
        val paras = Layout.paragraphs(lines)
        assertEquals(2, paras.size)
        assertEquals("The quick brown fox jumps over the lazy dog and keeps running across the field.", paras[0])
        assertEquals("A new paragraph starts after a gap.", paras[1])
    }

    @Test
    fun tableColumnsLineUpUnderHeaders() {
        val lines = listOf(
            line("Item", 50, 100, 120), line("Qty", 400, 101, 440), line("Price", 700, 99, 780),
            line("Coffee", 52, 130, 150), line("2", 405, 131, 415), line("3.50", 702, 129, 760),
            line("Tea", 49, 160, 100), line("4.00", 701, 161, 760)
        )
        val rows = Layout.table(lines)
        assertEquals(listOf("Item", "Qty", "Price"), rows[0])
        assertEquals(listOf("Coffee", "2", "3.50"), rows[1])
        assertEquals(listOf("Tea", "", "4.00"), rows[2])
    }

    @Test
    fun emptyPage() {
        assertTrue(Layout.paragraphs(emptyList()).isEmpty())
        assertTrue(Layout.table(emptyList()).isEmpty())
    }

    private fun documentXml(write: (java.io.OutputStream) -> Unit): String {
        val bytes = ByteArrayOutputStream().also(write).toByteArray()
        ZipInputStream(bytes.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name == "word/document.xml") return z.readBytes().toString(Charsets.UTF_8)
            }
        }
        throw AssertionError("no document part")
    }

    @Test
    fun docxParagraphsAndPageBreaks() {
        val xml = documentXml { Exporter.writeDocxParagraphs(listOf(listOf("One", "Two & three"), listOf("Page two")), it) }
        assertEquals(3, Regex("<w:p><w:r><w:t").findAll(xml).count())
        assertTrue(xml.contains("Two &amp; three"))
        assertTrue(xml.contains("<w:br w:type=\"page\"/>"))
    }

    @Test
    fun docxFromTextKeepsBlocksAsParagraphs() {
        val xml = documentXml { Exporter.writeDocx("Line one\nline two\n\nSecond block", it) }
        assertEquals(2, Regex("<w:p>").findAll(xml).count())
        assertTrue(xml.contains("<w:br/>"))
    }
}
