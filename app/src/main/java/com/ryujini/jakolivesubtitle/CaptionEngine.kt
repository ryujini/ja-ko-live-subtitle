package com.ryujini.jakolivesubtitle

import android.content.Context
import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
 *  - OFFLINE (default, no API key): Android's own [SpeechRecognizer] (or, when it cannot take
 *    the captured audio, the bundled **SenseVoiceSmall int8** recognizer with the Silero VAD)
 *    plus ML Kit translation on the phone. v1.3.2 also reports the Gemma model the user's
 *    four 지니 apps share through their `*.modelshare` providers.
 *  - GEMINI (v1.3.0): a Gemini Live API WebSocket stays open while the drama plays. The
 *    Silero VAD + a ~100 Hz high-pass gate keep music, noise and silence on the phone, and
 *    only spoken turns are streamed as 16 kHz PCM; the finalized transcript is turned into a
 *    Korean line on the phone. A turn is closed ~240 ms after the talking stops, and the
 *    interim transcript is already translated and drawn while the sentence is still being
 *    spoken (v1.3.1), so the subtitle appears while the line is heard, not after it.
 *  - OPENAI (optional, needs a personal API key): an energy based VAD cuts the stream into
 *    speech chunks (2.5-3.5 s of talk, flushed on ~0.5 s of silence or at 4 s), each chunk
 *    goes to the cloud as a small WAV and comes back as one Korean subtitle line.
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
    private var liveWorker: Job? = null

    // Gemini Live state
    private var liveClient: GeminiLiveClient? = null
    private var liveVad: Vad? = null
    private var liveGate: SpeechGate? = null
    private var liveProfile: GeminiLiveProtocol.Profile = GeminiLiveProtocol.Profile.TRANSCRIBE
    private val liveEvents = LinkedBlockingQueue<GeminiLiveProtocol.Event>(64)
    private val liveTranslators = java.util.concurrent.ConcurrentHashMap<String, Translator>()
    private val liveSubtitle = StringBuilder()

    // v1.3.2: WebSocket 을 먼저 붙이고, ML Kit 번역 모델은 뒤에서 조용히 준비합니다.
    // 번역 준비가 끝나기 전에 들어온 문장은 [finalRequests] 에 쌓였다가 준비되는 대로 번역됩니다.
    @Volatile
    private var translatorsReady = CompletableDeferred<Unit>()
    private var translatorsJob: Job? = null
    private val finalRequests =
        kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private var translateWorker: Job? = null
    private var partialWorker: Job? = null

    // v1.3.1: 자막 지연 줄이기 — 말하는 중인 문장(interim transcript)도 번역해 바로 보여 줍니다.
    private val livePartialGate = PartialSubtitleGate()
    private val partialRequests = kotlinx.coroutines.channels.Channel<Pair<Int, String>>(
        kotlinx.coroutines.channels.Channel.CONFLATED
    )
    @Volatile
    private var liveTurnId = 0
    private val translateLock = Any()
    @Volatile
    private var lastLiveSource = ""

    // v1.3.5: 「완성 문장만 보기」 모드 — 말하는 중인 조각은 화면에 올리지 않고 여기에만 모았다가,
    // 문장이 끝났을 때(또는 발화가 끝났을 때) 완성된 문장만 한 줄씩 띄웁니다.
    // liveSentenceBuffer = 원문(영어/일본어)용, liveKoreanBuffer = 모델이 바로 쓴 한국어 자막용.
    private val liveSentenceBuffer = CompleteSentenceBuffer()
    private val liveKoreanBuffer = CompleteSentenceBuffer()

    // v1.3.2 온디바이스: 안드로이드 SpeechRecognizer 로 재생 소리를 바로 받아씁니다.
    private var speechEngine: AndroidSpeechEngine? = null
    @Volatile
    private var speechUnavailableReason = ""
    @Volatile
    private var liveConnectMs = 0L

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

    /** v1.4.0: the live screen-capture session, shared with the OCR engine. */
    fun projection(): MediaProjection? = projection

    fun linesSnapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun start(resultCode: Int, data: Intent) {
        if (active) {
            if (paused) resume()
            return
        }
        if (!prepareSession()) return

        job = scope.launch {
            try {
                // Start the capture session right away: the screen-capture consent is freshest now,
                // and the model check/download below can run while the session is already live.
                startCapture(resultCode, data)
                if (!active) return@launch
                runPipeline()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    /**
     * v1.4.0: resumes listening on the session OCR was using.
     *
     * Android 14 allows one `createVirtualDisplay` (and one `getMediaProjection`) per consent, so
     * the consent cannot be asked again while the session lives: the existing projection and a
     * fresh [AudioRecord] on it are enough. Returns false when there is no live session.
     */
    fun startWithExistingCapture(): Boolean {
        if (active) return true
        val mp = projection ?: return false
        if (!prepareSession()) return false
        val rec = openRecord(mp)
        if (rec == null) {
            active = false
            postStopped("오디오 캡처를 열지 못했습니다")
            return false
        }
        audioRecord = rec
        try {
            rec.startRecording()
        } catch (e: Exception) {
            Log.w(TAG, "record start", e)
            releaseAudio(stopProjection = false)
            active = false
            postStopped("오디오 캡처를 시작하지 못했습니다")
            return false
        }
        job = scope.launch {
            try {
                runPipeline()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fail(e)
            }
        }
        return true
    }

    private fun prepareSession(): Boolean {
        mode = Prefs.mode(context)
        if (mode.isAi && !Prefs.hasKey(context, mode)) {
            postStatus("${mode.label} API 키가 없습니다 — 고급 설정에서 키를 넣어 주세요")
            postStopped("API 키가 필요합니다")
            return false
        }

        active = true
        paused = false
        synchronized(lines) { lines.clear() }
        lastJapanese = ""
        lastLiveSource = ""
        liveSentenceBuffer.startTurn()
        liveKoreanBuffer.startTurn()
        speechUnavailableReason = ""
        liveConnectMs = 0L
        postLines(emptyList())
        return true
    }

    private suspend fun runPipeline() {
        if (!active) return
        if (mode == Prefs.Mode.OFFLINE) {
            runOffline()
        } else if (mode == Prefs.Mode.GEMINI) {
            if (!prepareGeminiLive()) return
            startLiveWorker()
            listenLive()
        } else {
            postStatus("듣는 중 · ${mode.label} — 일본어 소리를 재생하세요")
            startAiWorker()
            listenAi()
        }
    }

    private fun fail(error: Throwable) {
        Log.e(TAG, "caption engine failed", error)
        releaseAudio()
        active = false
        postStatus("오류: ${error.message ?: error.javaClass.simpleName}")
        postStopped("중지됨")
    }

    fun pause() {
        if (!active) return
        paused = true
        postStatus("일시정지됨 — ▶ 를 누르면 다시 듣습니다")
    }

    fun resume() {
        if (!active) return
        paused = false
        postStatus(
            when (mode) {
                Prefs.Mode.OFFLINE -> "듣는 중 · 온디바이스 — 소리를 재생하세요"
                Prefs.Mode.GEMINI ->
                    "듣는 중 · Gemini 실시간 (연결 ${liveConnectMs}ms) — 영어/일본어 소리를 재생하세요"
                Prefs.Mode.OPENAI -> "듣는 중 · ${mode.label} — 일본어 소리를 재생하세요"
            }
        )
    }

    /** User asked to stop: no onStopped callback. */
    fun stop(keepProjection: Boolean = false) {
        active = false
        paused = false
        job?.cancel()
        job = null
        aiWorker?.cancel()
        aiWorker = null
        offlineWorker?.cancel()
        offlineWorker = null
        liveWorker?.cancel()
        liveWorker = null
        translateWorker?.cancel()
        translateWorker = null
        partialWorker?.cancel()
        partialWorker = null
        translatorsJob?.cancel()
        translatorsJob = null
        try {
            speechEngine?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "speech engine stop", e)
        }
        speechEngine = null
        liveGate?.reset()
        closeLive()
        liveEvents.clear()
        chunkQueue.clear()
        segmentQueue.clear()
        releaseAudio(stopProjection = !keepProjection)
        synchronized(lines) { lines.clear() }
        postLines(emptyList())
    }

    /**
     * v1.4.0: the screen is about to be read instead of heard. Stops the audio pipeline but keeps
     * the MediaProjection alive — that session is what the OCR mirrors the screen with.
     */
    fun stopForOcr() {
        stop(keepProjection = true)
    }

    /** Called once the service goes away. */
    fun release() {
        stop()
        translatorsJob?.cancel()
        translatorsJob = null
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
            liveVad?.release()
        } catch (e: Exception) {
            Log.w(TAG, "live vad release", e)
        }
        liveVad = null
        liveGate = null
        for (client in liveTranslators.values) {
            try {
                client.close()
            } catch (e: Exception) {
                Log.w(TAG, "live translator close", e)
            }
        }
        liveTranslators.clear()
        closeLive()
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

    // ------------------------------------------------------------------ on-device engine

    /**
     * v1.3.2 offline mode. Two ways to hear the drama, both free and with no API key:
     *
     *  1. Android's own [SpeechRecognizer], fed with the captured playback audio and followed
     *     by an ML Kit on-device translation (default: a light start, no 239 MB download).
     *  2. The bundled SenseVoice/Silero engine, which downloads its model once and keeps
     *     working with no internet at all.
     *
     * If the phone's recognizer cannot take an audio source, has no Japanese model or is not
     * present, the session switches to (2) by itself instead of leaving the user without
     * subtitles; the reason is shown in the status line.
     */
    private suspend fun runOffline() {
        val hubNote = hubStatusNote()
        if (Prefs.offlineBackend(context) == Prefs.OfflineBackend.SPEECH) {
            val ran = runSpeechRecognizer(hubNote)
            if (!active || ran) return
            postStatus(
                "안드로이드 음성인식을 쓸 수 없어 내장 SenseVoice 로 전환합니다" +
                    (if (speechUnavailableReason.isBlank()) "" else " — $speechUnavailableReason")
            )
        }
        prepareOffline()
        if (!active) return
        postStatus("듣는 중 · 온디바이스 (SenseVoice) — 일본어 소리를 재생하세요$hubNote")
        startOfflineWorker()
        listenOffline()
    }

    /** One short phrase about the shared Gemma model, appended to the listening status. */
    private fun hubStatusNote(): String =
        if (SharedModelStore(context).isReady()) " · Gemma 4 공유 모델 준비됨" else ""

    /**
     * Feeds the captured playback audio into Android's SpeechRecognizer.
     *
     * @return true when the recognizer ran until the user stopped (or the capture ended),
     *         false when it could not be used and the caller should fall back.
     */
    private suspend fun runSpeechRecognizer(hubNote: String): Boolean {
        val rec = audioRecord ?: return false
        speechUnavailableReason = ""
        // The Korean line still comes from ML Kit; warm the translators in the background.
        startTranslatorsAsync()

        val engine = AndroidSpeechEngine(
            context,
            object : AndroidSpeechEngine.Listener {
                override fun onReady() {
                    postStatus(
                        "듣는 중 · 온디바이스 (안드로이드 음성인식 + ML Kit 번역)" +
                            " — 일본어 소리를 재생하세요$hubNote"
                    )
                }

                override fun onPartial(text: String) {
                    onSpeechPartial(text)
                }

                override fun onFinal(text: String) {
                    onSpeechFinal(text)
                }

                override fun onUnavailable(reason: String) {
                    if (speechUnavailableReason.isBlank()) speechUnavailableReason = reason
                    Log.w(TAG, "android speech recognizer unavailable: $reason")
                }
            }
        )
        speechEngine = engine
        if (!engine.start()) {
            speechEngine = null
            return false
        }
        postStatus("듣는 중 · 온디바이스 음성인식을 시작하는 중…")
        startTranslateWorker()
        startPartialWorker()

        val raw = ShortArray(BLOCK_SAMPLES * sampleFactor)
        val mono = ShortArray(BLOCK_SAMPLES)
        while (active && speechUnavailableReason.isBlank()) {
            val count = readBlock(rec, raw, mono)
            if (count < 0) break
            if (count == 0) continue
            if (paused) continue
            engine.feed(pcmBytes(mono, count))
        }
        engine.stop()
        if (speechEngine === engine) speechEngine = null
        return active && speechUnavailableReason.isBlank()
    }

    /** A Japanese sentence the phone's recognizer is still writing: draw its Korean early. */
    private fun onSpeechPartial(raw: String) {
        // v1.3.5: 완성 문장 모드에서는 반문장을 띄우지 않습니다(확정 문장만 한 줄씩).
        if (completeMode()) return
        val cleaned = cleanSource(raw)
        if (cleaned.isEmpty()) return
        val source = PartialSubtitleGate.dropPreviouslyHeard(cleaned, lastLiveSource)
        if (source.isEmpty()) return
        val due = livePartialGate.accept(source, SystemClock.elapsedRealtime()) ?: return
        partialRequests.trySend(liveTurnId to due)
    }

    /** A finished sentence: queue it for translation (the model may still be preparing). */
    private fun onSpeechFinal(raw: String) {
        val source = cleanSource(raw)
        if (source.isEmpty()) return
        if (source == lastLiveSource) return
        lastLiveSource = source
        liveTurnId++
        livePartialGate.reset()
        startTranslateWorker()
        finalRequests.trySend(source)
    }

    // ------------------------------------------------------------------ capture

    private fun startCapture(resultCode: Int, data: Intent) {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("화면 캡처 권한을 가져오지 못했습니다")
        // A fresh consent replaces any session the OCR was mirroring.
        val previous = projection
        projection = mp
        if (previous != null && previous !== mp) {
            try {
                previous.stop()
            } catch (e: Exception) {
                Log.w(TAG, "previous projection stop", e)
            }
        }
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

    /**
     * Opens the playback-capture recorder. RECORD_AUDIO is checked by MainActivity before the
     * service starts (and the whole builder is wrapped below), so lint's static path check is
     * silenced here rather than asking again at runtime.
     */
    @SuppressLint("MissingPermission")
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

    // ------------------------------------------------------------------ gemini live

    /**
     * v1.3.2: the WebSocket goes first.
     *
     * v1.3.1 opened the session only after the ML Kit translation models had been checked and
     * downloaded, so the app sat on "번역 모델 확인 중…" for as long as that took. Now the
     * connection is started in parallel with the local gate, the translation models are warmed
     * up in the background, and the status line shows how fast the session came up.
     */
    private suspend fun prepareGeminiLive(): Boolean {
        if (Prefs.apiKey(context, Prefs.Mode.GEMINI).isBlank()) {
            postStatus("Gemini 키가 없습니다 — 고급 설정에 키를 넣거나 내장 키가 있는 APK 를 설치해 주세요")
            return false
        }
        val started = SystemClock.elapsedRealtime()
        postStatus("Gemini 실시간 연결 중…")

        // 1) WebSocket 먼저: 게이트나 번역 모델을 기다리지 않습니다.
        val sessionReady = CompletableDeferred<String?>()
        scope.launch {
            val result = try {
                openLiveSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.message ?: "연결 오류"
            }
            if (!sessionReady.isCompleted) sessionReady.complete(result)
        }

        // 2) 그 사이 로컬 준비 — VAD 게이트(APK 에 들어 있음)와 번역 모델 대기 작업.
        prepareLiveGate()
        startTranslatorsAsync()

        // null 은 성공, 문자열은 실패 이유. 시간 초과는 완료되지 않은 채 남습니다.
        val outcome: String? = withTimeoutOrNull(LIVE_SETUP_TIMEOUT_MS * 2 + 2_000L) {
            sessionReady.await()
        }
        val error: String? = when {
            outcome != null -> outcome
            sessionReady.isCompleted -> null
            else -> "연결 시간 초과"
        }

        if (error != null) {
            closeLive()
            if (!active) return false
            Log.w(TAG, "gemini live setup failed: $error")
            postStatus("⚠ Gemini 연결 실패: $error")
            if (isAuthError(error)) {
                stopInternal("Gemini API 키를 확인해 주세요")
            } else {
                stopInternal("Gemini에 연결하지 못했습니다")
            }
            return false
        }

        liveConnectMs = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "gemini live connected in ${liveConnectMs}ms on ${liveProfile.model}")
        postStatus(
            "듣는 중 · Gemini 실시간 (연결 ${liveConnectMs}ms)" + translatorsNote() +
                " — 영어/일본어 소리를 재생하세요"
        )
        return active
    }

    /** " · 번역 모델 준비 중" until both ML Kit models are on the phone. */
    private fun translatorsNote(): String =
        if (liveTranslators[TranslateLanguage.JAPANESE] != null &&
            liveTranslators[TranslateLanguage.ENGLISH] != null
        ) {
            ""
        } else {
            " · 번역 모델은 뒤에서 준비 중"
        }

    /**
     * The Silero VAD that decides which 32 ms frames are speech. Only the small VAD model is
     * needed here (it ships inside the APK), not the 239 MB recognizer.
     */
    private fun prepareLiveGate() {
        if (liveGate != null) return
        val path = ModelStore.ensureVadModel(context)
        val engine = if (path != null) {
            try {
                Vad(
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = path.absolutePath,
                            threshold = 0.45f,
                            // The gate measures its own ~240 ms hangover; keep the model's own
                            // silence window short so the two do not add up.
                            minSilenceDuration = 0.1f,
                            minSpeechDuration = 0.15f,
                            windowSize = 512,
                            maxSpeechDuration = 30f
                        ),
                        sampleRate = SAMPLE_RATE,
                        numThreads = 1,
                        provider = "cpu",
                        debug = false
                    )
                )
            } catch (e: Throwable) {
                Log.w(TAG, "live silero vad unavailable, falling back to the energy gate", e)
                null
            }
        } else {
            Log.w(TAG, "vad model missing, falling back to the energy gate")
            null
        }
        liveVad = engine
        liveGate = if (engine != null) {
            SpeechGate(
                detector = object : SpeechGate.FrameSpeechDetector {
                    override fun isSpeech(frame: FloatArray): Boolean {
                        engine.acceptWaveform(frame)
                        return engine.isSpeechDetected()
                    }

                    override fun reset() {
                        try {
                            engine.reset()
                        } catch (e: Exception) {
                            Log.w(TAG, "live vad reset", e)
                        }
                    }
                }
            )
        } else {
            SpeechGate.energyOnly()
        }
    }

    /**
     * The Live transcription model answers in the spoken language, so the Korean line is made
     * on the phone by ML Kit ja->ko and en->ko. v1.3.2 downloads them in the background: the
     * connection never waits for them, and [translateAwait] waits only when a line needs one.
     */
    private fun startTranslatorsAsync() {
        val ready = CompletableDeferred<Unit>()
        translatorsReady = ready
        translatorsJob?.cancel()
        translatorsJob = scope.launch {
            try {
                if (liveTranslators[TranslateLanguage.JAPANESE] == null) {
                    ensureTranslator(TranslateLanguage.JAPANESE)
                        ?.let { liveTranslators[TranslateLanguage.JAPANESE] = it }
                }
                if (active && liveTranslators[TranslateLanguage.ENGLISH] == null) {
                    ensureTranslator(TranslateLanguage.ENGLISH)
                        ?.let { liveTranslators[TranslateLanguage.ENGLISH] = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "translation models not ready", e)
            } finally {
                if (!ready.isCompleted) ready.complete(Unit)
            }
            if (active && mode == Prefs.Mode.GEMINI) {
                postStatus(
                    "듣는 중 · Gemini 실시간 (연결 ${liveConnectMs}ms) — 영어/일본어 소리를 재생하세요"
                )
            }
        }
    }

    /** Translates finished lines in order, on its own coroutine, so capture is never blocked. */
    private fun startTranslateWorker() {
        if (translateWorker != null) return
        translateWorker = scope.launch {
            for (source in finalRequests) {
                if (!active) break
                if (source.isBlank()) continue
                val korean = translateAwait(source)
                if (korean.isBlank() || !active) continue
                addLine(korean)
                postLines(currentLines(null))
            }
        }
    }

    private fun ensureTranslator(language: String): Translator? {
        val client = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(language)
                .setTargetLanguage(TranslateLanguage.KOREAN)
                .build()
        )
        return try {
            Tasks.await(client.downloadModelIfNeeded(DownloadConditions.Builder().build()))
            client
        } catch (e: Exception) {
            Log.w(TAG, "translator $language unavailable", e)
            client.close()
            null
        }
    }

    /**
     * Opens a live session, preferring the streaming transcription model and falling back to
     * the conversational subtitle model (which answers with spoken Korean + its transcript).
     * Returns null when ready, or the failure text.
     */
    private suspend fun openLiveSession(): String? {
        val key = Prefs.apiKey(context, Prefs.Mode.GEMINI)
        if (key.isBlank()) return "API 키가 없습니다"
        val candidates = if (liveProfile == GeminiLiveProtocol.Profile.SUBTITLE_AGENT) {
            listOf(GeminiLiveProtocol.Profile.SUBTITLE_AGENT)
        } else {
            listOf(GeminiLiveProtocol.Profile.TRANSCRIBE, GeminiLiveProtocol.Profile.SUBTITLE_AGENT)
        }

        var lastError = "연결 시간 초과"
        for (profile in candidates) {
            if (!active) return "중지됨"
            val error = tryOpenSession(key, profile)
            if (error == null) {
                liveProfile = profile
                Log.i(TAG, "live session ready on ${profile.model}")
                return null
            }
            lastError = error
            Log.w(TAG, "live setup failed on ${profile.model}: $error")
            if (isAuthError(error)) return error
        }
        return lastError
    }

    private suspend fun tryOpenSession(
        key: String,
        profile: GeminiLiveProtocol.Profile
    ): String? {
        val ready = CompletableDeferred<String?>()
        val client = GeminiLiveClient(key, profile, object : GeminiLiveClient.Listener {
            override fun onReady() {
                if (!ready.isCompleted) ready.complete(null)
            }

            override fun onEvent(event: GeminiLiveProtocol.Event) {
                when (event) {
                    is GeminiLiveProtocol.Event.Failure -> {
                        if (!ready.isCompleted) {
                            ready.complete("${event.code} ${event.message}".trim())
                        } else {
                            postStatus("⚠ ${event.message}")
                        }
                    }

                    is GeminiLiveProtocol.Event.GoAway -> {
                        if (!ready.isCompleted) ready.complete("세션이 종료되었습니다")
                    }

                    else -> {
                        if (!liveEvents.offer(event)) {
                            liveEvents.poll()
                            liveEvents.offer(event)
                        }
                    }
                }
            }

            override fun onClosed(reason: String) {
                if (!ready.isCompleted) ready.complete(reason.ifBlank { "연결이 닫혔습니다" })
            }

            override fun onFailure(message: String) {
                if (!ready.isCompleted) ready.complete(message)
            }
        })
        liveClient = client
        client.connect()

        // `ready` completes with null on success or with a message on failure, so the timeout
        // itself is detected by "not completed yet" (a null value is a real success).
        withTimeoutOrNull(LIVE_SETUP_TIMEOUT_MS) { ready.await() }
        val error: String? = if (ready.isCompleted) ready.getCompleted() else "연결 시간 초과"
        if (error != null) {
            client.close()
            if (liveClient === client) liveClient = null
        }
        return error
    }

    /** Capture loop of the live engine: gate -> activityStart/audio/activityEnd. */
    private suspend fun listenLive() {
        val rec = audioRecord ?: return
        val gate = liveGate ?: return
        val raw = ShortArray(BLOCK_SAMPLES * sampleFactor)
        val mono = ShortArray(BLOCK_SAMPLES)
        val batch = ByteArrayOutputStream()

        while (active) {
            val client = liveClient
            if (client == null || client.isClosed || !client.isReady) {
                for (event in gate.flush()) applyGateEvent(event, batch)
                flushLiveBatch(batch, force = true)
                if (!reconnectLive()) return
                continue
            }

            val count = readBlock(rec, raw, mono)
            if (count < 0) break
            if (count == 0) continue
            if (paused) {
                for (event in gate.flush()) applyGateEvent(event, batch)
                flushLiveBatch(batch, force = true)
                continue
            }

            for (event in gate.accept(mono, count)) applyGateEvent(event, batch)
            flushLiveBatch(batch)
        }

        for (event in gate.flush()) applyGateEvent(event, batch)
        flushLiveBatch(batch, force = true)
    }

    private fun applyGateEvent(event: SpeechGate.Event, batch: ByteArrayOutputStream) {
        when (event) {
            is SpeechGate.Event.TurnStart -> {
                batch.reset()
                // New turn: the interim subtitle starts from an empty sentence.
                liveTurnId++
                livePartialGate.start()
                liveClient?.startTurn()
            }

            is SpeechGate.Event.Audio -> batch.write(pcmBytes(event.pcm, event.pcm.size))

            is SpeechGate.Event.TurnEnd -> {
                flushLiveBatch(batch, force = true)
                liveClient?.endTurn()
            }
        }
    }

    /** ~50 ms of audio per WebSocket message: the sooner a chunk leaves, the sooner the server hears it. */
    private fun flushLiveBatch(batch: ByteArrayOutputStream, force: Boolean = false) {
        if (batch.size() == 0) return
        if (!force && batch.size() < LIVE_BATCH_BYTES) return
        val pcm = batch.toByteArray()
        batch.reset()
        if (liveClient?.sendAudio(pcm) != true) {
            // Socket went away between two frames; the loop reconnects and the turn is dropped.
            Log.w(TAG, "live audio dropped (socket not ready)")
        }
    }

    private suspend fun reconnectLive(): Boolean {
        var attempt = 0
        while (active && attempt < LIVE_RECONNECT_ATTEMPTS) {
            attempt++
            postStatus("Gemini 연결이 끊겨 다시 연결하는 중… ($attempt)")
            val error = openLiveSession()
            if (error == null) {
                postStatus("듣는 중 · Gemini 실시간 — 영어/일본어 소리를 재생하세요")
                return true
            }
            if (isAuthError(error)) {
                postStatus("⚠ Gemini API 키가 올바르지 않습니다")
                stopInternal("Gemini API 키를 확인해 주세요")
                return false
            }
            delay(1000L * attempt)
        }
        if (!active) return false
        postStatus("⚠ Gemini 다시 연결에 실패했습니다")
        stopInternal("Gemini 연결이 끊겼습니다")
        return false
    }

    private fun startLiveWorker() {
        if (liveWorker != null) return
        startTranslateWorker()
        startPartialWorker()
        liveWorker = scope.launch {
            while (isActive) {
                val event: GeminiLiveProtocol.Event? = try {
                    liveEvents.poll(200, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                }
                if (event == null) continue
                if (!active) break
                when (event) {
                    is GeminiLiveProtocol.Event.InterimTranscript -> onLiveInterim(event.text)
                    is GeminiLiveProtocol.Event.Transcript -> onLiveTranscript(event.text)
                    is GeminiLiveProtocol.Event.ModelText -> onLiveModelText(event.text)
                    is GeminiLiveProtocol.Event.TurnComplete -> commitLiveSubtitle()
                    else -> Unit
                }
            }
        }
    }

    /**
     * A transcript of speech that is still going on. Translating every piece would be wasteful
     * and flicker, so [PartialSubtitleGate] picks the moments (~380 ms apart) and the newest
     * piece wins over any older one still waiting to be translated.
     */
    private fun onLiveInterim(raw: String) {
        if (completeMode()) {
            // v1.3.5 완성 문장 모드: 중간 조각은 화면에 덮어쓰지 않고 버퍼에만 모읍니다.
            val cleaned = cleanSourceForSentence(raw)
            if (cleaned.isEmpty()) return
            for (sentence in liveSentenceBuffer.accept(cleaned)) enqueueSourceLine(sentence)
            return
        }
        val cleaned = cleanSource(raw)
        if (cleaned.isEmpty()) return
        // Drop the line that was already finalized if the server repeats it at the front.
        val source = PartialSubtitleGate.dropPreviouslyHeard(cleaned, lastLiveSource)
        if (source.isEmpty()) return
        val due = livePartialGate.accept(source, android.os.SystemClock.elapsedRealtime()) ?: return
        partialRequests.trySend(liveTurnId to due)
    }

    /** Draws the Korean of an unfinished sentence as the newest line, until the final one lands. */
    private suspend fun consumePartialRequests() {
        for ((turn, source) in partialRequests) {
            if (!active) break
            if (turn != liveTurnId) continue          // final line already replaced it
            val korean = translateAwait(source)
            if (korean.isBlank() || !active) continue
            if (turn != liveTurnId) continue
            postLines(currentLines(korean))
        }
    }

    /** A finalized transcript in English or Japanese: queue it for translation. */
    private fun onLiveTranscript(raw: String) {
        if (completeMode()) {
            val cleaned = cleanSourceForSentence(raw)
            if (!cleaned.isEmpty()) {
                for (sentence in liveSentenceBuffer.accept(cleaned)) enqueueSourceLine(sentence)
            }
            // 확정된 발화이므로 남은 글자도 더 기다리지 않고 한 문장으로 내보냅니다.
            for (sentence in liveSentenceBuffer.flush()) enqueueSourceLine(sentence)
            liveTurnId++
            livePartialGate.reset()
            return
        }
        val source = cleanSource(raw)
        if (source.isEmpty()) return
        if (source == lastLiveSource) return
        lastLiveSource = source
        // The line is final now: drop the half-sentence and its place on screen.
        liveTurnId++
        livePartialGate.reset()
        startTranslateWorker()
        finalRequests.trySend(source)
    }

    /**
     * v1.3.5: "완성 문장만 보기" 모드인지. 설정에서 바꾸면 다음 문장부터 바로 적용되도록
     * 이벤트를 처리할 때마다 읽습니다(SharedPreferences 는 메모리 값을 읽으므로 가볍습니다).
     */
    private fun completeMode(): Boolean =
        Prefs.subtitleStyle(context) == Prefs.SubtitleStyle.COMPLETE

    /** 완성된 원문 한 문장을 번역 작업줄에 넣습니다. 화면에는 번역된 한국어만 한 줄씩 올라갑니다. */
    private fun enqueueSourceLine(sentence: String) {
        val source = cleanSource(sentence)
        if (source.isEmpty()) return
        if (source == lastLiveSource) return
        lastLiveSource = source
        startTranslateWorker()
        finalRequests.trySend(source)
    }

    /** 모델이 바로 쓴 한국어 자막 한 문장을 화면에 더합니다. */
    private fun postKoreanLine(line: String) {
        if (line.isBlank() || !active) return
        addLine(line)
        postLines(currentLines(null))
    }

    /** Text the model itself produced (the subtitle-agent profile writes Korean directly). */
    private fun onLiveModelText(text: String) {
        if (!koreanPattern.containsMatchIn(text)) {
            // A non-Korean model turn: treat it like a transcript instead.
            onLiveTranscript(text)
            return
        }
        if (completeMode()) {
            // v1.3.5: 모델이 스스로 쓴 한국어 자막도 문장이 끝날 때까지 모아 둡니다.
            for (line in liveKoreanBuffer.accept(text)) postKoreanLine(line)
            return
        }
        synchronized(liveSubtitle) {
            val piece = text.trim()
            val current = liveSubtitle.toString()
            when {
                current.isEmpty() -> liveSubtitle.append(piece)
                // A cumulative transcript replaces what we already have.
                piece.startsWith(current) -> {
                    liveSubtitle.setLength(0)
                    liveSubtitle.append(piece)
                }
                // The same tail repeated: nothing new.
                current.endsWith(piece) -> Unit
                // Otherwise it is the next piece of a streamed answer.
                liveSubtitle.length < 200 -> liveSubtitle.append(' ').append(piece)
            }
            postLines(currentLines(liveSubtitle.toString().take(160)))
        }
    }

    private fun commitLiveSubtitle() {
        if (completeMode()) {
            // 발화가 끝났습니다: 남은 원문/한국어를 완성 문장으로 떨어뜨리고 다음 발화를 준비합니다.
            for (sentence in liveSentenceBuffer.flush()) enqueueSourceLine(sentence)
            for (line in liveKoreanBuffer.flush()) postKoreanLine(line)
            liveSentenceBuffer.startTurn()
            liveKoreanBuffer.startTurn()
            livePartialGate.reset()
            liveTurnId++
            return
        }
        val text = synchronized(liveSubtitle) {
            val value = liveSubtitle.toString()
            liveSubtitle.setLength(0)
            value
        }
        livePartialGate.reset()
        liveTurnId++
        // 모드를 오가도 섞이지 않도록 버퍼도 함께 비웁니다.
        liveSentenceBuffer.startTurn()
        liveKoreanBuffer.startTurn()
        if (text.isBlank()) return
        addLine(text)
        postLines(currentLines(null))
    }

    /** The half-sentence lines share one consumer, whichever engine produces them. */
    private fun startPartialWorker() {
        if (partialWorker != null) return
        partialWorker = scope.launch { consumePartialRequests() }
    }

    /**
     * Translates one line with the ML Kit models. When the background download is still going
     * it waits for it (bounded), so a line that arrived early is not lost.
     */
    private suspend fun translateAwait(source: String): String {
        withTimeoutOrNull(TRANSLATOR_READY_WAIT_MS) { translatorsReady.await() }
        val language = detectSourceLanguage(source)
        val client = liveTranslators[language]
            ?: liveTranslators.values.firstOrNull()
            ?: return ""
        return try {
            // ML Kit translators are shared by the capture loop and the interim coroutine.
            synchronized(translateLock) { Tasks.await(client.translate(source)).trim() }
        } catch (e: Exception) {
            Log.w(TAG, "live translate failed", e)
            ""
        }
    }

    private fun detectSourceLanguage(text: String): String = when {
        kanaPattern.containsMatchIn(text) -> TranslateLanguage.JAPANESE
        latinPattern.containsMatchIn(text) -> TranslateLanguage.ENGLISH
        // Kanji only: in this app that is Japanese dialogue, never Chinese.
        else -> TranslateLanguage.JAPANESE
    }

    private fun cleanSource(raw: String): String {
        if (raw.isBlank()) return ""
        var text = tagPattern.replace(raw, " ")
        text = text.replace(Regex("\\s+"), " ").trim()
        text = text.trim('。', '、', ',', '.', ' ', '\n')
        if (text.length < 2) return ""
        if (bracketsOnly.matches(text)) return ""
        if (!japanesePattern.containsMatchIn(text) && !latinPattern.containsMatchIn(text)) return ""
        return text.take(200)
    }

    /**
     * v1.3.5: 완성 문장 모드에서 문장 조립기에 넣을 원문 다듬기.
     * 문장이 끝났는지 판단해야 하므로 [cleanSource] 와 달리 **끝 문장부호를 지우지 않습니다.**
     */
    private fun cleanSourceForSentence(raw: String): String {
        if (raw.isBlank()) return ""
        var text = tagPattern.replace(raw, " ")
        text = text.replace(Regex("\\s+"), " ").trim()
        text = text.trimStart('、', ',', ' ', '\n')
        // 한 글자 조각도 버리지 않습니다(증분형 중간 자막의 첫 조각이 잘리지 않도록).
        if (text.isEmpty()) return ""
        if (bracketsOnly.matches(text)) return ""
        if (!japanesePattern.containsMatchIn(text) && !latinPattern.containsMatchIn(text)) return ""
        return text.take(600)
    }

    private fun closeLive() {
        try {
            liveClient?.close()
        } catch (e: Exception) {
            Log.w(TAG, "live client close", e)
        }
        liveClient = null
    }

    private fun isAuthError(message: String): Boolean {
        val text = message.lowercase()
        return text.contains("api key") || text.contains("api_key") ||
            text.contains("403") || text.contains("401") ||
            text.contains("permission_denied") || text.contains("unauthenticated")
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
        liveEvents.clear()
        livePartialGate.reset()
        liveTurnId++
        speechEngine?.stop()
        speechEngine = null
        translateWorker?.cancel()
        translateWorker = null
        partialWorker?.cancel()
        partialWorker = null
        translatorsJob?.cancel()
        translatorsJob = null
        liveGate?.reset()
        closeLive()
        releaseAudio()
        job?.cancel()
        job = null
        aiWorker?.cancel()
        aiWorker = null
        offlineWorker?.cancel()
        offlineWorker = null
        liveWorker?.cancel()
        liveWorker = null
        postStopped(reason)
    }

    private fun releaseAudio(stopProjection: Boolean = true) {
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
        if (!stopProjection) return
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

        /** Gemini Live: how long setup may take, audio per message, reconnect attempts. */
        private const val LIVE_SETUP_TIMEOUT_MS = 12_000L
        private const val LIVE_BATCH_BYTES = 1_600 // 50 ms of 16 kHz 16-bit mono
        private const val LIVE_RECONNECT_ATTEMPTS = 4

        /** How long a finished line waits for the ML Kit models to finish downloading. */
        private const val TRANSLATOR_READY_WAIT_MS = 60_000L

        private val tagPattern = Regex("<\\|[^|]*\\|>")
        private val japanesePattern = Regex("[\\u3040-\\u30ff\\u4e00-\\u9fff]")
        private val kanaPattern = Regex("[\\u3040-\\u30ff]")
        private val latinPattern = Regex("[A-Za-z]")
        private val koreanPattern = Regex("[가-힣]")
        private val bracketsOnly = Regex("^[\\[\\(（【].*[\\]\\)）】]$")
    }
}
