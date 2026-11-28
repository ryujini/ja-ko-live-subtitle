package com.ryujini.jakolivesubtitle

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Downloads and unpacks the small Japanese Vosk model (~48MB) into app internal storage
 * on first use. Afterwards everything runs offline.
 */
object ModelStore {

    private const val TAG = "ModelStore"
    private const val ZIP_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip"
    private const val MIN_ZIP_BYTES = 1_000_000L

    fun modelDir(context: Context): File = File(context.filesDir, "vosk-model-ja")

    fun isReady(context: Context): Boolean = isReadyDir(modelDir(context))

    private fun isReadyDir(dir: File): Boolean =
        File(dir, "conf").isDirectory && File(dir, "am").isDirectory

    /**
     * @param onProgress percent 0..100 while downloading, -1 when unpacking.
     * @return the model directory, or null on failure.
     */
    fun ensureModel(context: Context, onProgress: (Int) -> Unit): File? {
        val dir = modelDir(context)
        if (isReadyDir(dir)) return dir

        val cacheRoot = File(context.cacheDir, "vosk").apply { mkdirs() }
        val zip = File(cacheRoot, "vosk-model-small-ja-0.22.zip")

        if (!zip.exists() || zip.length() < MIN_ZIP_BYTES) {
            if (!download(ZIP_URL, zip, onProgress)) {
                Log.e(TAG, "model download failed")
                return null
            }
        }

        onProgress(-1)
        val unpackRoot = File(cacheRoot, "unpack")
        unpackRoot.deleteRecursively()
        unpackRoot.mkdirs()
        if (!unzip(zip, unpackRoot)) {
            Log.e(TAG, "model unzip failed")
            return null
        }

        val inner = unpackRoot.listFiles()?.firstOrNull { it.isDirectory } ?: unpackRoot
        dir.deleteRecursively()
        val moved = if (inner == unpackRoot) {
            copyDir(inner, dir)
        } else {
            inner.renameTo(dir)
        }
        if (!moved) {
            copyDir(inner, dir)
        }
        zip.delete()
        unpackRoot.deleteRecursively()

        return if (isReadyDir(dir)) dir else null
    }

    private fun copyDir(from: File, to: File): Boolean = try {
        to.mkdirs()
        from.copyRecursively(to, overwrite = true)
        true
    } catch (e: Exception) {
        Log.e(TAG, "copy failed", e)
        false
    }

    private fun download(url: String, target: File, onProgress: (Int) -> Unit): Boolean {
        var conn: HttpURLConnection? = null
        var ok = false
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JaKoLiveSubtitle/1.0")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.e(TAG, "http $code for $url")
                return false
            }
            val total = conn.contentLengthLong
            val tmp = File(target.parentFile, target.name + ".part")
            var copied = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, read)
                        copied += read
                        if (total > 0) {
                            val pct = ((copied * 100) / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (copied < MIN_ZIP_BYTES) {
                Log.e(TAG, "downloaded file too small: $copied")
                tmp.delete()
                return false
            }
            ok = tmp.renameTo(target)
            if (!ok) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
                ok = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "download error", e)
            target.delete()
            ok = false
        } finally {
            conn?.disconnect()
        }
        return ok
    }

    private fun unzip(zip: File, dest: File): Boolean = try {
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                if (name.isNotBlank()) {
                    val outFile = File(dest, name)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out -> zis.copyTo(out) }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "unzip error", e)
        false
    }
}
