package com.asjath.atlas

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Self-updater: checks GitHub Releases and installs the newer APK in-app. */
object Updater {

    private const val REPO = "asjathahamadd-ship-it/atlas"
    private const val CONFIG_URL = "https://raw.githubusercontent.com/$REPO/main/config.json"

    data class Release(val number: Long, val name: String, val apkUrl: String)

    fun currentVersion(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 20_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        try {
            if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    /** Returns the newer release, or null if Atlas is up to date. */
    suspend fun check(ctx: Context): Release? = withContext(Dispatchers.IO) {
        val j = JSONObject(get("https://api.github.com/repos/$REPO/releases/latest"))
        val num = j.optString("tag_name").substringAfterLast('.').toLongOrNull() ?: return@withContext null
        val assets = j.optJSONArray("assets") ?: return@withContext null
        var url: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url")
        }
        if (url == null || num <= currentVersion(ctx)) null
        else Release(num, j.optString("name", "Atlas 1.$num"), url)
    }

    /** Remote settings (e.g. AI model names) so they can change without reinstalling. */
    suspend fun fetchConfig(): JSONObject? = withContext(Dispatchers.IO) {
        try { JSONObject(get(CONFIG_URL)) } catch (e: Exception) { null }
    }

    suspend fun download(ctx: Context, r: Release, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val out = File(ctx.cacheDir, "Atlas-update.apk")
        val c = URL(r.apkUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        try {
            if (c.responseCode !in 200..299) throw Exception("Download failed (HTTP ${c.responseCode})")
            val total = c.contentLengthLong
            c.inputStream.use { ins ->
                out.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = ins.read(buf); if (n <= 0) break
                        os.write(buf, 0, n); done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
        } finally { c.disconnect() }
        out
    }

    /** True if Android already lets Atlas install updates; otherwise opens the permission page. */
    fun ensureInstallAllowed(ctx: Context): Boolean {
        if (ctx.packageManager.canRequestPackageInstalls()) return true
        ctx.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
        )
        return false
    }

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
