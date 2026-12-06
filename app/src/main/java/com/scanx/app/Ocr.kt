package com.scanx.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One recognised line, with its box in the OCR image's pixels. */
data class OcrLine(val text: String, val l: Int, val t: Int, val r: Int, val b: Int)

/** What OCR found on one page. [w] and [h] are the size of the image the boxes refer to. */
data class PageOcr(val w: Int, val h: Int, val text: String, val lines: List<OcrLine>) {
    fun toJson(): String {
        val arr = JSONArray()
        lines.forEach { arr.put(JSONArray().put(it.text).put(it.l).put(it.t).put(it.r).put(it.b)) }
        return JSONObject().put("w", w).put("h", h).put("text", text).put("lines", arr).toString()
    }

    companion object {
        fun fromJson(s: String): PageOcr {
            val o = JSONObject(s)
            val arr = o.getJSONArray("lines")
            val lines = (0 until arr.length()).map {
                val a = arr.getJSONArray(it)
                OcrLine(a.getString(0), a.getInt(1), a.getInt(2), a.getInt(3), a.getInt(4))
            }
            return PageOcr(o.getInt("w"), o.getInt("h"), o.getString("text"), lines)
        }
    }
}

/** On-device text recognition, shared by the whole app. Blocking calls: use off the main thread. */
object Ocr {
    private val latin by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val chinese by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    const val AUTO = 0
    const val LATIN = 1
    const val CHINESE = 2

    /** Text language for new scans: Auto, Latin scripts (English, French…), or Chinese. */
    @Volatile var mode = AUTO

    private fun cjkCount(s: String) = s.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }

    /**
     * Both models are bundled, so this works without Google Play services. In Auto, the Chinese
     * model (which also reads Latin letters) looks first; if the page has Chinese characters its
     * result is kept, otherwise the Latin model reads the page for better accents.
     */
    fun recognize(bitmap: Bitmap): PageOcr = when (mode) {
        LATIN -> run(latin, bitmap)
        CHINESE -> run(chinese, bitmap)
        else -> {
            val zh = try { run(chinese, bitmap) } catch (e: Exception) { null }
            if (zh != null && cjkCount(zh.text) >= 4) zh else run(latin, bitmap)
        }
    }

    private fun run(client: com.google.mlkit.vision.text.TextRecognizer, bitmap: Bitmap): PageOcr {
        val result = Tasks.await(client.process(InputImage.fromBitmap(bitmap, 0)))
        val lines = result.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                OcrLine(line.text, box.left, box.top, box.right, box.bottom)
            }
        }
        return PageOcr(bitmap.width, bitmap.height, result.text, lines)
    }

    /** Decodes a page image, downsampling very large scans to keep memory in check. */
    fun loadBitmap(file: File, maxSide: Int = 2600, mutable: Boolean = false): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inMutable = mutable
        })
    }

    /** The page's saved OCR, or a fresh recognition saved next to it. */
    fun forPage(jpg: File): PageOcr {
        val json = File(jpg.parentFile, jpg.nameWithoutExtension + ".json")
        if (json.exists()) {
            try {
                return PageOcr.fromJson(json.readText())
            } catch (_: Exception) {
            }
        }
        val bmp = loadBitmap(jpg) ?: throw IllegalStateException("Unreadable page")
        val ocr = recognize(bmp)
        bmp.recycle()
        json.writeText(ocr.toJson())
        return ocr
    }

    fun joinText(pages: List<PageOcr>) =
        pages.map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
}
