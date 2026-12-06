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

    /** Saves the stack trace of a crash, then lets Android handle it as usual. */
    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                File(app.filesDir, CRASH).writeText("$stamp on ${t.name}\n${Log.getStackTraceString(e)}")
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, e)
        }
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
