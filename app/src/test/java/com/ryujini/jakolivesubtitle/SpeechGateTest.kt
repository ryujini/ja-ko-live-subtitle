package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The speech gate decides what is uploaded, so these tests are about money as much as about
 * subtitles: silence, music and single sound effects must never open a turn.
 */
class SpeechGateTest {

    private val frameSamples = 512          // 32 ms at 16 kHz
    private val frameMs = 32

    /** Loud alternating signal: survives the high-pass and looks like a voice to the fake VAD. */
    private fun speechFrame(): ShortArray =
        ShortArray(frameSamples) { i -> if ((i / 16) % 2 == 0) 6000 else -6000 }

    private fun quietFrame(): ShortArray = ShortArray(frameSamples) { 0 }

    private fun quietNoise(): ShortArray =
        ShortArray(frameSamples) { i -> if ((i / 16) % 2 == 0) 60 else -60 }

    private class FakeDetector(private var speech: Boolean) : SpeechGate.FrameSpeechDetector {
        var resets = 0
        fun set(value: Boolean) {
            speech = value
        }

        override fun isSpeech(frame: FloatArray): Boolean = speech

        override fun reset() {
            resets++
        }
    }

    private fun gate(detector: SpeechGate.FrameSpeechDetector) = SpeechGate(
        detector = detector,
        frameSamples = frameSamples,
        preRollMs = 250,
        hangoverMs = 450,
        minSpeechMs = 180
    )

    @Test
    fun `silence never reaches the cloud`() {
        val gate = gate(FakeDetector(true)) // even a VAD stuck on "speech" cannot open a turn
        val events = ArrayList<SpeechGate.Event>()
        repeat(50) { events += gate.accept(quietFrame()) }

        assertTrue(events.isEmpty())
    }

    @Test
    fun `speech opens a turn and streams whole frames`() {
        val gate = gate(FakeDetector(true))
        val events = ArrayList<SpeechGate.Event>()
        repeat(10) { events += gate.accept(speechFrame()) }

        assertEquals(SpeechGate.Event.TurnStart, events.first())
        val audio = events.filterIsInstance<SpeechGate.Event.Audio>()
        assertTrue("expected audio frames, got ${events.size} events", audio.isNotEmpty())
        assertTrue(audio.all { it.pcm.size == frameSamples })
    }

    @Test
    fun `frame before the first speech is sent as pre-roll`() {
        val detector = FakeDetector(false)
        val gate = gate(detector)
        val events = ArrayList<SpeechGate.Event>()
        repeat(8) { events += gate.accept(speechFrame()) } // still below minSpeechMs
        detector.set(true)
        repeat(6) { events += gate.accept(speechFrame()) } // crosses minSpeechMs

        val start = events.indexOfFirst { it == SpeechGate.Event.TurnStart }
        assertTrue("turn never opened", start >= 0)
        // Pre-roll (~250 ms, i.e. 7 frames of 32 ms) plus the frame that opened the turn.
        val audio = events.drop(start).filterIsInstance<SpeechGate.Event.Audio>()
        assertTrue("pre-roll missing: ${audio.size} frames", audio.size >= 6)
        assertTrue("pre-roll too long: ${audio.size} frames", audio.size <= 9)
    }

    @Test
    fun `single sound effect shorter than minSpeechMs is dropped`() {
        val detector = FakeDetector(true)
        val gate = gate(detector)
        val events = ArrayList<SpeechGate.Event>()
        repeat(3) { events += gate.accept(speechFrame()) }   // 96 ms: a door slam
        detector.set(false)
        repeat(30) { events += gate.accept(quietFrame()) }

        assertTrue(events.isEmpty())
    }

    @Test
    fun `turn ends after the hangover silence`() {
        val detector = FakeDetector(true)
        val gate = gate(detector)
        val events = ArrayList<SpeechGate.Event>()
        repeat(20) { events += gate.accept(speechFrame()) } // ~640 ms of speech
        detector.set(false)

        val silentFrames = (450 / frameMs) + 3
        var endedAt = -1
        repeat(silentFrames) { index ->
            val batch = gate.accept(quietFrame())
            if (batch.contains(SpeechGate.Event.TurnEnd) && endedAt < 0) endedAt = index
            events += batch
        }

        assertTrue("turn did not end", endedAt >= 0)
        // ~450 ms of silence, never much more.
        assertTrue("ended too late: $endedAt frames", endedAt <= (450 / frameMs) + 2)
        assertTrue(detector.resets > 0)
    }

