package io.nekohasekai.sagernet.utils

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.database.DataStore
import libcore.Libcore
import moe.matsuri.nb4a.utils.Util
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

object AppUpdater {

    private const val RELEASE_URL =
        "https://gitlab.com/api/v4/projects/79797843/releases/permalink/latest"

    data class UpdateInfo(
        val versionName: String,
        val downloadUrl: String,
        val fileName: String
    )

    fun checkUpdate(): UpdateInfo? {
        val client = Libcore.newHttpClient().apply {
            modernTLS()
            trySocks5(DataStore.mixedPort)
        }
        val response = client.newRequest().apply {
            setURL(RELEASE_URL)
        }.execute()
        val release = JSONObject(Util.getStringBox(response.contentString))
        val releaseName = release.getString("name")

        // VERSION_NAME is "1.6.0 (208)" — extract just "1.6.0" for comparison.
        val currentVersion = BuildConfig.VERSION_NAME.substringBefore(" ")
        // Only offer a STRICTLY NEWER release. The release name carries a
        // version like "1.8.3 (353)"; pull out the X.Y.Z and compare numerically
        // so we never prompt to "update" to an older or equal version (e.g. a
        // 1.8.4 dev build must not be offered the latest 1.8.3 release).
        val remoteVersion = Regex("""\d+(\.\d+)+""").find(releaseName)?.value
        if (releaseName.isBlank() || remoteVersion == null ||
            compareVersions(remoteVersion, currentVersion) <= 0
        ) {
            return null
        }

        val deviceAbi = Build.SUPPORTED_ABIS[0]
        val links = release.getJSONObject("assets").getJSONArray("links")
        for (i in 0 until links.length()) {
            val link = links.getJSONObject(i)
            val name = link.getString("name")
            if (name.endsWith(".apk") && name.contains(deviceAbi)) {
                return UpdateInfo(releaseName, link.getString("url"), name)
            }
        }
        return null
    }

    /** Thrown when [downloadApk]'s ``shouldAbort`` fires; the .part file is kept for resume. */
    class DownloadCancelledException : Exception("download cancelled")

    /**
     * Download the APK through sing-box's mixed inbound so the phone can
     * reach gitlab.com through the Yggdrasil overlay (our own UID bypasses
     * our own VPN otherwise). [onProgress] is invoked on every write —
     * ``total`` is ``-1`` when the server didn't send Content-Length.
     *
     * Resumable: data lands in ``<fileName>.part`` and an interrupted attempt
     * continues from that offset via a Range request (falling back to a full
     * restart when the server answers 200/416). The .part is renamed to the
     * final name only after the byte count checks out, so an existing final
     * file is always a completed download. [shouldAbort] is polled in the read
     * loop; returning true aborts with [DownloadCancelledException], keeping
     * the .part for the next attempt.
     */
    fun downloadApk(
        context: Context,
        info: UpdateInfo,
        shouldAbort: () -> Boolean = { false },
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): File {
        val finalFile = File(context.cacheDir, info.fileName)
        val partFile = File(context.cacheDir, info.fileName + PART_SUFFIX)
        val etagFile = File(context.cacheDir, info.fileName + ETAG_SUFFIX)

        cleanupApkCache(context, keep = info.fileName)

        // A final file only ever appears via the verified rename below, but it
        // may predate that guarantee — trust it only if it parses as an APK.
        if (finalFile.exists()) {
            if (context.packageManager.getPackageArchiveInfo(finalFile.path, 0) != null) {
                onProgress(finalFile.length(), finalFile.length())
                return finalFile
            }
            finalFile.delete()
        }

        var retriedFromScratch = false
        while (true) {
            val offset = if (partFile.exists()) partFile.length() else 0L
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", DataStore.mixedPort))
            val conn = URL(info.downloadUrl).openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            if (offset > 0) {
                conn.setRequestProperty("Range", "bytes=$offset-")
                // If-Range guards against the asset changing between attempts;
                // weak validators are not allowed with If-Range.
                val etag = runCatching { etagFile.readText().trim() }.getOrNull()
                if (!etag.isNullOrEmpty() && !etag.startsWith("W/")) {
                    conn.setRequestProperty("If-Range", etag)
                }
            }
            try {
                val code = conn.responseCode
                val resume: Boolean
                val total: Long
                when {
                    code == 206 -> {
                        resume = true
                        // Content-Range: bytes <from>-<to>/<total>
                        total = conn.getHeaderField("Content-Range")
                            ?.substringAfterLast('/')?.toLongOrNull()
                            ?: conn.contentLengthLong.let { if (it >= 0) it + offset else -1L }
                    }
                    code == 416 && !retriedFromScratch -> {
                        // Our .part is out of sync with the server — start over.
                        retriedFromScratch = true
                        partFile.delete()
                        etagFile.delete()
                        continue
                    }
                    code in 200..299 -> {
                        resume = false
                        total = conn.contentLengthLong
                    }
                    else -> throw java.io.IOException("HTTP $code")
                }
                if (!resume) {
                    conn.getHeaderField("ETag")?.let { runCatching { etagFile.writeText(it) } }
                        ?: etagFile.delete()
                }
                var downloaded = if (resume) offset else 0L
                conn.inputStream.use { input ->
                    java.io.FileOutputStream(partFile, resume).use { output ->
                        val buf = ByteArray(64 * 1024)
                        onProgress(downloaded, total)
                        while (true) {
                            if (shouldAbort()) throw DownloadCancelledException()
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }
                if (total > 0 && downloaded != total) {
                    // Keep the .part — the next attempt resumes from here.
                    throw java.io.IOException("truncated: $downloaded of $total bytes")
                }
                etagFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw java.io.IOException("failed to move ${partFile.name} into place")
                }
                return finalFile
            } finally {
                conn.disconnect()
            }
        }
    }

    private const val PART_SUFFIX = ".part"
    private const val ETAG_SUFFIX = ".etag"
    private val APK_ARTIFACT = Regex("""^CulturaVPN-.+\.apk(\.part|\.etag)?$""")
    private val APK_VERSION_CODE = Regex("""^CulturaVPN-\d[\d.]*-(\d+)-""")

    /** Drop everything downloaded for [info] — a user-confirmed cancel, not a pause. */
    fun discardDownload(context: Context, info: UpdateInfo) {
        File(context.cacheDir, info.fileName).delete()
        File(context.cacheDir, info.fileName + PART_SUFFIX).delete()
        File(context.cacheDir, info.fileName + ETAG_SUFFIX).delete()
    }

    /**
     * Delete cached updater artifacts (apk/.part/.etag) except [keep]'s.
     * With ``keep = null`` only artifacts of the running or older versions are
     * removed (by the VERSION_CODE embedded in the file name), so a fresher
     * pending download survives an app restart and can still resume.
     */
    fun cleanupApkCache(context: Context, keep: String? = null) {
        val files = context.cacheDir.listFiles() ?: return
        for (f in files) {
            if (!APK_ARTIFACT.matches(f.name)) continue
            val base = f.name.removeSuffix(PART_SUFFIX).removeSuffix(ETAG_SUFFIX)
            if (keep != null) {
                if (base != keep) f.delete()
            } else {
                val vc = APK_VERSION_CODE.find(base)?.groupValues?.get(1)?.toIntOrNull()
                if (vc != null && vc <= BuildConfig.VERSION_CODE) f.delete()
            }
        }
    }

    /** Returns >0 if a>b, <0 if a<b, 0 if equal. Compares dotted numeric versions. */
    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va - vb
        }
        return 0
    }

    fun installApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.cache", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
