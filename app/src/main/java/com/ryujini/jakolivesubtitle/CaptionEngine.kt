package com.ryujini.jakolivesubtitle

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Captures the phone's own playback audio (AudioPlaybackCapture) and reports up to three
 * Korean subtitle lines.
 *
 * Three engines:
 *  - GEMINI / OPENAI: energy based voice activity detection cuts the stream into speech
 *    chunks (2.5-3.5 s of talk, flushed on ~0.5 s of silence or at 4 s), each chunk goes to
 *    the cloud as a small WAV and comes back as one Korean subtitle line.
 *  - OFFLINE: on-device Vosk recognition + ML Kit translation, no network needed.
 */
class CaptionEngine(private val context: Context) {

    interface Listener {
        fun onStatus(status: String)
        fun onLines(lines: List<String>)
        fun onStopped(reason: String)
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var aiWorker: Job? = null

    private var mode: Prefs.Mode = Prefs.Mode.GEMINI

    // Offline engine state
    private var model: Model? = null
    private var translator: Translator? = null
    private var recognizer: Recognizer? = null

    // Capture state
    private var projection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var sampleFactor = 1

    @Volatile
    private var active = false

    @Volatile
    private var paused = false

    private val lines = ArrayDeque<String>()
    private val chunkQueue = LinkedBlockingQueue<ByteArray>(2)

    val isActive: Boolean get() = active
    val isPaused: Boolean get() = paused

    fun linesSnapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun start(resultCode: Int, data: Intent) {
        if (active) {
            if (paused) resume()
            return
        }
        mode = Prefs.mode(context)
        if (mode.isAi && !Prefs.hasKey(context, mode)) {
            postStatus("${mode.label} API 키가 없습니다 — 앱에서 키를 넣어 주세요")
            postStopped("API 키가 필요합니다")
            return
        }

        active = true
        paused = false
        synchronized(lines) { lines.clear() }
        postLines(emptyList())

        job = scope.launch {
            try {
                if (mode == Prefs.Mode.OFFLINE) prepareOffline()
                if (!active) return@launch
                startCapture(resultCode, data)
                if (!active) return@launch
                if (mode == Prefs.Mode.OFFLINE) {
                    postStatus("듣는 중 · 오프라인 — 일본어 소리를 재생하세요")
                    listenOffline()
                } else {
                    postStatus("듣는 중 · ${mode.label} — 일본어 소리를 재생하세요")
                    startAiWorker()
                    listenAi()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "caption engine failed", e)
                releaseAudio()
                active = false
                postStatus("오류: ${e.message ?: e.javaClass.simpleName}")
                postStopped("중지됨")
            }
        }
    }

    fun pause() {
        if (!active) return
        paused = true
        postStatus("일시정지됨 — ▶ 를 누르면 다시 듣습니다")
    }

    fun resume() {
        if (!active) return
        paused = false
        postStatus("듣는 중 · ${mode.label} — 일본어 소리를 재생하세요")
    }

    /** User asked to stop: no onStopped callback. */
    fun stop() {
        active = false
        paused = false
        job?.cancel()
        job = null
        aiWorker?.cancel()
        aiWorker = null
        chunkQueue.clear()
        releaseAudio()
        synchronized(lines) { lines.clear() }
        postLines(emptyList())
    }

    /** Called once the service goes away. */
    fun release() {
        stop()
        try {
            model?.close()
        } catch (e: Exception) {
            Log.w(TAG, "model close", e)
        }
        model = null
        try {
            translator?.close()
        } catch (e: Exception) {
            Log.w(TAG, "translator close", e)
        }
        translator = null
    }

    // ------------------------------------------------------------------ offline prepare

