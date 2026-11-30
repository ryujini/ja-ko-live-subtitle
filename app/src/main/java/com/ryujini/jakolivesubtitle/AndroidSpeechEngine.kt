package com.ryujini.jakolivesubtitle

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.io.FileOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The on-device recognizer option: Android's own [SpeechRecognizer] (the one the system
 * keyboard uses, free and with no API key) fed with the sound this app already captures from
 * the phone's playback.
 *
 * A `SpeechRecognizer` normally listens to the microphone. Since Android 8 its service can
 * read the audio from a file descriptor instead ([RecognizerIntent.EXTRA_AUDIO_SOURCE]), so
 * the same 16 kHz PCM that the playback capture produced is written into a pipe and the
 * recognizer transcribes exactly what the drama is playing, not the room.
 *
 * Recognition is continuous: every time a sentence comes back (or the service reports the
 * normal "no match / speech timeout"), listening immediately starts again with a fresh pipe.
 * Only errors that cannot be recovered from (no service, unsupported language, an
 * implementation that ignores the audio source, missing permission) end the session, and the
 * caller then falls back to the bundled SenseVoice engine.
 */
class AndroidSpeechEngine(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        /** Listening started for the first time this session. */
        fun onReady()

        /** A sentence that is still being spoken. */
        fun onPartial(text: String)

        /** A finished Japanese sentence. */
        fun onFinal(text: String)

        /** The recognizer stopped by itself after an error that cannot be recovered from. */
        fun onUnavailable(reason: String)
    }

    private val main = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var readEnd: ParcelFileDescriptor? = null
    private var writeEnd: ParcelFileDescriptor? = null
    private var writer: Thread? = null

    private val audioQueue = LinkedBlockingQueue<ByteArray>(24)

    @Volatile
    private var listening = false

    @Volatile
    private var stopped = false

    @Volatile
    private var announced = false

    private var onDevice = false
    private var restartCount = 0
    private var hardErrors = 0

    /** Starts the engine; false (and [Listener.onUnavailable]) when no recognizer exists. */
    fun start(): Boolean {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            deliver { it.onUnavailable("이 폰에 음성 인식 서비스가 없습니다") }
            return false
        }
        stopped = false
        onDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val created = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && onDevice) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (e: Exception) {
            Log.w(TAG, "cannot create recognizer", e)
            try {
                SpeechRecognizer.createSpeechRecognizer(context)
            } catch (e2: Exception) {
                deliver { it.onUnavailable("음성 인식을 시작하지 못했습니다") }
                return false
            }
        }
        recognizer = created
        created.setRecognitionListener(RecognitionListenerImpl())
        main.post { startListening() }
        return true
    }

    /** Feeds captured 16 kHz mono PCM. Ignored while the recognizer is between sentences. */
    fun feed(pcm: ByteArray) {
        if (!listening || stopped || pcm.isEmpty()) return
        if (!audioQueue.offer(pcm)) {
            // The recognizer fell behind: keep the freshest sound.
            audioQueue.poll()
            audioQueue.offer(pcm)
        }
    }

    fun stop() {
        stopped = true
        listening = false
        audioQueue.clear()
        val engine = recognizer
        recognizer = null
        try {
            engine?.stopListening()
        } catch (e: Exception) {
            Log.w(TAG, "stopListening", e)
        }
        try {
            engine?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "cancel", e)
        }
        try {
            engine?.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "destroy", e)
        }
        closePipe()
    }

    // ------------------------------------------------------------------ listening

    private fun startListening() {
        if (stopped) return
        val engine = recognizer ?: return
        closePipe()
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (e: Exception) {
            Log.w(TAG, "pipe failed", e)
            fail("오디오 파이프를 열지 못했습니다")
            return
        }
        readEnd = pipe[0]
        writeEnd = pipe[1]
        startWriter(pipe[1])
        val intent = buildIntent(pipe[0])
        try {
            engine.startListening(intent)
            listening = true
        } catch (e: Exception) {
            Log.w(TAG, "startListening failed", e)
            fail("음성 인식을 시작하지 못했습니다")
        }
    }

    /**
     * The recognizer reads this stream. The write end stays in this process; when it is closed
     * the recognizer sees the end of the audio and finalizes the sentence.
     */
    private fun startWriter(fd: ParcelFileDescriptor) {
        closeWriter()
        val thread = Thread {
            var out: FileOutputStream? = null
            try {
                out = FileOutputStream(fd.fileDescriptor)
                while (!stopped) {
                    val chunk = audioQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    out.write(chunk)
                }
            } catch (e: InterruptedException) {
                // stopping
            } catch (e: Exception) {
                // The recognizer closed its side; the next sentence opens a new pipe.
                Log.d(TAG, "audio pipe closed: ${e.message}")
            } finally {
                try {
                    out?.close()
                } catch (e: Exception) {
                    Log.d(TAG, "writer close", e)
                }
            }
        }
        thread.isDaemon = true
        thread.name = "jako-speech-writer"
        writer = thread
        thread.start()
    }

    private fun buildIntent(source: ParcelFileDescriptor): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // Free and key-less: never ask a cloud Gemini/OpenAI service.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(
                    RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                putExtra(
                    RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE,
                    CaptionEngine.SAMPLE_RATE
                )
            }
        }

    private fun scheduleRestart(delayMs: Long = 90L) {
        if (stopped) return
        main.postDelayed({
            if (!stopped) startListening()
        }, delayMs)
    }

    private fun fail(reason: String) {
        if (stopped) return
        listening = false
        closePipe()
        deliver { it.onUnavailable(reason) }
    }

    private fun closePipe() {
        closeWriter()
        try {
            readEnd?.close()
        } catch (e: Exception) {
            Log.d(TAG, "readEnd close", e)
        }
        readEnd = null
        try {
            writeEnd?.close()
        } catch (e: Exception) {
            Log.d(TAG, "writeEnd close", e)
        }
        writeEnd = null
    }

    private fun closeWriter() {
        val thread = writer ?: return
        writer = null
        thread.interrupt()
    }

    private fun deliver(block: (Listener) -> Unit) {
        main.post { block(listener) }
    }

    private fun onTerminalError(code: Int): String? = when (code) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 필요합니다"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "이 폰에 일본어 음성 인식이 없습니다"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "일본어 인식 모델을 내려받아야 합니다 (설정 > 음성 인식)"
        SpeechRecognizer.ERROR_CLIENT -> "이 폰의 음성 인식이 재생 소리를 받지 못합니다"
        else -> null
    }

    private inner class RecognitionListenerImpl : RecognitionListener {

        override fun onReadyForSpeech(params: Bundle?) {
            restartCount = 0
            if (!announced) {
                announced = true
                deliver { it.onReady() }
            }
        }

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            // The recognizer consumed what it needed; the result arrives next.
            listening = false
        }

        override fun onError(error: Int) {
            listening = false
            closePipe()
            val terminal = onTerminalError(error)
            if (terminal != null) {
                hardErrors++
                Log.w(TAG, "recognizer error $error: $terminal")
                if (hardErrors >= 2 || error != SpeechRecognizer.ERROR_CLIENT) {
                    fail("$terminal ($error)")
                } else {
                    // A single ERROR_CLIENT can be a service hiccup; try once more.
                    scheduleRestart(300L)
                }
                return
            }
            restartCount++
            // NO_MATCH / SPEECH_TIMEOUT / network blips are normal between drama lines.
            scheduleRestart(if (restartCount > 40) 400L else 90L)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            restartCount = 0
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }
            if (!text.isNullOrBlank()) deliver { it.onFinal(text) }
            closePipe()
            scheduleRestart(60L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }
            if (!text.isNullOrBlank()) deliver { it.onPartial(text) }
            // The recognizer keeps reading until the caller closes the pipe; nothing to do.
            listening = true
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        private const val TAG = "AndroidSpeechEngine"
    }
}
