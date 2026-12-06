package com.scanx.app

import android.content.Context
import java.io.File

/** Recycle bin: deleted scans wait in filesDir/trash for 30 days and can be restored. Disk work: off the main thread. */
object Trash {
    const val DAYS = 30
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val STAMP = "deleted_at"

    class Item(val scan: Scan, val deletedAt: Long) {
        val daysLeft get() = (DAYS - ((System.currentTimeMillis() - deletedAt) / DAY_MS).toInt()).coerceAtLeast(0)
    }

    fun root(ctx: Context) = File(ctx.filesDir, "trash").apply { mkdirs() }

    fun move(ctx: Context, scan: Scan) {
        val dest = File(root(ctx), scan.id)
        dest.deleteRecursively()
        File(scan.dir, STAMP).writeText(System.currentTimeMillis().toString())
        if (!scan.dir.renameTo(dest)) {
            scan.dir.copyRecursively(dest, overwrite = true)
            scan.dir.deleteRecursively()
        }
    }

    private fun stamp(dir: File) = try {
        File(dir, STAMP).readText().trim().toLong()
    } catch (e: Exception) {
        dir.lastModified()
    }

    fun list(ctx: Context): List<Item> =
        root(ctx).listFiles()?.mapNotNull { d -> if (d.isDirectory) ScanStore.read(d)?.let { Item(it, stamp(d)) } else null }
            ?.sortedByDescending { it.deletedAt }.orEmpty()

    /** Puts the scan back into history; returns the restored scan. */
    fun restore(ctx: Context, scan: Scan): Scan? {
        File(scan.dir, STAMP).delete()
        var dest = File(File(ctx.filesDir, "scans").apply { mkdirs() }, scan.id)
        if (dest.exists()) {
            dest = ScanStore.newDir(ctx).second
            dest.delete()
        }
        if (!scan.dir.renameTo(dest)) {
            scan.dir.copyRecursively(dest, overwrite = true)
            scan.dir.deleteRecursively()
        }
        return ScanStore.read(dest)
    }

    fun purge(scan: Scan) {
        scan.dir.deleteRecursively()
    }

    /** Removes scans that have been in the bin for more than 30 days. */
    fun purgeExpired(ctx: Context) {
        val cutoff = System.currentTimeMillis() - DAYS * DAY_MS
        root(ctx).listFiles()?.forEach { if (stamp(it) < cutoff) it.deleteRecursively() }
    }

    fun empty(ctx: Context) {
        root(ctx).listFiles()?.forEach { it.deleteRecursively() }
    }
}

/** How much space ScanX uses, and a clean-up that keeps every scan in history. */
object Storage {
    class Report(
        val scans: Long, val scanCount: Int, val trash: Long, val temp: Long, val backups: Long,
        val largest: List<Pair<Scan, Long>>
    ) {
        val cleanable get() = trash + temp + backups
    }

    fun size(f: File): Long = if (f.isDirectory) f.listFiles()?.sumOf { size(it) } ?: 0L else f.length()

    fun report(ctx: Context): Report {
        val scans = ScanStore.list(ctx).map { it to size(it.dir) }
        val backups = scans.sumOf { (s, _) -> size(File(s.dir, "orig")) }
        return Report(
            scans.sumOf { it.second }, scans.size, size(Trash.root(ctx)), size(ctx.cacheDir), backups,
            scans.sortedByDescending { it.second }.take(3)
        )
    }

    /** Empties the recycle bin, temporary files and filter backups. Returns the bytes freed. */
    fun cleanUp(ctx: Context): Long {
        val before = report(ctx).cleanable
        Trash.empty(ctx)
        ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        ScanStore.list(ctx).forEach { File(it.dir, "orig").deleteRecursively() }
        return before - report(ctx).cleanable
    }
}
