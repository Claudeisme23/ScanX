package com.scanx.app

import android.content.Context
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * One zip with every scan, the saved signature and the expense list, to move to a new phone.
 * Restoring adds what's missing and never overwrites scans already on this phone.
 */
object Backup {
    private const val MARKER = "scanx-backup.txt"

    fun write(ctx: Context, out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MARKER))
            zip.write("ScanX backup v1".toByteArray())
            zip.closeEntry()
            val root = ctx.filesDir
            listOf(File(root, "scans"), File(root, "notes"), File(root, "signature.png"), File(root, "expenses.json"), File(root, "vocab.json"))
                .filter { it.exists() }
                .forEach { addTree(zip, root, it) }
        }
    }

    private fun addTree(zip: ZipOutputStream, root: File, f: File) {
        if (f.isDirectory) {
            f.listFiles()?.forEach { addTree(zip, root, it) }
            return
        }
        if (f.name.endsWith(".tmp")) return
        zip.putNextEntry(ZipEntry(f.relativeTo(root).invariantSeparatorsPath))
        f.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    /** Returns how many scans were added. Throws if the file isn't a ScanX backup. */
    fun restore(ctx: Context, input: InputStream): Int {
        val staging = File(ctx.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
        try {
            var valid = false
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == MARKER) valid = true
                    val target = File(staging, entry.name)
                    // Refuse paths that escape the staging folder.
                    if (!target.canonicalPath.startsWith(staging.canonicalPath + File.separator)) continue
                    if (entry.isDirectory) { target.mkdirs(); continue }
                    target.parentFile?.mkdirs()
                    target.outputStream().use { zip.copyTo(it) }
                }
            }
            if (!valid) throw IllegalArgumentException("Not a ScanX backup")

            var added = 0
            val scansDir = File(ctx.filesDir, "scans").apply { mkdirs() }
            File(staging, "scans").listFiles()?.forEach { dir ->
                val dest = File(scansDir, dir.name)
                if (dir.isDirectory && File(dir, "meta.json").exists() && !dest.exists()) {
                    if (!dir.renameTo(dest)) { dir.copyRecursively(dest); }
                    added++
                }
            }
            File(staging, "notes").takeIf { it.isDirectory }?.let { NoteStore.merge(ctx, it) }
            val sig = File(staging, "signature.png")
            val mySig = File(ctx.filesDir, "signature.png")
            if (sig.exists() && !mySig.exists()) sig.copyTo(mySig)
            File(staging, "expenses.json").takeIf { it.exists() }?.let {
                ExpenseStore.merge(ctx, ExpenseStore.parse(it.readText()))
            }
            File(staging, "vocab.json").takeIf { it.exists() }?.let { f ->
                val mine = File(ctx.filesDir, "vocab.json")
                if (!mine.exists()) f.copyTo(mine)
            }
            return added
        } finally {
            staging.deleteRecursively()
        }
    }
}
