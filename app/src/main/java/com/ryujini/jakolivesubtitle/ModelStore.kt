package com.ryujini.jakolivesubtitle

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads the key-free high-performance Japanese speech model into app internal storage
 * on first use: Sherpa-ONNX **SenseVoiceSmall (int8)** plus its token table, and the small
 * Silero VAD model that cuts the drama's audio into speech segments.
 *
 * After the first download everything runs on the phone, offline, with no API key.
 * Files are fetched from the official sherpa-onnx Hugging Face repository.
 */
object ModelStore {

    private const val TAG = "ModelStore"
    private const val HF_BASE =
        "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"

    const val MODEL_FILE = "model.int8.onnx"
    const val TOKENS_FILE = "tokens.txt"
    const val VAD_FILE = "silero_vad.onnx"

    private const val MODEL_URL = "$HF_BASE/$MODEL_FILE"
    private const val TOKENS_URL = "$HF_BASE/$TOKENS_FILE"

    /** Exact sizes of the published files, used for download progress and integrity. */
    const val MODEL_BYTES = 239_233_841L
    const val TOKENS_BYTES = 315_894L
    private const val MIN_TOKENS_BYTES = 100_000L
    private const val MIN_VAD_BYTES = 100_000L

    /** Silero VAD ships inside the APK (≈630 KB) and is copied next to the model. */
    const val VAD_ASSET = "silero_vad.onnx"

    fun modelDir(context: Context): File = File(context.filesDir, "sense-voice")

    fun modelPath(context: Context): File = File(modelDir(context), MODEL_FILE)

    fun tokensPath(context: Context): File = File(modelDir(context), TOKENS_FILE)

    fun vadPath(context: Context): File = File(modelDir(context), VAD_FILE)

    /**
     * Only the small Silero VAD model (bundled in the APK, ≈630 KB), for the Gemini live
     * engine: it needs speech detection but not the 239 MB recognizer.
     */
    fun ensureVadModel(context: Context): File? {
        val dir = modelDir(context)
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.e(TAG, "cannot create model dir $dir")
            return null
        }
        if (!copyAsset(context, VAD_ASSET, vadPath(context))) {
            Log.e(TAG, "cannot prepare VAD model")
            return null
        }
        return vadPath(context)
    }

    /** True once the big model and the token table are completely on the phone. */
    fun isReady(context: Context): Boolean {
        val model = modelPath(context)
        val tokens = tokensPath(context)
        return model.isFile && model.length() >= MODEL_BYTES - 4096 &&
            tokens.isFile && tokens.length() >= MIN_TOKENS_BYTES
    }

    /** Progress always says how big the download is, so the user knows what to expect. */
    fun downloadSummary(): String = "약 " + (MODEL_BYTES / (1024 * 1024)) + "MB"

    /**
     * Makes sure the model directory holds the recognizer model, its tokens and the VAD model.
     *
     * @param onProgress percent 0..100 while downloading the big model, -1 when finishing up.
     * @return the model directory, or null on failure.
     */
    fun ensureModel(context: Context, onProgress: (Int) -> Unit): File? {
        // v1.5.0: '외부 인터넷 연결 허용'이 꺼져 있으면 내려받지 않습니다. 이미 폰에 다 받아
        // 둔 모델은 인터넷 없이 그대로 씁니다.
        if (!InternetGate.mayDownload(InternetGate.allowed(context), isReady(context))) {
            Log.w(TAG, "internet disabled and model not on the phone")
            return null
        }
        val dir = modelDir(context)
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.e(TAG, "cannot create model dir $dir")
            return null
        }

        if (!copyAsset(context, VAD_ASSET, vadPath(context))) {
            Log.e(TAG, "cannot prepare VAD model")
            return null
        }

        val model = modelPath(context)
        if (model.length() < MODEL_BYTES - 4096) {
            if (!fetch(MODEL_URL, model, MODEL_BYTES, onProgress)) {
                Log.e(TAG, "model download failed")
                return null
            }
        }

        val tokens = tokensPath(context)
        if (tokens.length() < MIN_TOKENS_BYTES) {
            if (!fetch(TOKENS_URL, tokens, TOKENS_BYTES, null)) {
                Log.e(TAG, "tokens download failed")
                return null
            }
        }

        onProgress(-1)
        return if (isReady(context)) dir else null
    }

    private fun copyAsset(context: Context, name: String, target: File): Boolean {
        if (target.isFile && target.length() >= MIN_VAD_BYTES) return true
        return try {
            context.assets.open(name).use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out, 64 * 1024) }
            }
            target.length() >= MIN_VAD_BYTES
        } catch (e: Exception) {
            Log.e(TAG, "asset copy failed: $name", e)
            false
        }
    }

    /**
     * Downloads [url] to [target], resuming a partial file when the server supports it.
     * The file is kept when a transfer breaks so the next attempt continues where it stopped.
     */
    private fun fetch(
        url: String,
        target: File,
        expectedBytes: Long,
        onProgress: ((Int) -> Unit)?
    ): Boolean {
        var have = if (target.isFile) target.length() else 0L
        if (expectedBytes > 0 && have == expectedBytes) return true
        if (expectedBytes > 0 && have > expectedBytes) {
            target.delete()
            have = 0
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JaKoLiveSubtitle/1.2")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                // Server ignored the range request: start the file over.
                have = 0
            } else if (code != HttpURLConnection.HTTP_PARTIAL) {
                Log.e(TAG, "http $code for $url")
                return false
            }

            val total = if (expectedBytes > 0) expectedBytes else conn.contentLengthLong + have
            conn.inputStream.use { input ->
                FileOutputStream(target, have > 0).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var copied = have
                    var lastPct = -1
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, read)
                        copied += read
                        if (onProgress != null && total > 0) {
                            val pct = ((copied * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "download error for $url", e)
            return false
        } finally {
            conn?.disconnect()
        }

        val size = target.length()
        if (expectedBytes > 0 && size < expectedBytes) {
            Log.e(TAG, "incomplete download $size / $expectedBytes for $url")
            return false
        }
        return true
    }
}
