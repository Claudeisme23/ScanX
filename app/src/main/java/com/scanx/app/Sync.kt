package com.scanx.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Backup and sync, off by default. The usual backup zip ([Backup]) is encrypted with the user's
 * password ([SecureBackup]) and sent to a folder picked with the system picker (a phone folder,
 * an SD card, or a cloud drive that shows up there) or to a WebDAV server. Every call here is
 * blocking: run it off the main thread.
 */
object Sync {
    const val NONE = "none"
    const val FOLDER = "folder"
    const val WEBDAV = "webdav"

    const val PASSWORD = "backup_password"
    const val WEBDAV_PASSWORD = "webdav_password"

    private const val PREFIX = "ScanX-backup-"
    const val EXT = ".scanxenc"
    /** WebDAV can't list folders with plain HTTP calls, so it keeps one file that is replaced. */
    const val WEBDAV_FILE = "ScanX-backup$EXT"
    private const val KEEP = 3
    private const val WORK = "scanx-auto-backup"

    private fun sp(ctx: Context) = ctx.getSharedPreferences("scanx", Context.MODE_PRIVATE)

    fun target(ctx: Context) = sp(ctx).getString("sync_target", NONE) ?: NONE
    fun setTarget(ctx: Context, t: String) { sp(ctx).edit().putString("sync_target", t).apply(); schedule(ctx) }

    fun folder(ctx: Context): Uri? = sp(ctx).getString("sync_tree", null)?.let { Uri.parse(it) }
    fun setFolder(ctx: Context, uri: Uri?) = sp(ctx).edit().putString("sync_tree", uri?.toString()).apply()

    fun webdavUrl(ctx: Context) = sp(ctx).getString("webdav_url", "").orEmpty()
    fun webdavUser(ctx: Context) = sp(ctx).getString("webdav_user", "").orEmpty()
    fun setWebdav(ctx: Context, url: String, user: String, password: String?) {
        sp(ctx).edit().putString("webdav_url", url.trim()).putString("webdav_user", user.trim()).apply()
        if (password != null) Secrets.put(ctx, WEBDAV_PASSWORD, password)
    }

    fun auto(ctx: Context) = sp(ctx).getBoolean("sync_auto", false)
    fun setAuto(ctx: Context, on: Boolean) { sp(ctx).edit().putBoolean("sync_auto", on).apply(); schedule(ctx) }

    fun unmeteredOnly(ctx: Context) = sp(ctx).getBoolean("sync_unmetered", true)
    fun setUnmeteredOnly(ctx: Context, on: Boolean) { sp(ctx).edit().putBoolean("sync_unmetered", on).apply(); schedule(ctx) }

    fun lastBackup(ctx: Context) = sp(ctx).getLong("sync_last", 0L)
    fun lastError(ctx: Context) = sp(ctx).getString("sync_error", "").orEmpty()
    private fun setResult(ctx: Context, ok: Boolean, error: String = "") {
        val e = sp(ctx).edit().putString("sync_error", error)
        if (ok) e.putLong("sync_last", System.currentTimeMillis())
        e.apply()
    }

    /** A short, translated reason for a failed backup or restore. */
    fun describe(ctx: Context, e: Throwable): String = when (e) {
        is SyncException -> ctx.getString(e.res)
        is SecureBackup.WrongPasswordException -> ctx.getString(R.string.sync_err_password)
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException ->
            ctx.getString(R.string.sync_err_network)
        is javax.net.ssl.SSLException -> ctx.getString(R.string.sync_err_ssl)
        is IllegalArgumentException -> ctx.getString(R.string.restore_invalid)
        else -> ctx.getString(R.string.error_generic)
    }

    fun hasPassword(ctx: Context) = Secrets.has(ctx, PASSWORD)

    /** True when a destination and a password are set, so a backup can run. */
    fun ready(ctx: Context): Boolean = hasPassword(ctx) && when (target(ctx)) {
        FOLDER -> folder(ctx) != null
        WEBDAV -> webdavUrl(ctx).isNotBlank()
        else -> false
    }

