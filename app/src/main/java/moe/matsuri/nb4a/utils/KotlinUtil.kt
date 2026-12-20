package moe.matsuri.nb4a.utils

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.Drawable
import androidx.appcompat.content.res.AppCompatResources
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import java.io.File

// SagerNet Class

const val KB = 1024L
const val MB = KB * 1024
const val GB = MB * 1024

fun SagerNet.cleanWebview() {
    var pathToClean = "app_webview"
    if (isBgProcess) pathToClean += "_$process"
    try {
        val dataDir = filesDir.parentFile!!
        File(dataDir, "$pathToClean/BrowserMetrics").recreate(true)
        File(dataDir, "$pathToClean/BrowserMetrics-spare.pma").recreate(false)
    } catch (e: Exception) {
        Logs.e(e)
    }
}

/**
 * Best-effort cleanup of stuff that historically grew unbounded inside the
 * cache dir:
 *
 * - The legacy ``neko.log`` left over after the rename to ``simbabox.log``
 *   (we used to migrate by rename, which only fired on first install).
 * - sing-box's own rotation directory ``cache/log/`` keeps every old log
 *   file forever; trim to the newest 5 normal logs and 3 crash logs.
 * - Cached APKs from previous in-app updates older than 14 days.
 *
 * Logged but not propagated — startup must never fail because of cleanup.
 */
fun SagerNet.cleanStaleCache() {
    try {
        val legacy = File(cacheDir, "neko.log")
        if (legacy.isFile) {
            val migrated = File(cacheDir, "simbabox.log")
            if (migrated.isFile) legacy.delete()
        }
    } catch (e: Exception) {
        Logs.w("cleanStaleCache: legacy log: ${e.message}")
    }
    try {
        val logDir = File(cacheDir, "log")
        if (logDir.isDirectory) {
            val files = logDir.listFiles().orEmpty().filter { it.isFile }
            val (crashes, normal) = files.partition { it.name.contains("Crash") }
            fun keepNewest(list: List<File>, keep: Int) {
                list.sortedByDescending { it.lastModified() }
                    .drop(keep)
                    .forEach { runCatching { it.delete() } }
            }
            keepNewest(normal, keep = 5)
            keepNewest(crashes, keep = 3)
        }
    } catch (e: Exception) {
        Logs.w("cleanStaleCache: log dir: ${e.message}")
    }
    try {
        val cutoffMs = System.currentTimeMillis() - 14L * 24 * 3600 * 1000
        cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".apk") && f.lastModified() < cutoffMs) {
                runCatching { f.delete() }
            }
        }
    } catch (e: Exception) {
        Logs.w("cleanStaleCache: stale APKs: ${e.message}")
    }
}

fun File.recreate(dir: Boolean) {
    if (parentFile?.isDirectory != true) return
    if (dir && !isFile) {
        if (exists()) deleteRecursively()
        createNewFile()
    } else if (!dir && !isDirectory) {
        if (exists()) delete()
        mkdir()
    }
}

// Context utils

@SuppressLint("DiscouragedApi")
fun Context.getDrawableByName(name: String?): Drawable? {
    val resourceId: Int = resources.getIdentifier(name, "drawable", packageName)
    return AppCompatResources.getDrawable(this, resourceId)
}

// Traffic display

fun Long.toBytesString(): String {
    val size = this.toDouble()
    return when {
        this >= GB -> String.format("%.2f GiB", size / GB)
        this >= MB -> String.format("%.2f MiB", size / MB)
        this >= KB -> String.format("%.2f KiB", size / KB)
        else -> "$this Bytes"
    }
}

// List

fun String.listByLineOrComma(): List<String> {
    return this.split(",","\n").map { it.trim() }.filter { it.isNotEmpty() }
}
