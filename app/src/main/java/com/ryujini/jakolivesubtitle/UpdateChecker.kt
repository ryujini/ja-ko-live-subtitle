package com.ryujini.jakolivesubtitle

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app update: asks GitHub for the newest release of this repository, downloads its APK and
 * hands it to the Android package installer (through [FileProvider], because a file:// URI is
 * not allowed since Android 7 and the installer runs as another process).
 *
 * Everything that decides *what* the newest version is ([parseRelease], [isNewer], [pickAsset])
 * is a pure function so it is covered by JVM unit tests; only the network and the installer
 * touch Android.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val API_LATEST =
        "https://api.github.com/repos/ryujini/ja-ko-live-subtitle/releases/latest"
    private const val APK_MIME = "application/vnd.android.package-archive"

    /** The newest published release, as far as this app cares. */
    data class Release(
        val tag: String,
        val name: String,
        val notes: String,
        val assetName: String,
        val assetUrl: String,
        val assetBytes: Long
    ) {
        val version: String get() = normalizeVersion(tag)

        fun sizeText(): String = when {
            assetBytes <= 0L -> ""
            assetBytes >= 1024 * 1024 -> "${assetBytes / (1024 * 1024)}MB"
            else -> "${assetBytes / 1024}KB"
        }
    }

    sealed class Result {
        /** No newer release than the running build. */
        data class UpToDate(val current: String) : Result()

        /** A newer APK is waiting. */
        data class Available(val release: Release) : Result()

        /** The check itself failed; the message is ready to show. */
        data class Failed(val message: String) : Result()
    }

    // ------------------------------------------------------------------ pure helpers

    /** `v1.3.2` / `1.3.2` / `1.3.2-beta` -> `1.3.2`. */
    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").takeWhile { it.isDigit() || it == '.' }
            .trim('.')

    /** Compares dotted numbers: 1.3.10 is newer than 1.3.9, 1.4 is newer than 1.3.99. */
    fun isNewer(latest: String, current: String): Boolean {
        val a = normalizeVersion(latest).split('.').map { it.toIntOrNull() ?: 0 }
        val b = normalizeVersion(current).split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val left = a.getOrElse(i) { 0 }
            val right = b.getOrElse(i) { 0 }
            if (left != right) return left > right
        }
        return false
    }

    /** Picks the APK asset of a release; GitHub puts the one uploaded by CI first. */
    fun pickAsset(assets: List<Triple<String, String, Long>>): Triple<String, String, Long>? =
        assets.firstOrNull { it.first.endsWith(".apk", ignoreCase = true) }

    /** Reads `GET /releases/latest` (tag_name, name, body, assets[]). Null when malformed. */
    fun parseRelease(json: String): Release? {
        return try {
            val root = JSONObject(json)
            val assets = ArrayList<Triple<String, String, Long>>()
            val array = root.optJSONArray("assets")
            if (array != null) {
                for (i in 0 until array.length()) {
                    val asset = array.optJSONObject(i) ?: continue
                    assets.add(
                        Triple(
                            asset.optString("name", ""),
                            asset.optString("browser_download_url", ""),
                            asset.optLong("size", 0L)
                        )
                    )
                }
            }
            val apk = pickAsset(assets) ?: return null
            Release(
                tag = root.optString("tag_name", ""),
                name = root.optString("name", ""),
                notes = root.optString("body", ""),
                assetName = apk.first,
                assetUrl = apk.second,
                assetBytes = apk.third
            )
        } catch (e: Exception) {
            // A malformed body is reported as "no release"; the caller shows a short message.
            null
        }
    }

    // ------------------------------------------------------------------ network

    /** Asks GitHub for the latest release and compares it with [currentVersion]. */
    fun check(currentVersion: String): Result {
        val body = try {
            httpGet(API_LATEST)
        } catch (e: Exception) {
            Log.w(TAG, "update check failed", e)
            return Result.Failed("업데이트 확인 실패 — 인터넷 연결을 확인해 주세요")
        }
        val release = parseRelease(body)
            ?: return Result.Failed("릴리스 정보를 읽지 못했습니다")
        if (release.assetUrl.isBlank()) return Result.Failed("릴리스에 APK 가 없습니다")
        return if (isNewer(release.version, currentVersion)) {
            Result.Available(release)
        } else {
            Result.UpToDate(currentVersion)
        }
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "JaKoLiveSubtitle/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IllegalStateException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Downloads the release APK into `cacheDir/updates` (resumes a partial file). Returns the
     * file, or null when the transfer failed.
     */
    fun download(context: Context, release: Release, onProgress: (Int) -> Unit = {}): File? {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, release.assetName.ifBlank { "update.apk" })
        var have = if (target.isFile) target.length() else 0L
        if (release.assetBytes > 0 && have == release.assetBytes) {
            onProgress(100)
            return target
        }
        if (release.assetBytes > 0 && have > release.assetBytes) {
            target.delete()
            have = 0
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(release.assetUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JaKoLiveSubtitle/${BuildConfig.VERSION_NAME}")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                have = 0
            } else if (code != HttpURLConnection.HTTP_PARTIAL) {
                Log.e(TAG, "download http $code")
                return null
            }
            val total = if (release.assetBytes > 0) release.assetBytes else conn.contentLengthLong + have
            conn.inputStream.use { input ->
                FileOutputStream(target, have > 0).use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var copied = have
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        if (total > 0) {
                            val percent = ((copied * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                    out.flush()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "download failed", e)
            return null
        } finally {
            conn?.disconnect()
        }
        if (release.assetBytes > 0 && target.length() < release.assetBytes) {
            Log.w(TAG, "incomplete update download ${target.length()} / ${release.assetBytes}")
            return null
        }
        onProgress(100)
        return target
    }

    // ------------------------------------------------------------------ install

    /** True when this app may hand an APK to the installer (needs the user's one-time consent). */
    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /** Settings screen where the user allows this app to install unknown apps. */
    fun installPermissionIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}")
    )

    /** `ACTION_VIEW` for the downloaded APK, through the app's FileProvider. */
    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