    @Test
    fun `audio is not sent between turns`() {
        val detector = FakeDetector(true)
        val gate = gate(detector)
        repeat(20) { gate.accept(speechFrame()) }
        detector.set(false)
        repeat(20) { gate.accept(quietFrame()) }

        // Now in silence, after the turn closed: nothing may leave.
        assertTrue(gate.accept(quietFrame()).isEmpty())
    }

    @Test
    fun `very long speech is cut at maxTurnMs`() {
        val detector = FakeDetector(true)
        val gate = SpeechGate(
            detector = detector,
            frameSamples = frameSamples,
            hangoverMs = 450,
            minSpeechMs = 180,
            maxTurnMs = 1_000
        )
        val events = ArrayList<SpeechGate.Event>()
        repeat(60) { events += gate.accept(speechFrame()) } // ~1.9 s of unbroken speech

        assertTrue(events.contains(SpeechGate.Event.TurnEnd))
        assertTrue(
            "second turn should open after the cut",
            events.drop(events.indexOf(SpeechGate.Event.TurnEnd))
                .contains(SpeechGate.Event.TurnStart)
        )
    }

    @Test
    fun `quiet noise is below the energy floor even with a stuck detector`() {
        val gate = gate(FakeDetector(true))
        val events = ArrayList<SpeechGate.Event>()
        repeat(40) { events += gate.accept(quietNoise()) }

        assertTrue(events.isEmpty())
    }

    @Test
    fun `energy only gate still passes loud speech and drops silence`() {
        val gate = SpeechGate.energyOnly()
        assertTrue(gate.accept(quietFrame()).isEmpty())
        val events = ArrayList<SpeechGate.Event>()
        repeat(20) { events += gate.accept(speechFrame()) }
        assertTrue(events.contains(SpeechGate.Event.TurnStart))
    }

    // ---------------------------------------------------------------- v1.3.1 기본 타이밍

    @Test
    fun `default timings close a line about 240 ms after the voice stops`() {
        val detector = FakeDetector(true)
        val gate = SpeechGate(detector = detector, frameSamples = frameSamples)
        repeat(30) { gate.accept(speechFrame()) }   // ~1 s of speech
        detector.set(false)

        var endedAt = -1
        var index = 0
        while (index < 40 && endedAt < 0) {
            if (gate.accept(quietFrame()).contains(SpeechGate.Event.TurnEnd)) endedAt = index
            index++
        }

        assertTrue("turn did not end", endedAt >= 0)
        assertTrue("ended too early: $endedAt frames", endedAt >= (240 / frameMs) - 2)
        // The old 450 ms hangover must be gone; a line may not dawdle for half a second.
        assertTrue("ended too late: $endedAt frames", endedAt <= (240 / frameMs) + 2)
    }

    @Test
    fun `default timings flush unbroken speech after about five seconds`() {
        val detector = FakeDetector(true)
        val gate = SpeechGate(detector = detector, frameSamples = frameSamples)

        var endedAt = -1
        var index = 0
        while (index < 400 && endedAt < 0) {
            if (gate.accept(speechFrame()).contains(SpeechGate.Event.TurnEnd)) endedAt = index
            index++
        }

        assertTrue("long speech was never flushed", endedAt >= 0)
        assertTrue("flushed too early: $endedAt frames", endedAt >= 4_000 / frameMs)
        assertTrue("flushed too late: $endedAt frames", endedAt <= (4_800 / frameMs) + 2)
    }

    @Test
    fun `default pre-roll keeps a short run-up before the first syllable`() {
        val detector = FakeDetector(false)
        val gate = SpeechGate(detector = detector, frameSamples = frameSamples)
        val events = ArrayList<SpeechGate.Event>()
        repeat(10) { events += gate.accept(speechFrame()) }
        detector.set(true)
        repeat(6) { events += gate.accept(speechFrame()) }

        val start = events.indexOfFirst { it == SpeechGate.Event.TurnStart }
        assertTrue("turn never opened", start >= 0)
        val audio = events.drop(start).filterIsInstance<SpeechGate.Event.Audio>()
        assertTrue("pre-roll missing: ${audio.size} frames", audio.size >= 3)
        assertTrue("pre-roll too long: ${audio.size} frames", audio.size <= 6)
    }

    @Test
    fun `flush closes an open turn once`() {
        val gate = gate(FakeDetector(true))
        repeat(20) { gate.accept(speechFrame()) }

        assertEquals(listOf(SpeechGate.Event.TurnEnd), gate.flush())
        assertTrue(gate.flush().isEmpty())
        assertFalse(gate.isTurnOpen)
    }
}
