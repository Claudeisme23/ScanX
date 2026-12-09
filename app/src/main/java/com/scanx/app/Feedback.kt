package com.scanx.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Crash notes and a short log that testers can send by email. */
object Feedback {
    private const val CRASH = "last_crash.txt"
    private const val CRASH_SEEN = "last_crash_seen.txt"

    private const val CRASH_DIR = "crashes"
    private const val KEEP_CRASHES = 20

    /**
     * Saves the stack trace of a crash, then lets Android handle it as usual. Each crash is also
     * kept as its own report in app storage (the newest 20), listed under Crash reports. Nothing
     * is ever sent on its own: the user reads and shares a report if they choose to.
     */
    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val now = System.currentTimeMillis()
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))
                val trace = Log.getStackTraceString(e)
                File(app.filesDir, CRASH).writeText("$stamp on ${t.name}\n$trace")
                saveReport(app, now, t.name, trace)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, e)
        }
    }

    // ---- Crash reports kept on the phone ----

    class CrashReport(val file: File, val time: Long, val summary: String)

    private fun crashDir(ctx: Context) = File(ctx.filesDir, CRASH_DIR)

    /** "crash-2026-12-09-143005.txt", in UTC so names sort by time wherever the phone travels. */
    fun reportName(millis: Long): String =
        "crash-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(Date(millis)) + ".txt"

    /** The report text: when, app and device, then the stack trace. */
    fun reportText(millis: Long, version: String, device: String, thread: String, trace: String): String = buildString {
        appendLine("ScanX $version")
        appendLine("Time: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(millis)))
        appendLine("Device: $device")
        appendLine("Thread: $thread")
        appendLine()
        append(trace)
    }

    /** The first line of the stack trace (exception and message), shortened, for the list. */
    fun summaryOf(text: String): String {
        val body = text.substringAfter("\n\n", text)
        val first = body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        // "java.lang.IllegalStateException: msg" -> "IllegalStateException: msg"
        val cls = first.substringBefore(':')
        val short = if (cls.contains('.') && !cls.contains(' ')) cls.substringAfterLast('.') + first.removePrefix(cls) else first
        return if (short.length > 120) short.take(119) + "…" else short
    }

    private fun saveReport(ctx: Context, millis: Long, thread: String, trace: String) {
        val version = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }
        } catch (_: Throwable) { "?" }
        val device = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val dir = crashDir(ctx).apply { mkdirs() }
        File(dir, reportName(millis)).writeText(reportText(millis, version, device, thread, trace.take(60_000)))
        dir.listFiles()?.sortedByDescending { it.name }?.drop(KEEP_CRASHES)?.forEach { it.delete() }
    }

    /** Saved crash reports, newest first. Blocking. */
    fun crashReports(ctx: Context): List<CrashReport> =
        crashDir(ctx).listFiles()?.filter { it.isFile && it.name.startsWith("crash-") }
            ?.sortedByDescending { it.name }
            ?.map { f ->
                val text = try { f.readText().take(4000) } catch (_: Exception) { "" }
                CrashReport(f, f.lastModified(), summaryOf(text))
            }.orEmpty()

    fun deleteAllReports(ctx: Context) {
        crashDir(ctx).deleteRecursively()
        File(ctx.filesDir, CRASH).delete()
        File(ctx.filesDir, CRASH_SEEN).delete()
    }

    /** A copy of a report in the share folder, for the share sheet. */
    fun shareCopy(ctx: Context, report: File): File {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        return File(dir, "scanx-" + report.name).also { report.copyTo(it, overwrite = true) }
    }

    /** True once after a crash, so the app can offer to send a report. */
    fun takeNewCrash(ctx: Context): Boolean {
        val f = File(ctx.filesDir, CRASH)
        if (!f.exists()) return false
        f.renameTo(File(ctx.filesDir, CRASH_SEEN))
        return true
    }

    /** Device, app and settings details, the last crash, and this app's recent log lines. Blocking. */
    fun buildReport(ctx: Context): File {
        val version = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }
        } catch (e: Exception) {
            "?"
        }
        val crash = listOf(CRASH, CRASH_SEEN).map { File(ctx.filesDir, it) }.firstOrNull { it.exists() }
            ?.readText()?.take(8000) ?: "none"
        val log = try {
            val p = ProcessBuilder("logcat", "-d", "-t", "400", "--pid", android.os.Process.myPid().toString())
                .redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor(3, TimeUnit.SECONDS)
            text.takeLast(60_000)
        } catch (e: Exception) {
            "unavailable"
        }
        val report = buildString {
            appendLine("ScanX $version")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Language: ${Locale.getDefault().toLanguageTag()}, theme ${Prefs.theme(ctx)}, text mode ${Prefs.ocrMode(ctx)}")
            appendLine("Scans: ${ScanStore.list(ctx).size}")
            appendLine()
            appendLine("--- Last crash ---")
            appendLine(crash)
            appendLine()
            appendLine("--- Log ---")
            append(log)
        }
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        return File(dir, "scanx-feedback.txt").apply { writeText(report) }
    }

    fun emailIntent(ctx: Context, report: File): Intent {
        val to = ctx.getString(R.string.feedback_email).trim()
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            if (to.isNotEmpty()) putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            putExtra(Intent.EXTRA_SUBJECT, ctx.getString(R.string.feedback_subject))
            putExtra(Intent.EXTRA_TEXT, ctx.getString(R.string.feedback_body))
            putExtra(Intent.EXTRA_STREAM, Exporter.uriFor(ctx, report))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
        }
    }
}
