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
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
 * Two families of engines:
 *  - OFFLINE (default, no API key): Sherpa-ONNX **SenseVoiceSmall int8** recognizes the
 *    Japanese speech, cut out of the drama's sound track by the Silero VAD that ships with
 *    sherpa-onnx. ML Kit then translates ja -> ko on the phone.
 *  - GEMINI / OPENAI (optional, needs a personal API key): an energy based VAD cuts the
 *    stream into speech chunks (2.5-3.5 s of talk, flushed on ~0.5 s of silence or at 4 s),
 *    each chunk goes to the cloud as a small WAV and comes back as one Korean subtitle line.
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
    private var offlineWorker: Job? = null

    private var mode: Prefs.Mode = Prefs.Mode.OFFLINE

    // Offline engine state
    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null
    private var translator: Translator? = null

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
    private val segmentQueue = LinkedBlockingQueue<FloatArray>(3)

    @Volatile
    private var lastJapanese = ""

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
            postStatus("${mode.label} API 키가 없습니다 — 고급 설정에서 키를 넣어 주세요")
            postStopped("API 키가 필요합니다")
            return
        }

        active = true
        paused = false
        synchronized(lines) { lines.clear() }
        lastJapanese = ""
        postLines(emptyList())

        job = scope.launch {
            try {
                // Start the capture session right away: the screen-capture consent is freshest now,
                // and the model check/download below can run while the session is already live.
                startCapture(resultCode, data)
                if (!active) return@launch
                if (mode == Prefs.Mode.OFFLINE) {
                    prepareOffline()
                    if (!active) return@launch
                    postStatus("듣는 중 · 오프라인 (SenseVoice) — 일본어 소리를 재생하세요")
                    startOfflineWorker()
                    listenOffline()
                } else {
                    postStatus("듣는 중 · ${mode.label} — 일본어 소리를 재생하세요")
                    startAiWorker()
                    listenAi()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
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
        postStatus("듣는 중 · ${if (mode == Prefs.Mode.OFFLINE) "오프라인 (SenseVoice)" else mode.label} — 일본어 소리를 재생하세요")
    }

    /** User asked to stop: no onStopped callback. */
    fun stop() {
        active = false
        paused = false
        job?.cancel()
        job = null
        aiWorker?.cancel()
        aiWorker = null
        offlineWorker?.cancel()
        offlineWorker = null
        chunkQueue.clear()
        segmentQueue.clear()
        releaseAudio()
        synchronized(lines) { lines.clear() }
        postLines(emptyList())
    }

    /** Called once the service goes away. */
    fun release() {
        stop()
        try {
            recognizer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "recognizer release", e)
        }
        recognizer = null
        try {
            vad?.release()
        } catch (e: Exception) {
            Log.w(TAG, "vad release", e)
        }
        vad = null
        try {
            translator?.close()
        } catch (e: Exception) {
            Log.w(TAG, "translator close", e)
        }
        translator = null
    }

    // ------------------------------------------------------------------ offline prepare

    private suspend fun prepareOffline() {
        if (recognizer == null || vad == null) {
            postStatus("음성 인식 모델 확인 중…")
            val dir = ModelStore.ensureModel(context) { pct ->
                postStatus(
                    if (pct < 0) {
                        "음성 인식 모델 준비 마무리 중…"
                    } else {
                        "고성능 일본어 모델 받는 중… $pct%"
                    }
                )
            } ?: throw IllegalStateException(
                "일본어 모델을 준비하지 못했습니다 — 인터넷 연결을 확인하고 ▶ 로 다시 시도해 주세요"
            )
            Log.i(TAG, "sense-voice model ready at $dir")

            if (recognizer == null) {
                postStatus("음성 인식 엔진 불러오는 중… (잠시 걸립니다)")
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                recognizer = OfflineRecognizer(
                    config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            senseVoice = OfflineSenseVoiceModelConfig(
                                model = ModelStore.modelPath(context).absolutePath,
                                language = "ja",
                                useInverseTextNormalization = true
                            ),
                            tokens = ModelStore.tokensPath(context).absolutePath,
                            numThreads = threads,
                            debug = false,
                            provider = "cpu"
                        ),
                        decodingMethod = "greedy_search"
                    )
                )
            }

            if (vad == null) {
                try {
                    vad = Vad(
                        config = VadModelConfig(
                            sileroVadModelConfig = SileroVadModelConfig(
                                model = ModelStore.vadPath(context).absolutePath,
                                threshold = 0.5f,
                                minSilenceDuration = 0.4f,
                                minSpeechDuration = 0.25f,
                                windowSize = 512,
                                maxSpeechDuration = 8.0f
                            ),
                            sampleRate = SAMPLE_RATE,
                            numThreads = 1,
                            provider = "cpu",
                            debug = false
                        )
                    )
                } catch (e: Throwable) {
                    // Never block subtitles on the VAD model: fall back to the energy detector.
                    Log.w(TAG, "silero vad unavailable, falling back to energy VAD", e)
                    vad = null
                }
            }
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
                throw IllegalStateException("번역 모델을 준비하지 못했습니다 (인터넷 연결 확인)")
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
        val vadEngine = vad
        if (vadEngine != null) listenWithVad(rec, vadEngine) else listenWithEnergyVad(rec)
    }

    /** Silero VAD (inside sherpa-onnx) cuts out real speech even under drama background music. */
    private fun listenWithVad(rec: AudioRecord, vadEngine: Vad) {
        val raw = ShortArray(BLOCK_SAMPLES * sampleFactor)
        val mono = ShortArray(BLOCK_SAMPLES)

        while (active) {
            val count = readBlock(rec, raw, mono)
            if (count < 0) break
            if (count == 0) continue
            if (paused) {
                try {
                    vadEngine.reset()
                } catch (e: Exception) {
                    Log.w(TAG, "vad reset", e)
                }
                continue
            }

            val window = toFloats(mono, count)
            try {
                vadEngine.acceptWaveform(window)
            } catch (e: Throwable) {
                Log.e(TAG, "vad failed, switching to energy VAD", e)
                vad = null
                listenWithEnergyVad(rec)
                return
            }
            while (!vadEngine.empty()) {
                val segment = vadEngine.front()
                vadEngine.pop()
                enqueueSegment(segment.samples)
            }
        }
    }

    /** Fallback segmentation when the VAD model could not be used at all. */
    private fun listenWithEnergyVad(rec: AudioRecord) {
        val raw = ShortArray(BLOCK_SAMPLES * sampleFactor)
        val mono = ShortArray(BLOCK_SAMPLES)

        val chunk = ArrayList<Short>()
        val preRoll = ArrayDeque<ShortArray>()
        var noiseFloor = 400.0
        var inSpeech = false
        var voicedMs = 0
        var silenceMs = 0
        var chunkMs = 0

        fun resetChunk() {
            chunk.clear()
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
            val block = mono.copyOfRange(0, count)

            if (voiced) {
                if (!inSpeech) {
                    inSpeech = true
                    voicedMs = 0
                    silenceMs = 0
                    chunkMs = 0
                    chunk.clear()
                    while (preRoll.isNotEmpty()) {
                        val frame = preRoll.removeFirst()
                        for (v in frame) chunk.add(v)
                        chunkMs += frame.size * 1000 / SAMPLE_RATE
                    }
                }
                for (v in block) chunk.add(v)
                chunkMs += blockMs
                voicedMs += blockMs
                silenceMs = 0
            } else {
                noiseFloor = noiseFloor * 0.95 + level * 0.05
                if (inSpeech) {
                    for (v in block) chunk.add(v)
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
                if (voicedMs >= MIN_VOICED_MS && chunk.size > SAMPLE_RATE / 4) {
                    val samples = FloatArray(chunk.size)
                    for (i in chunk.indices) samples[i] = chunk[i] / 32768f
                    enqueueSegment(samples)
                }
                resetChunk()
                preRoll.clear()
            }
        }
    }

    private fun enqueueSegment(samples: FloatArray) {
        if (samples.size < SAMPLE_RATE / 5) return // shorter than 0.2 s: nothing to say
        if (!segmentQueue.offer(samples)) {
            // Keep the freshest speech: drop the oldest pending segment.
            segmentQueue.poll()
            segmentQueue.offer(samples)
        }
    }

    private fun startOfflineWorker() {
        if (offlineWorker != null) return
        offlineWorker = scope.launch {
            while (isActive) {
                val samples: FloatArray? = try {
                    segmentQueue.poll(250, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                }
                if (samples == null) continue
                if (!active) break
                if (paused) continue
                recognizeOffline(samples)
            }
        }
    }

    private fun recognizeOffline(samples: FloatArray) {
        val rec = recognizer ?: return
        val japanese = try {
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, SAMPLE_RATE)
                rec.decode(stream)
                rec.getResult(stream).text
            } finally {
                stream.release()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "offline recognition failed", e)
            postStatus("⚠ 음성 인식 오류: ${e.message ?: e.javaClass.simpleName}")
            return
        }

        val clean = cleanJapanese(japanese)
        if (clean.isEmpty()) return
        if (clean == lastJapanese) return
        lastJapanese = clean

        val korean = translateLocal(clean)
        if (korean.isBlank()) return
        addLine(korean)
        postLines(currentLines(null))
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
            postStatus("${mode.label} API 키가 없습니다 — 고급 설정에서 키를 넣어 주세요")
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
        val text = cleanKorean(korean)
        if (text.isEmpty()) return
        synchronized(lines) {
            if (lines.peekLast() == text) return
            lines.addLast(text)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
    }

    private fun currentLines(partialKorean: String?): List<String> {
        val snapshot = synchronized(lines) { lines.toList() }
        if (partialKorean.isNullOrBlank()) return snapshot
        val withPartial = snapshot + partialKorean
        return if (withPartial.size > MAX_LINES) withPartial.takeLast(MAX_LINES) else withPartial
    }

    /** SenseVoice may leave `<|ja|>` style tags or a music annotation in the text. */
    private fun cleanJapanese(raw: String): String {
        if (raw.isBlank()) return ""
        var text = tagPattern.replace(raw, " ")
        text = text.replace(Regex("\\s+"), " ").trim()
        text = text.trim('。', '、', ',', ' ', '\n')
        if (text.isEmpty()) return ""
        if (!japanesePattern.containsMatchIn(text)) return ""
        if (bracketsOnly.matches(text)) return ""
        return text.take(200)
    }

    private fun cleanKorean(raw: String): String {
        var text = tagPattern.replace(raw, " ")
        text = text.replace(Regex("\\s+"), " ").trim()
        text = text.trim('"', '\'', '“', '”', '「', '」', ' ', '\n')
        if (text.isEmpty()) return ""
        if (!koreanPattern.containsMatchIn(text)) return ""
        return text.take(160)
    }

    private fun toFloats(samples: ShortArray, count: Int): FloatArray {
        val out = FloatArray(count)
        for (i in 0 until count) out[i] = samples[i] / 32768f
        return out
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

    private fun stopInternal(reason: String) {
        if (!active) return
        active = false
        paused = false
        chunkQueue.clear()
        segmentQueue.clear()
        releaseAudio()
        job?.cancel()
        job = null
        aiWorker?.cancel()
        aiWorker = null
        offlineWorker?.cancel()
        offlineWorker = null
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

        private val tagPattern = Regex("<\\|[^|]*\\|>")
        private val japanesePattern = Regex("[\\u3040-\\u30ff\\u4e00-\\u9fff]")
        private val koreanPattern = Regex("[가-힣]")
        private val bracketsOnly = Regex("^[\\[\\(（【].*[\\]\\)）】]$")
    }
}
