package com.scanx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReaderKindTest {
    @Test
    fun kindFromNameAndMime() {
        assertEquals(ReadKind.PDF, Reader.kindFromName("report.PDF", ""))
        assertEquals(ReadKind.WORD, Reader.kindFromName("x", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertEquals(ReadKind.EXCEL, Reader.kindFromName("budget.xlsx", ""))
        assertEquals(ReadKind.POWERPOINT, Reader.kindFromName("deck.ppsx", ""))
        assertEquals(ReadKind.OLD_OFFICE, Reader.kindFromName("old.doc", ""))
        assertEquals(ReadKind.CSV, Reader.kindFromName("data.csv", ""))
        assertEquals(ReadKind.TEXT, Reader.kindFromName("notes", "text/plain"))
        assertNull(Reader.kindFromName("download", "application/octet-stream"))
    }

    private fun zipWith(entry: String): File = File.createTempFile("kind", ".zip").apply {
        deleteOnExit()
        ZipOutputStream(outputStream()).use { it.putNextEntry(ZipEntry(entry)); it.write(1); it.closeEntry() }
    }

    @Test
    fun kindOfZipLooksInside() {
        assertEquals(ReadKind.WORD, Reader.kindOfZip(zipWith("word/document.xml")))
        assertEquals(ReadKind.EXCEL, Reader.kindOfZip(zipWith("xl/workbook.xml")))
        assertEquals(ReadKind.POWERPOINT, Reader.kindOfZip(zipWith("ppt/presentation.xml")))
        assertEquals(ReadKind.UNKNOWN, Reader.kindOfZip(zipWith("other.txt")))
        assertEquals(ReadKind.UNKNOWN, Reader.kindOfZip(File.createTempFile("notzip", ".bin")))
    }
}
