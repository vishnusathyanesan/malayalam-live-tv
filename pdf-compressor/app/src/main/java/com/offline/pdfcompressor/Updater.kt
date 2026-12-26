package com.offline.pdfcompressor

import android.content.Context
import android.content.Intent
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A published build of this app. */
data class ReleaseInfo(val versionCode: Int, val versionName: String, val apkUrl: String) {
    companion object {
        private val TITLE = Regex("""PDF Compressor (\d+\.\d+\.(\d+))""")

        /**
         * Reads GitHub's description of the release. Its title is "PDF Compressor 1.1.7", where the
         * last number is the CI run number and also the APK's versionCode.
         */
        fun fromJson(text: String): ReleaseInfo? {
            val json = JSONObject(text)
            val (name, code) = TITLE.matchEntire(json.getString("name"))?.destructured ?: return null
            val assets = json.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
            return ReleaseInfo(code.toIntOrNull() ?: return null, name, apk.getString("browser_download_url"))
        }
    }
}

/**
 * Checks GitHub for a newer build, downloads it and hands it to the system installer. This is the
 * only part of the app that uses the network, and it sends nothing about the user or their PDFs.
 */
class Updater(private val context: Context) {

    /** The published build if it is newer than this one, otherwise null. Throws when offline. */
    suspend fun availableUpdate(): ReleaseInfo? = withContext(Dispatchers.IO) {
        val connection = connect(releaseUrl)
        try {
            ReleaseInfo.fromJson(connection.inputStream.use { it.readBytes().decodeToString() })
        } finally {
            connection.disconnect()
        }?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
    }

    suspend fun download(release: ReleaseInfo, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val target = File(File(context.cacheDir, "updates").apply { mkdirs() }, "PdfCompressor.apk")
        val connection = connect(release.apkUrl)
        try {
            val total = connection.contentLengthLong
            var done = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (total > 0) onProgress((done * 100 / total).toInt())
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("The download was cut off")
        } finally {
            connection.disconnect()
        }
        target
    }

    /** Android asks the user to confirm, and only accepts an APK signed with this app's key. */
    fun installIntent(apk: File): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(
                FileProvider.getUriForFile(context, "${context.packageName}.files", apk),
                "application/vnd.android.package-archive",
            )
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun connect(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        // The default one names the phone's model.
        connection.setRequestProperty("User-Agent", "PdfCompressor")
        val status = connection.responseCode
        if (status != HttpURLConnection.HTTP_OK) {
            connection.disconnect()
            throw IOException("HTTP $status")
        }
        return connection
    }

    companion object {
        /**
         * Not "releases/latest": that one belongs to Malayalam Live TV, which shares the repository
         * and finds its own updates there. The workflow keeps replacing the APK in this release.
         */
        @VisibleForTesting
        internal var releaseUrl =
            "https://api.github.com/repos/vishnusathyanesan/malayalam-live-tv/releases/tags/pdf-compressor"
    }
}
