package com.scanx.app

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tiny web server on the local network, run only while the Wi-Fi transfer screen is open.
 * A browser on the same Wi-Fi enters the one-time PIN shown on the phone, then can download
 * scans as PDF and upload PDFs or images into ScanX. No library: plain sockets and [Http].
 * Locked (vault) scans are never listed.
 */
class WifiServer(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        /** A file arrived; [file] is in the app's cache and belongs to the listener now. */
        fun onReceived(file: File, name: String)
    }

    private val random = SecureRandom()
    val pin: String = (100000 + random.nextInt(900000)).toString()
    private val token = ByteArray(24).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val failures = AtomicInteger(0)
    private val counter = AtomicInteger(0)
    private var socket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    @Volatile private var running = false

    val port: Int get() = socket?.localPort ?: -1

    companion object {
        private const val MAX_UPLOAD = 300L * 1024 * 1024
        private const val MAX_FAILURES = 5
        private val ACCEPTED = setOf("pdf", "jpg", "jpeg", "png", "webp", "heic", "heif")

        /** The phone's address on the Wi-Fi (IPv4), or null when it isn't on a local network. */
        fun localAddress(): String? = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("ap") || it.name.startsWith("swlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    /** Opens the server on port 8080 (or the next free one). Returns the port. */
    fun start(): Int {
        var s: ServerSocket? = null
        for (p in (8080..8090) + 0) {
            try {
                s = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(p)) }
                break
            } catch (_: IOException) {
            }
        }
        val server = s ?: throw IOException("No free port")
        socket = server
        running = true
        Thread({
            while (running) {
                val client = try { server.accept() } catch (_: IOException) { break }
                try {
                    pool.execute { serve(client) }
                } catch (_: Exception) {
                    try { client.close() } catch (_: IOException) {}
                }
            }
        }, "scanx-wifi").start()
        return server.localPort
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: IOException) {}
        pool.shutdownNow()
    }

    private fun serve(client: Socket) {
        try {
            client.use { s ->
                s.soTimeout = 30_000
                val input = BufferedInputStream(s.getInputStream())
                val out = BufferedOutputStream(s.getOutputStream())
                val req = Http.readRequest(input) ?: return
                val authed = req.cookie("sx") == token
                when {
                    req.method == "GET" && req.path == "/" ->
                        if (authed) html(out, indexPage(req.query)) else html(out, loginPage(false))
                    req.method == "POST" && req.path == "/login" -> login(req, input, out)
                    req.method == "GET" && req.path.startsWith("/pdf/") && authed -> sendPdf(req.path.removePrefix("/pdf/"), out)
                    req.method == "POST" && req.path == "/upload" && authed -> upload(req, input, out)
                    !authed && (req.path.startsWith("/pdf/") || req.path == "/upload") -> redirect(out, "/")
                    else -> Http.status(out, 404, "Not Found", mapOf("Content-Type" to "text/plain"), "Not found".toByteArray())
                }
            }
        } catch (_: Throwable) {
            // A dropped connection or a bad request only ends that request.
        }
    }

    private fun html(out: OutputStream, page: String) = Http.status(
        out, 200, "OK",
        mapOf(
            "Content-Type" to "text/html; charset=utf-8",
            "Cache-Control" to "no-store",
            "X-Frame-Options" to "DENY",
            "Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'"
        ),
        page.toByteArray(Charsets.UTF_8)
    )

    private fun redirect(out: OutputStream, to: String, cookie: String? = null) {
        val h = linkedMapOf("Location" to to)
        if (cookie != null) h["Set-Cookie"] = cookie
        Http.status(out, 303, "See Other", h, ByteArray(0))
    }

    private fun login(req: Http.Request, input: java.io.InputStream, out: OutputStream) {
        val len = req.header("content-length")?.toIntOrNull() ?: 0
        if (len !in 0..1024) { Http.status(out, 413, "Too Large", emptyMap(), ByteArray(0)); return }
        val body = ByteArray(len)
        var read = 0
        while (read < len) { val n = input.read(body, read, len - read); if (n <= 0) break; read += n }
        val given = Http.parseForm(String(body, 0, read, Charsets.UTF_8))["pin"].orEmpty().trim()
        if (failures.get() >= MAX_FAILURES) { html(out, loginPage(false, locked = true)); return }
        if (given == pin) {
            redirect(out, "/", "sx=$token; Path=/; HttpOnly; SameSite=Strict")
        } else {
            failures.incrementAndGet()
            html(out, loginPage(true, locked = failures.get() >= MAX_FAILURES))
        }
    }

    private fun visibleScans() = ScanStore.list(ctx).filter { !it.vault }

    private fun sendPdf(id: String, out: OutputStream) {
        val scan = visibleScans().firstOrNull { it.id == id }
        if (scan == null || !scan.pdf.exists()) {
            Http.status(out, 404, "Not Found", mapOf("Content-Type" to "text/plain"), "Not found".toByteArray())
            return
        }
        val name = Exporter.safeName(scan.title) + ".pdf"
        val ascii = name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/pdf\r\nContent-Length: ${scan.pdf.length()}\r\n" +
            "Content-Disposition: attachment; filename=\"$ascii\"; filename*=UTF-8''${URLEncoder.encode(name, "UTF-8").replace("+", "%20")}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        scan.pdf.inputStream().use { it.copyTo(out) }
        out.flush()
    }

    private fun upload(req: Http.Request, input: java.io.InputStream, out: OutputStream) {
        val len = req.header("content-length")?.toLongOrNull()
        val boundary = Http.boundary(req.header("content-type"))
        if (len == null || boundary == null) { Http.status(out, 400, "Bad Request", emptyMap(), ByteArray(0)); return }
        if (len > MAX_UPLOAD) { Http.status(out, 413, "Too Large", mapOf("Content-Type" to "text/plain"), "Too large".toByteArray()); return }
        val dir = File(ctx.cacheDir, "wifi_in").apply { mkdirs() }
        val reader = MultipartReader(LimitedInputStream(input, len), boundary)
        var received = 0
        while (true) {
            val headers = reader.next() ?: break
            val name = Http.fileName(headers["content-disposition"]) ?: continue
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in ACCEPTED) continue
            val f = File(dir, "upload_${counter.incrementAndGet()}.$ext")
            try {
                f.outputStream().use { reader.copyTo(it, MAX_UPLOAD) }
            } catch (e: IOException) {
                f.delete()
                throw e
            }
            if (f.length() > 0) {
                received++
                listener.onReceived(f, name)
            } else f.delete()
        }
        redirect(out, "/?received=$received")
    }

    // ---- Pages ----

    private fun esc(s: String) = Formats.htmlEscape(s)
    private fun t(res: Int, vararg args: Any) = esc(ctx.getString(res, *args))

    private val style = """
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
        body{margin:0;background:#16161A;color:#fff;font:16px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
        main{max-width:760px;margin:0 auto;padding:32px 20px}
        h1{font-size:24px;font-weight:600;margin:0 0 4px} .muted{color:#9A9AA0}
        .card{background:#212126;border-radius:16px;padding:16px 18px;margin:12px 0}
        .row{display:flex;align-items:center;gap:12px;justify-content:space-between;padding:12px 0;border-top:1px solid #2C2C33}
        .row:first-child{border-top:0} a{color:#A5B4FC}
        .btn{display:inline-block;background:#fff;color:#16161A;border:0;border-radius:12px;padding:10px 16px;font:inherit;font-weight:600;text-decoration:none;cursor:pointer}
        .ghost{background:#2A2A31;color:#fff}
        input[type=password],input[type=text]{background:#2A2A31;color:#fff;border:1px solid #2C2C33;border-radius:12px;padding:12px;font:inherit;width:12em;letter-spacing:.2em}
        input[type=file]{color:#9A9AA0;margin:8px 0 14px}
        .note{border-left:3px solid #6366F1;padding-left:12px}
        </style>
    """.trimIndent()

    private fun loginPage(wrong: Boolean, locked: Boolean = false): String = buildString {
        append("<!doctype html><html><head><meta charset=\"utf-8\"><title>ScanX</title>").append(style).append("</head><body><main>")
        append("<h1>ScanX</h1><p class=\"muted\">").append(t(R.string.wifi_web_enter_pin)).append("</p>")
        if (locked) append("<p class=\"note\">").append(t(R.string.wifi_web_locked)).append("</p>")
        else {
            if (wrong) append("<p class=\"note\">").append(t(R.string.wifi_web_wrong_pin)).append("</p>")
            append("<form class=\"card\" method=\"post\" action=\"/login\">")
            append("<input type=\"password\" name=\"pin\" inputmode=\"numeric\" autocomplete=\"off\" autofocus> ")
            append("<button class=\"btn\" type=\"submit\">").append(t(R.string.wifi_web_open)).append("</button></form>")
        }
        append("</main></body></html>")
    }

    private fun indexPage(query: String): String = buildString {
        val scans = visibleScans()
        append("<!doctype html><html><head><meta charset=\"utf-8\"><title>ScanX</title>").append(style).append("</head><body><main>")
        append("<h1>ScanX</h1><p class=\"muted\">").append(t(R.string.wifi_web_subtitle)).append("</p>")
        Http.parseForm(query)["received"]?.toIntOrNull()?.let { n ->
            append("<p class=\"note\">").append(esc(ctx.resources.getQuantityString(R.plurals.wifi_web_received, n, n))).append("</p>")
        }
        append("<form class=\"card\" method=\"post\" action=\"/upload\" enctype=\"multipart/form-data\">")
        append("<strong>").append(t(R.string.wifi_web_upload)).append("</strong><br>")
        append("<input type=\"file\" name=\"files\" multiple accept=\"application/pdf,image/*\"><br>")
        append("<button class=\"btn\" type=\"submit\">").append(t(R.string.wifi_web_send)).append("</button></form>")
        append("<div class=\"card\"><strong>").append(t(R.string.wifi_web_scans)).append("</strong>")
        if (scans.isEmpty()) append("<p class=\"muted\">").append(t(R.string.wifi_web_none)).append("</p>")
        scans.forEach { s ->
            append("<div class=\"row\"><div><div>").append(esc(s.title)).append("</div><div class=\"muted\">")
            append(esc(Sync.formatDate(s.date))).append(" · ")
            append(esc(ctx.resources.getQuantityString(R.plurals.pages, s.pageCount, s.pageCount)))
            append("</div></div><a class=\"btn ghost\" href=\"/pdf/").append(esc(s.id)).append("\">PDF</a></div>")
        }
        append("</div></main></body></html>")
    }
}
