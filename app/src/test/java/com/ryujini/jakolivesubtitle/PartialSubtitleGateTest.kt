package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Interim subtitles are what make a live caption feel live, so these tests pin down when a
 * growing sentence is translated: at once at the start of a turn, then every ~380 ms, and never
 * for a piece that barely changed.
 */
class PartialSubtitleGateTest {

    private fun opened(detector: PartialSubtitleGate = PartialSubtitleGate()): PartialSubtitleGate {
        detector.start()
        return detector
    }

    @Test
    fun `first partial of a turn goes out at once`() {
        val gate = opened()

        assertEquals("今日はいい天気です", gate.accept("今日はいい天気です", 1_000))
        assertTrue(gate.isOpen)
    }

    @Test
    fun `a too short piece waits for a few more characters`() {
        val gate = opened()

        assertNull(gate.accept("はい", 0))
        assertEquals("はいそうです", gate.accept("はいそうです", 60))
    }

    @Test
    fun `next piece waits for the translation interval`() {
        val gate = opened()
        gate.accept("これはテストです", 0)

        // Big enough change, but only 200 ms later: hold it back.
        assertNull(gate.accept("これはテストですよ本当に", 200))
        assertEquals("これはテストですよ本当に", gate.accept("これはテストですよ本当に", 400))
    }

    @Test
    fun `a piece that barely grew is skipped even after the interval`() {
        val gate = opened()
        gate.accept("ああああ", 0)

        assertNull(gate.accept("あああああ", 1_000))            // +1 character
        assertNull(gate.accept("ああああああ", 2_000))          // +1 more
        assertEquals("ああああああああ", gate.accept("ああああああああ", 3_000)) // +2 since
    }

    @Test
    fun `cumulative interim replaces the sentence instead of repeating it`() {
        val gate = opened()
        gate.accept("今日はいい天気", 0)

        gate.accept("今日はいい天気ですね", 400)

        assertEquals("今日はいい天気ですね", gate.sourceText())
    }

    @Test
    fun `incremental interim is joined with a space`() {
        val gate = opened()
        gate.accept("今日はいい天気", 0)

        gate.accept("ですね", 400)

        assertEquals("今日はいい天気 ですね", gate.sourceText())
    }

    @Test
    fun `a repeated tail adds nothing`() {
        val gate = opened()
        gate.accept("今日はいい天気です", 0)

        assertNull(gate.accept("です", 400))

        assertEquals("今日はいい天気です", gate.sourceText())
    }

    @Test
    fun `reset closes the turn and forgets the sentence`() {
        val gate = opened()
        gate.accept("今日はいい天気です", 0)

        gate.reset()

        assertFalse(gate.isOpen)
        assertEquals("", gate.sourceText())
        assertEquals("新しい文です", gate.accept("新しい文です", 10_000))
    }

    @Test
    fun `accepting after a reset starts a fresh turn by itself`() {
        val gate = PartialSubtitleGate()

        assertEquals("いきなり始まる文です", gate.accept("いきなり始まる文です", 5))
        assertTrue(gate.isOpen)
    }

    @Test
    fun `a run-on transcript is capped`() {
        val gate = opened()
        val long = "あ".repeat(300)

        val text = gate.accept(long, 0)

        assertEquals(200, text?.length)
    }

    @Test
    fun `a repeated previous line is dropped from the interim`() {
        val next = PartialSubtitleGate.dropPreviouslyHeard(
            "今日はいい天気 明日は雨です",
            "今日はいい天気"
        )

        assertEquals("明日は雨です", next)
    }

    @Test
    fun `text that only looks like the previous line is kept`() {
        val next = PartialSubtitleGate.dropPreviouslyHeard(
            "それは違う話ですが今日はいい天気です",
            "今日はいい天気です"
        )

        assertEquals("それは違う話ですが今日はいい天気です", next)
        assertEquals("新しい文", PartialSubtitleGate.dropPreviouslyHeard("新しい文", ""))
    }
}
