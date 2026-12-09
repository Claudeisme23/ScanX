package com.scanx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/** How a scan is captured. */
enum class CaptureMode(val pageLimit: Int) {
    NORMAL(20), BATCH(100), ID_CARD(2), BUSINESS_CARD(1)
}

data class Contact(val name: String, val phones: List<String>, val emails: List<String>, val company: String)

/** Turning incoming files into page images. Blocking: off the main thread. */
object Capture {
    private const val MAX_PDF_PAGES = 60

    /** Copies each image, and renders each page of each PDF, into [work] as JPEGs. */
    fun toPageFiles(ctx: Context, uris: List<Uri>, work: File): List<File> {
        val out = mutableListOf<File>()
        uris.forEachIndexed { i, uri ->
            val raw = File(work, "in_$i")
            ctx.contentResolver.openInputStream(uri)?.use { input -> raw.outputStream().use { input.copyTo(it) } } ?: return@forEachIndexed
            val head = raw.inputStream().use { s -> ByteArray(5).also { s.read(it) } }
            if (String(head, Charsets.US_ASCII).startsWith("%PDF")) {
                ParcelFileDescriptor.open(raw, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { pdf ->
                        for (p in 0 until minOf(pdf.pageCount, MAX_PDF_PAGES - out.size)) {
                            pdf.openPage(p).use { page ->
                                val w = 1700
                                val h = (w.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val jpg = File(work, "pdf_${i}_$p.jpg")
                                jpg.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                                bmp.recycle()
                                out.add(jpg)
                            }
                        }
                    }
                }
                raw.delete()
            } else {
                // Re-encode so PNG, WebP and HEIC all become JPEG pages.
                val bmp = Ocr.loadBitmap(raw, 3200)
                if (bmp != null) {
                    val jpg = File(work, "img_$i.jpg")
                    jpg.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                    bmp.recycle()
                    out.add(jpg)
                }
                raw.delete()
            }
        }
        return out
    }

    /** Front and back of a card, one above the other on a white A4 page, at about 1.5x real size. */
    fun composeIdCard(front: File, back: File?, out: File) {
        val pageW = 1654 // A4 at 200 dpi
        val pageH = 2339
        val cardW = 1010
        val page = Bitmap.createBitmap(pageW, pageH, Bitmap.Config.ARGB_8888)
        page.eraseColor(Color.WHITE)
        val canvas = Canvas(page)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        var top = 220
        listOfNotNull(front, back).forEach { f ->
            val bmp = Ocr.loadBitmap(f, 2000) ?: return@forEach
            val h = cardW * bmp.height / bmp.width
            val left = (pageW - cardW) / 2
            canvas.drawBitmap(bmp, null, Rect(left, top, left + cardW, top + h), paint)
            top += h + 160
            bmp.recycle()
        }
        out.outputStream().use { page.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        page.recycle()
    }

    private val emailRx = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val phoneRx = Regex("""\+?\d[\d ()./-]{6,}\d""")
    private val companyRx = Regex("""(?i)\b(ltd|inc|llc|sarl|sas|sa|gmbh|co\.|corp|company|group|university|universit[ée]|bank|banque)\b|公司|大学|集团""")
    private val labelRx = Regex("""(?i)^(tel|tél|phone|mobile|mob|cell|fax|e-?mail|www|web)\b.*""")

    fun parseContact(text: String): Contact {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val emails = emailRx.findAll(text).map { it.value }.distinct().toList()
        val phones = phoneRx.findAll(text).map { it.value.trim() }
            .filter { p -> p.count { it.isDigit() } in 7..15 }.distinct().take(3).toList()
        val company = lines.firstOrNull { companyRx.containsMatchIn(it) }.orEmpty()
        val name = lines.firstOrNull { l ->
            val words = l.split(Regex("\\s+"))
            l != company && !l.any { it.isDigit() } && !l.contains('@') && !labelRx.matches(l) &&
                (words.size in 2..4 && words.all { w -> w.firstOrNull()?.isLetter() == true } ||
                    (l.length in 2..4 && l.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }))
        }.orEmpty()
        return Contact(name, phones, emails, company)
    }
}