    /** Absolute ISO date and time, e.g. 2026-12-09 14:30, in the phone's time zone. */
    fun formatDate(millis: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }.format(Date(millis))

    /** File name for a folder backup; sorts by time. */
    fun fileName(millis: Long, zone: TimeZone = TimeZone.getDefault()): String =
        PREFIX + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).apply { timeZone = zone }.format(Date(millis)) + EXT

    fun isBackupName(name: String) = name.startsWith(PREFIX) && name.endsWith(EXT)

    // ---- Back up and restore ----

    /** Encrypts and sends a full backup to the chosen destination. Records the outcome. */
    fun backupNow(ctx: Context) {
        try {
            val password = Secrets.get(ctx, PASSWORD) ?: throw SyncException(R.string.sync_err_no_password)
            when (target(ctx)) {
                FOLDER -> {
                    val tree = folder(ctx) ?: throw SyncException(R.string.sync_err_no_destination)
                    val doc = createInFolder(ctx, tree, fileName(System.currentTimeMillis()))
                    ctx.contentResolver.openOutputStream(doc, "w")?.use { out ->
                        SecureBackup.encrypt(NonClosing(out), password).use { Backup.write(ctx, NonClosing(it)) }
                    } ?: throw SyncException(R.string.sync_err_folder)
                    prune(ctx, tree)
                }
                WEBDAV -> {
                    // Encrypt to a temporary file first, so the upload knows its size and a failed
                    // upload never leaves a half-written backup on the server.
                    val tmp = File(ctx.cacheDir, "sync-upload$EXT")
                    try {
                        tmp.outputStream().use { out ->
                            SecureBackup.encrypt(NonClosing(out), password).use { Backup.write(ctx, NonClosing(it)) }
                        }
                        webdavPut(ctx, tmp)
                    } finally {
                        tmp.delete()
                    }
                }
                else -> throw SyncException(R.string.sync_err_no_destination)
            }
            setResult(ctx, true)
        } catch (e: Exception) {
            setResult(ctx, false, describe(ctx, e))
            throw e
        }
    }

    /** Restores the newest backup at the destination. Returns how many scans were added. */
    fun restoreLatest(ctx: Context, password: String): Int {
        val source: InputStream = when (target(ctx)) {
            FOLDER -> {
                val tree = folder(ctx) ?: throw SyncException(R.string.sync_err_no_destination)
                val newest = listFolder(ctx, tree).maxByOrNull { it.first }?.second
                    ?: throw SyncException(R.string.sync_err_no_backup)
                ctx.contentResolver.openInputStream(newest) ?: throw SyncException(R.string.sync_err_folder)
            }
            WEBDAV -> webdavGet(ctx)
            else -> throw SyncException(R.string.sync_err_no_destination)
        }
        return source.use { restoreFrom(ctx, it, password) }
    }

    /** Restores from an encrypted stream (also used by the local Restore when it gets an encrypted file). */
    fun restoreFrom(ctx: Context, input: InputStream, password: String): Int =
        Backup.restore(ctx, SecureBackup.decrypt(input.buffered(), password))

    /** Keeps the encrypting stream from closing the provider's stream twice; we close it ourselves. */
    private class NonClosing(out: java.io.OutputStream) : java.io.FilterOutputStream(out) {
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun close() = out.flush()
    }

    // ---- Folder (Storage Access Framework) ----

    fun folderName(ctx: Context, tree: Uri): String = try {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        ctx.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: tree.lastPathSegment.orEmpty()
    } catch (_: Exception) {
        tree.lastPathSegment.orEmpty()
    }

    /** (name, document uri) of each ScanX backup in the folder. */
    fun listFolder(ctx: Context, tree: Uri): List<Pair<String, Uri>> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = mutableListOf<Pair<String, Uri>>()
        ctx.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                if (isBackupName(name)) out.add(name to DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)))
            }
        }
        return out
    }

    private fun createInFolder(ctx: Context, tree: Uri, name: String): Uri {
        val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return DocumentsContract.createDocument(ctx.contentResolver, dir, "application/octet-stream", name)
            ?: throw SyncException(R.string.sync_err_folder)
    }

    /** Keeps the [KEEP] newest backups in the folder. */
    private fun prune(ctx: Context, tree: Uri) = try {
        listFolder(ctx, tree).sortedByDescending { it.first }.drop(KEEP).forEach {
            try { DocumentsContract.deleteDocument(ctx.contentResolver, it.second) } catch (_: Exception) {}
        }
    } catch (_: Exception) {
    }

    // ---- WebDAV (HTTPS only) ----

    fun webdavFileUrl(base: String): URL {
        val b = base.trim()
        if (!b.startsWith("https://", ignoreCase = true)) throw SyncException(R.string.sync_err_https)
        return URL(if (b.endsWith("/")) b + WEBDAV_FILE else "$b/$WEBDAV_FILE")
    }

    private fun open(ctx: Context, method: String): HttpURLConnection {
        val conn = webdavFileUrl(webdavUrl(ctx)).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        val user = webdavUser(ctx)
        val pass = Secrets.get(ctx, WEBDAV_PASSWORD).orEmpty()
        if (user.isNotEmpty() || pass.isNotEmpty()) {
            val token = Base64.encodeToString("$user:$pass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            conn.setRequestProperty("Authorization", "Basic $token")
        }
        return conn
    }

    private fun httpError(code: Int) = SyncException(
        when (code) {
            401, 403 -> R.string.sync_err_auth
            404 -> R.string.sync_err_no_backup
            409 -> R.string.sync_err_no_folder
            507 -> R.string.sync_err_full
            else -> R.string.sync_err_server
        }, "HTTP $code"
    )

    private fun webdavPut(ctx: Context, file: File) {
        val conn = open(ctx, "PUT")
        try {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(file.length())
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
            val code = conn.responseCode
            if (code !in 200..299) throw httpError(code)
        } finally {
            conn.disconnect()
        }
    }

    private fun webdavGet(ctx: Context): InputStream {
        val conn = open(ctx, "GET")
        val code = conn.responseCode
        if (code !in 200..299) { conn.disconnect(); throw httpError(code) }
        return object : java.io.FilterInputStream(conn.inputStream) {
            override fun close() { try { super.close() } finally { conn.disconnect() } }
        }
    }

    /** Checks the address and login: OK when the server answers, whether or not a backup is there yet. */
    fun testWebdav(ctx: Context) {
        val conn = open(ctx, "HEAD")
        try {
            val code = conn.responseCode
            if (code != 404 && code !in 200..299) throw httpError(code)
        } finally {
            conn.disconnect()
        }
    }

    // ---- Automatic backup ----

    /** Daily backup with WorkManager while auto backup is on and set up; cancelled otherwise. */
    fun schedule(ctx: Context) {
        try {
            val wm = WorkManager.getInstance(ctx.applicationContext)
            if (!auto(ctx) || !ready(ctx)) {
                wm.cancelUniqueWork(WORK)
                return
            }
            val network = when {
                unmeteredOnly(ctx) -> NetworkType.UNMETERED
                target(ctx) == WEBDAV -> NetworkType.CONNECTED
                else -> NetworkType.NOT_REQUIRED
            }
            val request = PeriodicWorkRequestBuilder<BackupWorker>(1, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(network).setRequiresBatteryNotLow(true).build()
                )
                .build()
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
        } catch (_: Exception) {
        }
    }
}

/** A sync failure with a translated reason. */
class SyncException(val res: Int, detail: String = "") : IOException(detail)

/** The daily automatic backup. Retries later on network errors; never shows anything. */
class BackupWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result = try {
        if (!Sync.auto(applicationContext) || !Sync.ready(applicationContext)) Result.success()
        else {
            Sync.backupNow(applicationContext)
            Result.success()
        }
    } catch (e: java.io.IOException) {
        if (runAttemptCount < 3) Result.retry() else Result.failure()
    } catch (e: Throwable) {
        Result.failure()
    }
}
