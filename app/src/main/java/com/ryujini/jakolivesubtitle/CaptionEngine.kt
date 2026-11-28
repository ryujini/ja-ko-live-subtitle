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
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.ArrayDeque
import kotlin.math.max

/**
 * Captures the phone's own playback audio (AudioPlaybackCapture), recognizes Japanese with an
 * offline Vosk model, translates it to Korean on-device with ML Kit and reports up to three
 * subtitle lines to the listener.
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

    private var model: Model? = null
    private var translator: Translator? = null
    private var projection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var recognizer: Recognizer? = null
    private var sampleFactor = 1

    @Volatile
    private var active = false

    @Volatile
    private var paused = false

    private val lines = ArrayDeque<String>()

    val isActive: Boolean get() = active
    val isPaused: Boolean get() = paused

    fun linesSnapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun start(resultCode: Int, data: Intent) {
        if (active) {
            if (paused) {
                resume()
            }
            return
        }
        active = true
        paused = false
        job = scope.launch {
            try {
                prepare()
                if (!active) return@launch
                startCapture(resultCode, data)
                listen()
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
        postStatus("듣는 중 — 일본어 소리를 재생하세요")
    }

    /** User asked to stop: no onStopped callback. */
    fun stop() {
        active = false
        paused = false
        job?.cancel()
        job = null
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

    private suspend fun prepare() {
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
        recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
        rec.startRecording()
        postStatus("듣는 중 — 일본어 소리를 재생하세요")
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

    private fun listen() {
        val rec = audioRecord ?: return
        val recog = recognizer ?: return

        val chunk = 2_048
        val raw = ShortArray(chunk * sampleFactor)
        val mono = ShortArray(chunk)
        var lastPartialAt = 0L
        var lastPartial = ""

        while (active) {
            val read = rec.read(raw, 0, raw.size)
            if (read < 0) {
                Log.w(TAG, "AudioRecord read error $read")
                break
            }
            if (read == 0) {
                Thread.sleep(10)
                continue
            }
            val count = if (sampleFactor > 1) {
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
            if (count <= 0) continue

            // While paused we still drain the buffer so the next listen starts fresh.
            if (paused) continue

            val bytes = toBytes(mono, count)
            val isFinal = recog.acceptWaveForm(bytes, bytes.size)
            val now = System.currentTimeMillis()

            if (isFinal) {
                val text = jsonField(recog.result, "text")
                lastPartial = ""
                if (text.isNotBlank()) {
                    val korean = translate(text)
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
                    val korean = translate(partial)
                    if (korean.isNotBlank()) postLines(currentLines(korean))
                }
            }
        }
    }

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

    private fun translate(text: String): String {
        val client = translator ?: return ""
        return try {
            Tasks.await(client.translate(text)).trim()
        } catch (e: Exception) {
            Log.e(TAG, "translate failed", e)
            ""
        }
    }

    private fun toBytes(samples: ShortArray, count: Int): ByteArray {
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
        releaseAudio()
        job?.cancel()
        job = null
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
    }
}
