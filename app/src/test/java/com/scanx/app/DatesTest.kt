package com.scanx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class DatesTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val t = 1_796_789_708_000L // 2026-12-09 04:15:08 UTC

    @Test
    fun absoluteIsoDates() {
        assertEquals("2026-12-09 04:15", Sync.formatDate(t, utc))
        assertEquals("2026-12-09 12:15", Sync.formatDate(t, TimeZone.getTimeZone("Asia/Shanghai")))
    }

    @Test
    fun backupNamesSortByTime() {
        val a = Sync.fileName(t, utc)
        val b = Sync.fileName(t + 61_000, utc)
        assertEquals("ScanX-backup-2026-12-09-041508.scanxenc", a)
        assertTrue(a < b)
        assertTrue(Sync.isBackupName(a))
        assertTrue(!Sync.isBackupName("ScanX-backup.zip"))
    }

    @Test
    fun crashReportNamesAndSummaries() {
        assertEquals("crash-2026-12-09-041508.txt", Feedback.reportName(t))
        val text = Feedback.reportText(t, "1.0 (1)", "Pixel", "main",
            "java.lang.IllegalStateException: No pages\n\tat com.scanx.app.X.y(X.kt:1)")
        assertTrue(text.startsWith("ScanX 1.0 (1)\nTime: "))
        assertEquals("IllegalStateException: No pages", Feedback.summaryOf(text))
    }
}