    private suspend fun prepareOffline() {
        if (model == null) {
            postStatus("음성 인식 모델 확인 중…")
            val dir = ModelStore.ensureModel(context) { pct ->
                postStatus(if (pct < 0) "모델 압축 푸는 중…" else "일본어 모델 다운로드 중… $pct%")
            } ?: throw IllegalStateException("일본어 모델을 준비하지 못했습니다 (인터넷 확인)")
            postStatus("음성 인식 모델 불러오는 중…")
            model = Model(dir.absolutePath)
        }
        if (translator == null) {
            postStatus("번역 모델 확인 중…")
            val client = Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.JAPANESE)
                    .setTargetLanguage(TranslateLanguage.KOREAN)
                    .build()
            )
            try {
                Tasks.await(client.downloadModelIfNeeded(DownloadConditions.Builder().build()))
            } catch (e: Exception) {
                client.close()
                throw IllegalStateException("번역 모델을 준비하지 못했습니다 (인터넷 확인)")
            }
            translator = client
        }
    }

    // ------------------------------------------------------------------ capture

    private fun startCapture(resultCode: Int, data: Intent) {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("화면 캡처 권한을 가져오지 못했습니다")
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.w(TAG, "media projection stopped by system")
                stopInternal("화면 캡처가 종료되었습니다")
            }
        }, main)

        val rec = openRecord(mp) ?: throw IllegalStateException("오디오 캡처를 열지 못했습니다")
        audioRecord = rec
        if (mode == Prefs.Mode.OFFLINE) {
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
        }
        rec.startRecording()
    }

    private fun openRecord(mp: MediaProjection): AudioRecord? {
        for (rate in intArrayOf(SAMPLE_RATE, 48_000)) {
            val rec = buildRecord(mp, rate)
            if (rec != null) {
                sampleFactor = max(1, rate / SAMPLE_RATE)
                return rec
            }
        }
        return null
    }

    private fun buildRecord(mp: MediaProjection, rate: Int): AudioRecord? = try {
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = max(minBuffer * 4, rate * 2)
        val rec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setAudioPlaybackCaptureConfig(config)
            .build()
        if (rec.state == AudioRecord.STATE_INITIALIZED) {
            rec
        } else {
            rec.release()
            null
        }
    } catch (e: Exception) {
        Log.w(TAG, "AudioRecord at $rate Hz unavailable", e)
        null
    }

    /** Reads one block of 16 kHz mono samples; null when the recorder is done. */
    private fun readBlock(rec: AudioRecord, raw: ShortArray, mono: ShortArray): Int {
        while (active) {
            val read = rec.read(raw, 0, raw.size)
            if (read < 0) {
                Log.w(TAG, "AudioRecord read error $read")
                return -1
            }
            if (read == 0) {
                try {
                    Thread.sleep(5)
                } catch (e: InterruptedException) {
                    return -1
                }
                continue
            }
            return if (sampleFactor > 1) {
                val frames = read / sampleFactor
                for (i in 0 until frames) {
                    var sum = 0
                    val base = i * sampleFactor
                    for (k in 0 until sampleFactor) sum += raw[base + k].toInt()
                    mono[i] = (sum / sampleFactor).toShort()
                }
                frames
            } else {
                raw.copyInto(mono, 0, 0, read)
                read
            }
        }
        return -1
    }

    // ------------------------------------------------------------------ offline loop

    private fun listenOffline() {
        val rec = audioRecord ?: return
        val recog = recognizer ?: return

        val raw = ShortArray(BLOCK_SAMPLES * sampleFactor)
        val mono = ShortArray(BLOCK_SAMPLES)
        var lastPartialAt = 0L
        var lastPartial = ""

        while (active) {
            val count = readBlock(rec, raw, mono)
            if (count < 0) break
            if (count == 0) continue
            if (paused) continue

            val bytes = pcmBytes(mono, count)
            val isFinal = recog.acceptWaveForm(bytes, bytes.size)
            val now = System.currentTimeMillis()

            if (isFinal) {
                val text = jsonField(recog.result, "text")
                lastPartial = ""
                if (text.isNotBlank()) {
                    val korean = translateLocal(text)
                    if (korean.isNotBlank()) addLine(korean)
                }
                postLines(currentLines(null))
            } else {
                val partial = jsonField(recog.partialResult, "partial")
                if (partial.isNotBlank() &&
                    partial != lastPartial &&
                    partial.length >= 2 &&
                    now - lastPartialAt >= 600
                ) {
                    lastPartial = partial
                    lastPartialAt = now
                    val korean = translateLocal(partial)
                    if (korean.isNotBlank()) postLines(currentLines(korean))
                }
            }
        }
    }

    private fun translateLocal(text: String): String {
        val client = translator ?: return ""
        return try {
            Tasks.await(client.translate(text)).trim()
        } catch (e: Exception) {
            Log.e(TAG, "translate failed", e)
            ""
        }
    }

    // ------------------------------------------------------------------ AI loop

    private fun startAiWorker() {
        if (aiWorker != null) return
        aiWorker = scope.launch {
            while (isActive) {
                val chunk: ByteArray?
                try {
                    chunk = chunkQueue.poll(250, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                }
                if (chunk == null) continue
                if (!active) break
                if (paused) continue
                processChunk(chunk)
            }
        }
    }

    private fun listenAi() {
        val rec = audioRecord ?: return
        val raw = ShortArray(BLOCK_SAMPLES * sampleFactor)
        val mono = ShortArray(BLOCK_SAMPLES)

        val chunk = ByteArrayOutputStream()
        val preRoll = ArrayDeque<ByteArray>()
        var noiseFloor = 400.0
        var inSpeech = false
        var voicedMs = 0
        var silenceMs = 0
        var chunkMs = 0

        fun resetChunk() {
            chunk.reset()
            inSpeech = false
            voicedMs = 0
            silenceMs = 0
            chunkMs = 0
        }

        while (active) {
            val count = readBlock(rec, raw, mono)
            if (count < 0) break
            if (count == 0) continue
            if (paused) {
                resetChunk()
                preRoll.clear()
                continue
            }

            val blockMs = count * 1000 / SAMPLE_RATE
            val level = energy(mono, count)
            val threshold = max(MIN_RMS, noiseFloor * NOISE_FACTOR)
            val voiced = level > threshold
            val block = pcmBytes(mono, count)

            if (voiced) {
                if (!inSpeech) {
                    inSpeech = true
                    voicedMs = 0
                    silenceMs = 0
                    chunkMs = 0
                    chunk.reset()
                    while (preRoll.size > 0) {
                        val frame = preRoll.removeFirst()
                        chunk.write(frame)
                        chunkMs += frame.size * 1000 / (SAMPLE_RATE * 2)
                    }
                }
                chunk.write(block)
                chunkMs += blockMs
                voicedMs += blockMs
                silenceMs = 0
            } else {
                noiseFloor = noiseFloor * 0.95 + level * 0.05
                if (inSpeech) {
                    chunk.write(block)
                    chunkMs += blockMs
                    silenceMs += blockMs
                } else {
                    preRoll.addLast(block)
                    while (preRoll.size > PRE_ROLL_BLOCKS) preRoll.removeFirst()
                }
            }

            val silenceFlush = inSpeech && silenceMs >= SILENCE_FLUSH_MS
            val lengthFlush = inSpeech && chunkMs >= MAX_CHUNK_MS
            if (silenceFlush || lengthFlush) {
                if (voicedMs >= MIN_VOICED_MS) enqueue(chunk.toByteArray())
                resetChunk()
                preRoll.clear()
            }
        }
    }

    private fun enqueue(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        if (!chunkQueue.offer(pcm)) {
            // Keep the freshest audio: drop the oldest pending chunk.
            chunkQueue.poll()
            chunkQueue.offer(pcm)
        }
    }

    private fun processChunk(pcm: ByteArray) {
        val apiKey = Prefs.apiKey(context, mode)
        if (apiKey.isBlank()) {
            postStatus("${mode.label} API 키가 없습니다 — 앱에서 키를 넣어 주세요")
            return
        }
        val wav = AiClient.Wav.pcm16ToWav(pcm, SAMPLE_RATE)
        try {
            val raw = when (mode) {
                Prefs.Mode.GEMINI -> AiClient.geminiTranslate(apiKey, wav)
                Prefs.Mode.OPENAI -> AiClient.openaiTranslate(apiKey, wav)
                Prefs.Mode.OFFLINE -> ""
            }
            val line = AiClient.subtitle(raw)
            if (line.isNotBlank()) {
                addLine(line)
                postLines(currentLines(null))
            }
        } catch (e: AiClient.AiException) {
            Log.w(TAG, "AI request failed (${e.status}) ${e.message}")
            val auth = e.status == 401 || e.status == 403 ||
                (e.status == 400 && (e.message?.contains("API key", true) == true ||
                    e.message?.contains("API_KEY_INVALID", true) == true))
            if (auth) {
                postStatus("⚠ API 키가 올바르지 않습니다")
                stopInternal("API 키를 확인해 주세요")
            } else if (e.status == 429) {
                postStatus("⚠ 요청이 너무 많습니다 — 잠시 기다리는 중")
            } else {
                postStatus("⚠ ${e.message ?: "AI 오류"}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "AI chunk failed", e)
            postStatus("⚠ ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun addLine(korean: String) {
        synchronized(lines) {
            lines.addLast(korean)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
    }

    private fun currentLines(partialKorean: String?): List<String> {
        val snapshot = synchronized(lines) { lines.toList() }
        if (partialKorean.isNullOrBlank()) return snapshot
        val withPartial = snapshot + partialKorean
        return if (withPartial.size > MAX_LINES) withPartial.takeLast(MAX_LINES) else withPartial
    }

    private fun energy(samples: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / count)
    }

    private fun pcmBytes(samples: ShortArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun jsonField(json: String, key: String): String = try {
        JSONObject(json).optString(key, "").trim()
    } catch (e: Exception) {
        ""
    }

    private fun stopInternal(reason: String) {
        if (!active) return
        active = false
        paused = false
        chunkQueue.clear()
        releaseAudio()
        job?.cancel()
        job = null
        aiWorker?.cancel()
        aiWorker = null
        postStopped(reason)
    }

    private fun releaseAudio() {
        try {
            audioRecord?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "record stop", e)
        }
        try {
            audioRecord?.release()
        } catch (e: Exception) {
            Log.w(TAG, "record release", e)
        }
        audioRecord = null
        try {
            recognizer?.close()
        } catch (e: Exception) {
            Log.w(TAG, "recognizer close", e)
        }
        recognizer = null
        val mp = projection
        projection = null
        try {
            mp?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "projection stop", e)
        }
    }

    private fun postStatus(status: String) {
        main.post { listener?.onStatus(status) }
    }

    private fun postLines(list: List<String>) {
        main.post { listener?.onLines(list) }
    }

    private fun postStopped(reason: String) {
        main.post { listener?.onStopped(reason) }
    }

    companion object {
        private const val TAG = "CaptionEngine"
        const val SAMPLE_RATE = 16_000
        private const val MAX_LINES = 3

        /** ~40 ms read blocks at 16 kHz. */
        private const val BLOCK_SAMPLES = 640
        private const val PRE_ROLL_BLOCKS = 6
        private const val MIN_VOICED_MS = 350
        private const val SILENCE_FLUSH_MS = 500
        private const val MAX_CHUNK_MS = 4000
        private const val MIN_RMS = 320.0
        private const val NOISE_FACTOR = 2.2
    }
}
