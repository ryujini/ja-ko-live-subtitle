package com.ryujini.jakolivesubtitle

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * v1.3.4: 업데이트 APK 를 앱 전용 폴더(`cacheDir/updates`)로 내려받습니다.
 *
 * [UpdateService] 가 포그라운드에서 이 함수를 돌리므로 다른 앱으로 가거나 화면이 꺼져도
 * 계속됩니다. 받는 도중에는 `.part` 파일에 쓰고, 끝까지 받았을 때만 `.apk` 로 이름을 바꿉니다.
 * 중간에 끊기면 다음 시도에서 `.part` 나머지만 이어 받습니다(Range 요청).
 *
 * 진행률 계산과 파일 이름 정리만 따로 떼어 두어 JVM 단위 테스트로 확인할 수 있습니다.
 */
object UpdateDownloader {

    private const val TAG = "UpdateDownloader"
    private const val FOLDER = "updates"

    sealed class Result {
        data class Done(val apk: File) : Result()
        data class Failed(val message: String) : Result()
        object Cancelled : Result()
    }

    /** 0..100. 전체 크기를 모르면 0. */
    fun percentOf(copied: Long, total: Long): Int {
        if (total <= 0L) return 0
        return ((copied.coerceAtLeast(0L) * 100L) / total).toInt().coerceIn(0, 100)
    }

    /** 릴리스 파일 이름을 그대로 쓰지 않고, 경로를 벗어나는 글자를 걷어 냅니다. */
    fun safeName(raw: String, fallback: String): String {
        val name = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = name.filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
        if (cleaned.isBlank() || !cleaned.endsWith(".apk", ignoreCase = true)) return fallback
        return cleaned
    }

    fun folder(context: Context): File = File(context.cacheDir, FOLDER).apply { mkdirs() }

    fun cachedApk(context: Context, release: UpdateChecker.Release): File? {
        val name = safeName(release.assetName, "update.apk")
        val file = File(folder(context), name)
        return if (file.isFile && file.length() > 0L) file else null
    }

    /**
     * 내려받습니다. [onProgress] 는 0..100 (크기를 모르면 -1) 로 자주 불립니다.
     * [isCancelled] 가 true 가 되면 즉시 멈추고 [Result.Cancelled] 를 돌려줍니다.
     */
    fun fetch(
        context: Context,
        release: UpdateChecker.Release,
        isCancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {}
    ): Result {
        // v1.5.0: 인터넷을 꺼 두었으면 서버에 접속하지 않습니다(이미 받아 둔 파일은 위에서 끝남).
        if (!Prefs.internetAllowed(context)) {
            return Result.Failed("외부 인터넷 연결이 꺼져 있어 내려받지 않았습니다")
        }
        val name = safeName(release.assetName, "update.apk")
        val dir = folder(context)
        val target = File(dir, name)
        val part = File(dir, "$name.part")

        if (target.isFile && release.assetBytes > 0 && target.length() == release.assetBytes) {
            onProgress(100)
            return Result.Done(target)
        }
        if (release.assetBytes > 0 && part.isFile && part.length() > release.assetBytes) {
            part.delete()
        }
        var have = if (part.isFile) part.length() else 0L
        if (release.assetBytes > 0 && have == release.assetBytes) {
            if (part.renameTo(target)) {
                onProgress(100)
                return Result.Done(target)
            }
            have = 0L
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(release.assetUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JaKoLiveSubtitle/${BuildConfig.VERSION_NAME}")
                if (have > 0L) setRequestProperty("Range", "bytes=$have-")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                // 서버가 이어 받기를 무시하고 처음부터 보냈습니다.
                have = 0L
            } else if (code != HttpURLConnection.HTTP_PARTIAL) {
                Log.e(TAG, "download http $code")
                return Result.Failed("서버 응답 ${code}")
            }
            val total = if (release.assetBytes > 0L) release.assetBytes
            else conn.contentLengthLong + have
            var lastPercent = -1
            conn.inputStream.use { input ->
                FileOutputStream(part, have > 0L).use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var copied = have
                    while (true) {
                        if (isCancelled()) {
                            out.flush()
                            return Result.Cancelled
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        val percent = percentOf(copied, total)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(if (total > 0L) percent else -1)
                        }
                    }
                    out.flush()
                    // 받은 양이 릴리스 정보와 다르면 잘린 파일입니다. 다음에 이어 받습니다.
                    if (release.assetBytes > 0L && copied < release.assetBytes) {
                        Log.w(TAG, "incomplete download $copied / ${release.assetBytes}")
                        return Result.Failed("내려받기가 중간에 끊겼습니다")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "download failed", e)
            val why = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            return Result.Failed(why)
        } finally {
            conn?.disconnect()
        }
        if (target.isFile) target.delete()
        if (!part.renameTo(target)) {
            return Result.Failed("파일을 저장하지 못했습니다")
        }
        onProgress(100)
        return Result.Done(target)
    }
}
