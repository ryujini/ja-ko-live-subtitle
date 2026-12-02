package com.ryujini.jakolivesubtitle

import android.content.Context
import android.graphics.Bitmap
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * v1.4.0: reads the subtitles that are already drawn on the screen and shows them in Korean.
 *
 * The floating panel itself is the recognition area — there is no second box. Every
 * [SCAN_INTERVAL_MS] the engine:
 *
 *  1. asks the panel for the subtitle box's on-screen rectangle,
 *  2. hides just that box ([RegionSource.hideForCapture]) so the foreign subtitle below shows,
 *  3. waits for a frame composed *after* the hide, crops exactly the box out of it, and shows
 *     the box again,
 *  4. reads it with the **on-device** ML Kit Japanese recogniser (the Japanese model also
 *     recognises Latin, so English subtitles work with the same model),
 *  5. keeps only Japanese/English text ([OcrTextGate] rejects the app's own Korean line) and
 *     translates it only when the line really changed, with the same on-device ML Kit
 *     ja→ko / en→ko translators the rest of the app uses.
 *
 * Nothing here needs a Google API key: recognition and translation both run on the phone.
 */
class OcrEngine(private val context: Context) {

    interface Listener {
        fun onStatus(status: String)
        fun onLines(lines: List<String>)
        fun onStopped(reason: String)
    }

    /** What the engine needs to know about the floating window. */
    interface RegionSource {
        /** The subtitle box's rectangle on screen, or null when it is not there. */
        fun ocrRegion(): PixelRect?

        /** Makes the subtitle box invisible for the capture instant. */
        fun hideForCapture()

        /** Shows the subtitle box again. */
        fun showAfterCapture()
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private var recognizer: TextRecognizer? = null
    private val translators = HashMap<String, Translator>()
    private var frames: ScreenFrameSource? = null
    private var projectionToken: MediaProjection? = null

    private val gate = OcrTextGate()
    private val lines = ArrayDeque<String>()

    @Volatile
    private var active = false

    @Volatile
    private var paused = false

    private var lastStatus = ""
    private var emptyScans = 0
    private var missingFrames = 0

    val isActive: Boolean get() = active
    val isPaused: Boolean get() = paused

    fun linesSnapshot(): List<String> = synchronized(lines) { lines.toList() }

    /**
     * Starts reading the screen. If speech was running, the service has already stopped it —
     * the screen-capture session is shared, so only one of the two engines runs at a time.
     */
    fun start(projection: MediaProjection, region: RegionSource) {
        if (active) {
            if (paused) resume()
            return
        }
        if (projectionToken !== projection) {
            frames?.release()
            frames = null
            projectionToken = projection
        }
        active = true
        paused = false
        emptyScans = 0
        missingFrames = 0
        lastStatus = ""
        gate.reset()
        synchronized(lines) { lines.clear() }
        postLines(emptyList())
        postStatus(LISTENING)
        job = scope.launch { runLoop(region) }
    }

    fun pause() {
        if (!active) return
        paused = true
        postStatus("OCR 일시정지 — ▶ 를 누르면 다시 읽습니다")
    }

    fun resume() {
        if (!active) return
        paused = false
        emptyScans = 0
        postStatus(LISTENING)
    }

    /** Stops reading; the virtual display is kept for the next time OCR is switched on. */
    fun stop() {
        active = false
        paused = false
        lastStatus = ""
        job?.cancel()
        job = null
        try {
            frames?.detachSurface()
        } catch (e: Exception) {
            Log.w(TAG, "detach surface", e)
        }
        synchronized(lines) { lines.clear() }
    }

    fun release() {
        stop()
        try {
            recognizer?.close()
        } catch (e: Exception) {
            Log.w(TAG, "recognizer close", e)
        }
        recognizer = null
        for (translator in translators.values) {
            try {
                translator.close()
            } catch (e: Exception) {
                Log.w(TAG, "translator close", e)
            }
        }
        translators.clear()
        try {
            frames?.release()
        } catch (e: Exception) {
            Log.w(TAG, "frame source release", e)
        }
        frames = null
        projectionToken = null
    }

    // ------------------------------------------------------------------ loop

    private suspend fun runLoop(region: RegionSource) {
        val projection = projectionToken ?: return
        val source = frames ?: ScreenFrameSource(context, projection).also { frames = it }

        while (currentCoroutineContext().isActive && active) {
            if (paused) {
                delay(PAUSE_POLL_MS)
                continue
            }
            val (screenWidth, screenHeight) = source.screenSize()
            val box = region.ocrRegion()
            if (box == null || box.isEmpty()) {
                postStatus("플로팅 자막 창을 찾지 못했습니다 — 창을 화면에 띄워 주세요")
                delay(SCAN_INTERVAL_MS)
                continue
            }
            if (!source.prepare(screenWidth, screenHeight)) {
                active = false
                postStopped("화면을 읽지 못했습니다")
                return
            }

            val bitmap = try {
                capture(source, region, box, screenWidth, screenHeight)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "capture failed", e)
                null
            }
            if (bitmap == null) {
                missingFrames++
                if (missingFrames == FRAMES_BEFORE_COMPLAINT) {
                    postStatus("화면 프레임을 기다리는 중… 잠시 뒤 다시 시도합니다")
                }
                delay(SCAN_INTERVAL_MS)
                continue
            }
            missingFrames = 0

            val recognized = try {
                recognize(bitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "text recognition failed", e)
                emptyList<String>()
            } finally {
                bitmap.recycle()
            }
            if (!active) break

            val sourceLine = gate.clean(recognized)
            if (sourceLine.isEmpty()) {
                emptyScans++
                if (emptyScans == EMPTY_SCANS_BEFORE_HINT) {
                    postStatus("글자를 찾는 중 — 플로팅 창을 영상 자막 위에 맞춰 보세요")
                }
                delay(SCAN_INTERVAL_MS)
                continue
            }
            emptyScans = 0
            if (!gate.accept(sourceLine)) {
                // Same subtitle as last time: nothing new to translate.
                delay(SCAN_INTERVAL_MS)
                continue
            }

            val korean = translate(sourceLine)
            if (korean.isBlank()) {
                // Do not let a failed translation swallow this subtitle: let the next scan
                // offer the same line again once the model is ready.
                gate.reset()
                postStatus("번역 모델을 준비하는 중…")
                delay(SCAN_INTERVAL_MS)
                continue
            }
            if (!active) break
            addLine(korean)
            postLines(currentLines())
            postStatus(LISTENING)
            delay(SCAN_INTERVAL_MS)
        }
    }

    /** Hide -> fresh frame -> show. The box is only hidden for the length of one frame. */
    private suspend fun capture(
        source: ScreenFrameSource,
        region: RegionSource,
        box: PixelRect,
        screenWidth: Int,
        screenHeight: Int
    ): Bitmap? {
        region.hideForCapture()
        try {
            // Give the window one frame to be redrawn without the box: only a frame composed
            // after that can be trusted not to contain our own Korean line.
            delay(HIDE_SETTLE_MS)
            val hiddenAt = System.nanoTime()
            val image = source.awaitFrameAfter(hiddenAt, FRAME_TIMEOUT_MS) ?: return null
            try {
                val rect = OcrGeometry.captureRect(screenWidth, screenHeight, box) ?: return null
                val frameRect = OcrGeometry.fitToFrame(
                    rect, screenWidth, screenHeight, image.width, image.height
                ) ?: return null
                return source.crop(image, frameRect)
            } finally {
                image.close()
            }
        } finally {
            region.showAfterCapture()
        }
    }

    private fun recognize(bitmap: Bitmap): List<String> {
        val client = recognizer ?: TextRecognition.getClient(
            JapaneseTextRecognizerOptions.Builder().build()
        ).also { recognizer = it }
        val result = Tasks.await(
            client.process(InputImage.fromBitmap(bitmap, 0)),
            RECOGNIZE_TIMEOUT_MS,
            TimeUnit.MILLISECONDS
        )
        return result.textBlocks.flatMap { block -> block.lines }.map { it.text }
    }

    // ------------------------------------------------------------------ translation

    /**
     * Korean line for [source] with the app's on-device translators. The Japanese model is used
     * when the line has kana/kanji (which also covers kanji-only lines), otherwise English.
     */
    private fun translate(source: String): String {
        val language = if (JAPANESE.containsMatchIn(source)) {
            TranslateLanguage.JAPANESE
        } else {
            TranslateLanguage.ENGLISH
        }
        val translator = translatorFor(language) ?: return ""
        return try {
            Tasks.await(translator.translate(source), TRANSLATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .trim()
        } catch (e: Exception) {
            Log.w(TAG, "translation failed", e)
            ""
        }
    }

    private fun translatorFor(language: String): Translator? {
        translators[language]?.let { return it }
        postStatus("번역 모델 준비 중… (처음 한 번만)")
        val client = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(language)
                .setTargetLanguage(TranslateLanguage.KOREAN)
                .build()
        )
        return try {
            Tasks.await(
                client.downloadModelIfNeeded(DownloadConditions.Builder().build()),
                MODEL_TIMEOUT_MS,
                TimeUnit.MILLISECONDS
            )
            translators[language] = client
            client
        } catch (e: Exception) {
            Log.w(TAG, "translator $language unavailable", e)
            try {
                client.close()
            } catch (ignored: Exception) {
                // nothing to do
            }
            null
        }
    }

    // ------------------------------------------------------------------ lines & callbacks

    private fun addLine(korean: String) {
        val text = korean.replace(WHITESPACE, " ").trim()
        if (text.isEmpty()) return
        synchronized(lines) {
            if (lines.peekLast() == text) return
            lines.addLast(text)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
    }

    private fun currentLines(): List<String> = synchronized(lines) { lines.toList() }

    private fun postStatus(status: String) {
        if (status == lastStatus) return
        lastStatus = status
        main.post { listener?.onStatus(status) }
    }

    private fun postLines(list: List<String>) {
        main.post { listener?.onLines(list) }
    }

    private fun postStopped(reason: String) {
        main.post { listener?.onStopped(reason) }
    }

    companion object {
        private const val TAG = "OcrEngine"

        /** How often the screen is read. Subtitles change every few seconds; 0.7 s stays fresh. */
        private const val SCAN_INTERVAL_MS = 700L
        private const val PAUSE_POLL_MS = 150L

        /** One frame of slack so the hidden box has really left the screen before capturing. */
        private const val HIDE_SETTLE_MS = 24L

        /** The box is hidden only while one frame is waited for. */
        private const val FRAME_TIMEOUT_MS = 400L
        private const val FRAMES_BEFORE_COMPLAINT = 4
        private const val EMPTY_SCANS_BEFORE_HINT = 8

        private const val RECOGNIZE_TIMEOUT_MS = 8_000L
        private const val TRANSLATE_TIMEOUT_MS = 6_000L
        private const val MODEL_TIMEOUT_MS = 60_000L

        private const val MAX_LINES = 3
        const val LISTENING = "화면 자막 읽는 중 (OCR) — 창을 영상 자막 위에 맞추세요"

        private val JAPANESE = Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF]")
        private val WHITESPACE = Regex("\\s+")
    }
}
