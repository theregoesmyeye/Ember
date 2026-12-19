package com.lilithivey.ember

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Self-updater. The repo is public, so GitHub Releases is the update
 * server. No account, no token, no store taking a cut of free.
 *
 * Version math, because this is where updaters go to lie: release tags
 * are v<CI run number> (v13, v14, ...) and versionCode is a different,
 * smaller counter (10). Comparing those two directly would "find" an
 * update forever. So CI embeds its own run number into the build
 * (GITHUB_RUN_NUMBER -> BuildConfig.BUILD_RUN, see build.gradle.kts)
 * and we compare tag number against that. The build that produced
 * release v14 knows it IS v14. Local builds embed 0 and fall back to
 * comparing the release date against when this copy was installed.
 */
class Updater(private val context: Context) {

    data class Release(
        val tag: String,
        val run: Int?,
        val notes: String,
        val apkUrl: String,
        val apkSize: Long,
        val publishedAtMs: Long
    )

    private val prefs = context.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)

    var dismissedTag: String?
        get() = prefs.getString("dismissed_tag", null)
        set(v) { prefs.edit().putString("dismissed_tag", v).apply() }

    /** Latest release if it's newer than this install, null if current.
     *  Throws on network/parse failure; caller decides how loud to be.
     *  Launch checks stay silent, manual checks get to complain. */
    suspend fun check(): Release? = withContext(Dispatchers.IO) {
        val conn = URL(LATEST_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        // GitHub's API sulks without a User-Agent. Fine. Have one.
        conn.setRequestProperty("User-Agent", "Ember/${BuildConfig.VERSION_NAME}")
        val code = conn.responseCode
        require(code == 200) { "GitHub said HTTP $code" }
        val body = conn.inputStream.use { it.readBytes() }
        // A releases payload is kilobytes. Megabytes means something
        // else answered, and we don't take updates from strangers.
        require(body.size < 1_000_000) { "Release payload suspiciously large" }
        val json = JSONObject(String(body, Charsets.UTF_8))
        val tag = json.optString("tag_name")
        require(tag.isNotBlank()) { "Release has no tag" }
        val run = tag.removePrefix("v").toIntOrNull()
        val published = parseIso(json.optString("published_at"))
        val assets = json.optJSONArray("assets")
        var apkUrl = ""
        var apkSize = 0L
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (a.optString("name") == APK_ASSET) {
                apkUrl = a.optString("browser_download_url")
                apkSize = a.optLong("size")
            }
        }
        // No APK asset, no update. A release without the app in it is
        // just a press release.
        if (apkUrl.isBlank() || apkSize !in 1_000_000L..300_000_000L) return@withContext null
        val release = Release(tag, run, json.optString("body"), apkUrl, apkSize, published)
        if (isNewer(release)) release else null
    }

    private fun isNewer(release: Release): Boolean {
        val builtRun = BuildConfig.BUILD_RUN
        if (builtRun > 0 && release.run != null) return release.run > builtRun
        // Local/unknown build: a release published after this copy was
        // installed is probably newer. Probably is doing work here,
        // which is why CI builds don't use this path.
        val installedAt = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        return release.publishedAtMs > installedAt && installedAt > 0
    }

    /** Download the APK to cache, verify byte count against the asset
     *  size GitHub advertised, then verify it's actually a newer Ember
     *  before anyone installs anything. Trust, then check the label. */
    suspend fun download(release: Release, onProgress: (Float) -> Unit): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                val dest = File(dir, "ember-${release.tag}.apk")
                if (dest.exists() && dest.length() == release.apkSize) {
                    verifyApk(dest); return@runCatching dest
                }
                val part = File(dir, "ember-${release.tag}.apk.part")
                if (part.exists()) part.delete()
                val conn = URL(release.apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 30_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Ember/${BuildConfig.VERSION_NAME}")
                require(conn.responseCode == 200) { "Download HTTP ${conn.responseCode}" }
                var lastPct = -1
                conn.inputStream.use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(256 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val pct = (done * 100 / release.apkSize).toInt().coerceIn(0, 100)
                            if (pct != lastPct) { lastPct = pct; onProgress(pct / 100f) }
                        }
                    }
                }
                check(part.length() == release.apkSize) {
                    "Download truncated: ${part.length()} of ${release.apkSize} bytes"
                }
                if (dest.exists()) dest.delete()
                check(part.renameTo(dest)) { "Could not finalize update file" }
                verifyApk(dest)
                dest
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }

    private fun verifyApk(file: File) {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(file.absolutePath,
                android.content.pm.PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION") pm.getPackageArchiveInfo(file.absolutePath, 0)
        } ?: error("Downloaded file is not an installable APK")
        check(info.packageName == context.packageName) {
            "APK is for ${info.packageName}, not Ember. Not installing that."
        }
        val newCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        check(newCode > BuildConfig.VERSION_CODE) {
            "APK versionCode $newCode is not newer than installed ${BuildConfig.VERSION_CODE}"
        }
    }

    fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    /** Hand the APK to Android's installer. The user taps through the
     *  system dialog; we never install behind anyone's back. */
    fun install(file: File) {
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** Deep-link to the "allow installs from Ember" toggle. */
    fun openInstallPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private fun parseIso(s: String): Long = runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(s)?.time ?: 0L
    }.getOrDefault(0L)

    companion object {
        const val LATEST_URL =
            "https://api.github.com/repos/theregoesmyeye/Ember/releases/latest"
        const val APK_ASSET = "app-release.apk"
    }
}
