package com.scanx.app

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder

/**
 * The small bits of HTTP/1.1 the Wi-Fi transfer server needs, with no library: reading a request
 * head, url-encoded forms and streaming multipart uploads. Pure JVM, covered by unit tests.
 */
object Http {
    class Request(val method: String, val path: String, val query: String, val headers: Map<String, String>) {
        fun header(name: String) = headers[name.lowercase()]
        fun cookie(name: String): String? = header("cookie")?.split(';')
            ?.map { it.trim() }?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
    }

    private const val MAX_HEAD = 16 * 1024

    /** Reads one line ending in CRLF (or LF), without the line break. Null at end of stream. */
    fun readLine(input: InputStream, limit: Int = MAX_HEAD): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            sb.append(c.toChar())
            if (sb.length > limit) throw IOException("Line too long")
        }
    }

    /** Request line and headers; null when the client closed the connection. */
    fun readRequest(input: InputStream): Request? {
        val first = readLine(input) ?: return null
        val parts = first.split(' ')
        if (parts.size < 3) throw IOException("Bad request line")
        val headers = HashMap<String, String>()
        var total = first.length
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            total += line.length
            if (total > MAX_HEAD) throw IOException("Headers too large")
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val target = parts[1]
        return Request(parts[0].uppercase(), target.substringBefore('?'), target.substringAfter('?', ""), headers)
    }

    /** "a=1&b=x%20y" to a map. */
    fun parseForm(body: String): Map<String, String> = body.split('&').filter { it.isNotEmpty() }.associate {
        val k = it.substringBefore('=')
        val v = it.substringAfter('=', "")
        URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
    }

    /** The boundary from a multipart Content-Type header, or null. */
    fun boundary(contentType: String?): String? {
        if (contentType == null || !contentType.startsWith("multipart/form-data", ignoreCase = true)) return null
        return contentType.split(';').map { it.trim() }.firstOrNull { it.startsWith("boundary=", ignoreCase = true) }
            ?.substringAfter('=')?.trim('"')?.takeIf { it.isNotEmpty() && it.length <= 200 }
    }

    /** The file name from a part's Content-Disposition, without any folder part. */
    fun fileName(disposition: String?): String? {
        if (disposition == null) return null
        val m = Regex("filename=\"([^\"]*)\"").find(disposition) ?: Regex("filename=([^;]+)").find(disposition) ?: return null
        val raw = m.groupValues[1].trim()
        return raw.substringAfterLast('/').substringAfterLast('\\').takeIf { it.isNotBlank() }
    }

    fun status(out: OutputStream, code: Int, reason: String, headers: Map<String, String>, body: ByteArray?) {
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        if (body != null) sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (body != null) out.write(body)
        out.flush()
    }
}

/**
 * Streams the parts of a multipart/form-data body. [input] must be limited to the body (see
 * [LimitedInputStream]). Call [next] for each part's headers, then [copyTo] for its content.
 */
class MultipartReader(private val input: InputStream, boundary: String) {
    private val delimiter = "\r\n--$boundary".toByteArray(Charsets.US_ASCII)
    private val buf = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0
    private var eof = false
    private var started = false
    private var done = false
    private var inPart = false

    private fun available() = end - start

    /** Reads more input behind what is buffered. Returns false at end of input. */
    private fun fill(): Boolean {
        if (eof) return false
        if (start > 0) {
            System.arraycopy(buf, start, buf, 0, end - start)
            end -= start
            start = 0
        }
        if (end == buf.size) return true
        val n = input.read(buf, end, buf.size - end)
        if (n <= 0) { eof = true; return false }
        end += n
        return true
    }

    private fun ensure(n: Int): Boolean {
        while (available() < n) if (!fill()) return false
        return true
    }

    private fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            if (available() == 0 && !fill()) return if (sb.isEmpty()) null else sb.toString()
            val c = buf[start++].toInt() and 0xFF
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            sb.append(c.toChar())
            if (sb.length > 8192) throw IOException("Line too long")
        }
    }

    /** Headers of the next part (lower-case names), or null when there are no more. */
    fun next(): Map<String, String>? {
        if (done) return null
        if (inPart) copyTo(Discard, Long.MAX_VALUE)
        if (done) return null
        if (!started) {
            started = true
            // The body opens with "--boundary" (no CRLF before it); skip any preamble.
            val first = String(delimiter, 2, delimiter.size - 2, Charsets.US_ASCII)
            while (true) {
                val line = readLine() ?: run { done = true; return null }
                if (line == first) break
                if (line == "$first--") { done = true; return null }
            }
        }
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine() ?: run { done = true; return null }
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        inPart = true
        return headers
    }

    /**
     * Writes the current part's content to [out]. Returns its size; throws if it is larger than
     * [limit]. Afterwards the reader sits before the next part.
     */
    fun copyTo(out: OutputStream, limit: Long): Long {
        if (!inPart) return 0
        var total = 0L
        while (true) {
            ensure(delimiter.size + 2)
            val at = indexOf(delimiter)
            if (at >= 0) {
                out.write(buf, start, at - start)
                total += at - start
                start = at + delimiter.size
                inPart = false
                if (!ensure(2)) throw IOException("Upload cut short")
                val a = buf[start].toInt(); val b = buf[start + 1].toInt()
                start += 2
                if (a == '-'.code && b == '-'.code) done = true
                else if (!(a == '\r'.code && b == '\n'.code)) throw IOException("Bad multipart body")
                if (total > limit) throw IOException("File too large")
                return total
            }
            // No delimiter in the buffer: write all but a tail that could start one.
            val safe = available() - (delimiter.size - 1)
            if (safe > 0) {
                out.write(buf, start, safe)
                total += safe
                start += safe
                if (total > limit) throw IOException("File too large")
            }
            if (!fill()) throw IOException("Upload cut short")
        }
    }

    /** Throws bytes away (OutputStream.nullOutputStream needs Android 13). */
    private object Discard : OutputStream() {
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {}
    }

    private fun indexOf(pat: ByteArray): Int {
        outer@ for (i in start..end - pat.size) {
            for (j in pat.indices) if (buf[i + j] != pat[j]) continue@outer
            return i
        }
        return -1
    }
}

/** Reads at most [limit] bytes from [input], then reports end of stream. */
class LimitedInputStream(private val input: InputStream, private var limit: Long) : InputStream() {
    override fun read(): Int {
        if (limit <= 0) return -1
        val c = input.read()
        if (c >= 0) limit--
        return c
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (limit <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), limit).toInt())
        if (n > 0) limit -= n
        return n
    }
}
