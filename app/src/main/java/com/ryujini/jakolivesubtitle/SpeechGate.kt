package com.ryujini.jakolivesubtitle

import java.util.ArrayDeque
import kotlin.math.min

/**
 * On-device speech gate that sits between playback capture and the cloud.
 *
 * Only the parts of the soundtrack where somebody actually talks are worth uploading, so this
 * class decides, 512 samples (32 ms) at a time, whether the current frame belongs to a spoken
 * turn:
 *
 *  - every frame is high-pass filtered (~100 Hz) to take the music bass out,
 *  - a frame counts as speech when the RMS level is above a floor **and** the Silero VAD
 *    ([detector]) says a voice is present,
 *  - a turn only opens after [minSpeechMs] of speech, so a door slam or a single music hit
 *    never reaches the network,
 *  - the previous [preRollMs] of audio is kept in a ring buffer and sent first, so the first
 *    syllable of the line is not cut off,
 *  - the turn closes after [hangoverMs] of silence (or [maxTurnMs] of continuous speech), and
 *    the caller is told with [Event.TurnEnd] so the subtitle can be finalized right away.
 *
 * The timings are deliberately short: a subtitle that arrives a beat early is worth more to
 * the viewer than a perfectly trimmed one. ~240 ms of silence ends a line (a comma-length
 * pause is enough), ~4.8 s of unbroken speech is flushed so a monologue still gets lines, and
 * 150 ms of audio before the first syllable is kept so the opening consonant is not lost.
 *
 * Calls are converted into [Event]s; nothing here touches Android, so the whole thing is
 * covered by JVM unit tests.
 */
class SpeechGate(
    private val detector: FrameSpeechDetector,
    private val filter: HighPassFilter = HighPassFilter(),
    private val sampleRate: Int = 16_000,
    private val frameSamples: Int = 512,
    private val preRollMs: Int = 150,
    private val hangoverMs: Int = 240,
    private val minSpeechMs: Int = 180,
    private val maxTurnMs: Int = 4_800,
    private val rmsFloor: Double = 90.0
) {

    /** Frame-level voice detector (the Silero VAD adapter in the app, a fake in tests). */
    interface FrameSpeechDetector {
        fun isSpeech(frame: FloatArray): Boolean

        /** Called when a turn ends so the detector starts the next one clean. */
        fun reset() {}
    }

    sealed class Event {
        /** Speech started; the whole turn from here on is worth streaming. */
        object TurnStart : Event()

        /** 32 ms of filtered PCM that belongs to the open turn. */
        data class Audio(val pcm: ShortArray) : Event()

        /** The speaker stopped: finalize the subtitle now. */
        object TurnEnd : Event()
    }

    private val pending = ShortArray(frameSamples)
    private var pendingCount = 0

    private val preRoll = ArrayDeque<ShortArray>()
    private var turnOpen = false
    private var voicedMs = 0
    private var silenceMs = 0
    private var turnMs = 0

    val isTurnOpen: Boolean get() = turnOpen

    /** Feeds [count] captured samples; returns what the caller should send to the cloud. */
    fun accept(samples: ShortArray, count: Int = samples.size): List<Event> {
        if (count <= 0) return emptyList()
        val out = ArrayList<Event>(4)
        val filtered = filter.process(samples, count)
        var index = 0
        while (index < count) {
            val take = min(frameSamples - pendingCount, count - index)
            System.arraycopy(filtered, index, pending, pendingCount, take)
            pendingCount += take
            index += take
            if (pendingCount == frameSamples) {
                processFrame(pending.copyOf(), out)
                pendingCount = 0
            }
        }
        return out
    }

    /** Ends an open turn (stop, pause, capture lost). */
    fun flush(): List<Event> {
        pendingCount = 0
        preRoll.clear()
        voicedMs = 0
        silenceMs = 0
        if (!turnOpen) return emptyList()
        turnOpen = false
        turnMs = 0
        detector.reset()
        return listOf(Event.TurnEnd)
    }

    /** Forgets everything, e.g. after a reconnect where the server has no history. */
    fun reset() {
        flush()
        filter.reset()
    }

    private fun processFrame(frame: ShortArray, out: MutableList<Event>) {
        val frameMs = frame.size * 1000 / sampleRate
        val speech = rmsLevel(frame) >= rmsFloor && detector.isSpeech(frame.toFloats())

        if (!turnOpen) {
            preRoll.addLast(frame)
            while (preRoll.size * frameMs > preRollMs) preRoll.removeFirst()
            if (speech) {
                voicedMs += frameMs
                if (voicedMs >= minSpeechMs) openTurn(out, frameMs)
            } else {
                voicedMs = 0
            }
            return
        }

        out.add(Event.Audio(frame))
        turnMs += frameMs
        if (speech) silenceMs = 0 else silenceMs += frameMs
        if (silenceMs >= hangoverMs || turnMs >= maxTurnMs) closeTurn(out)
    }

    private fun openTurn(out: MutableList<Event>, frameMs: Int) {
        turnOpen = true
        turnMs = 0
        silenceMs = 0
        out.add(Event.TurnStart)
        while (preRoll.isNotEmpty()) {
            val frame = preRoll.removeFirst()
            out.add(Event.Audio(frame))
            turnMs += frameMs
        }
    }

    private fun closeTurn(out: MutableList<Event>) {
        turnOpen = false
        voicedMs = 0
        silenceMs = 0
        turnMs = 0
        preRoll.clear()
        detector.reset()
        out.add(Event.TurnEnd)
    }

    private fun ShortArray.toFloats(): FloatArray {
        val out = FloatArray(size)
        for (i in indices) out[i] = this[i] / 32768f
        return out
    }

    companion object {
        /**
         * Gate that relies on the RMS level alone, for phones where the Silero model could not
         * be loaded: silence and quiet music still never reach the network.
         */
        fun energyOnly(
            filter: HighPassFilter = HighPassFilter(),
            sampleRate: Int = 16_000
        ): SpeechGate = SpeechGate(
            detector = object : FrameSpeechDetector {
                override fun isSpeech(frame: FloatArray): Boolean = true
            },
            filter = filter,
            sampleRate = sampleRate,
            rmsFloor = 260.0
        )
    }
}
