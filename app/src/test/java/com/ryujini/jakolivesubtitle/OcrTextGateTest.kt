package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.0: what the OCR is allowed to translate.
 *
 * The subtitle box shows Korean, so the app's own line must never become a source line (that
 * would be the feedback loop), and a subtitle that stays on screen must not be translated again
 * on every scan.
 */
class OcrTextGateTest {

    private fun gate() = OcrTextGate()

    @Test
    fun `japanese subtitle is read`() {
        val text = gate().clean(listOf("今日はいい天気ですね"))

        assertEquals("今日はいい天気ですね", text)
    }

    @Test
    fun `english subtitle is read`() {
        val text = gate().clean(listOf("I never said that"))

        assertEquals("I never said that", text)
    }

    @Test
    fun `two recognised lines are joined`() {
        val text = gate().clean(listOf("I never said that", "You must be mistaken"))

        assertEquals("I never said that You must be mistaken", text)
    }

    @Test
    fun `the app's own korean line is never a source`() {
        // Even when it slipped into a frame, the Hangul check keeps it out.
        assertTrue(gate().clean(listOf("지금 화면을 읽는 중입니다")).isEmpty())
        assertTrue(gate().clean(listOf("오늘은 날씨가 좋네요")).isEmpty())
    }

    @Test
    fun `numbers and noise are ignored`() {
        assertTrue(gate().clean(listOf("12:34")).isEmpty())
        assertTrue(gate().clean(listOf("... !!! ---")).isEmpty())
        assertTrue(gate().clean(emptyList()).isEmpty())
    }

    @Test
    fun `whitespace is normalised`() {
        val text = gate().clean(listOf("  Hello   there ", "\n friend "))

        assertEquals("Hello there friend", text)
    }

    @Test
    fun `the same subtitle is not translated twice`() {
        val gate = gate()

        assertTrue(gate.accept("今日はいい天気ですね"))
        assertFalse(gate.accept("今日はいい天気ですね"))
        // Spaces and punctuation are not a change.
        assertFalse(gate.accept("今日は いい天気ですね。"))
    }

    @Test
    fun `a barely changed line is skipped`() {
        val gate = gate()
        gate.accept("今日はいい天気ですね")

        // One kanji swapped out of nine is not a new subtitle.
        assertFalse(gate.accept("今日はいい天気でした"))

        assertTrue(gate.accept("明日は雨が降るそうです"))
    }

    @Test
    fun `a completely new line is accepted`() {
        val gate = gate()

        assertTrue(gate.accept("I never said that"))
        assertTrue(gate.accept("You must be mistaken"))
    }

    @Test
    fun `a line that grows is accepted`() {
        val gate = gate()
        gate.accept("I never said")

        assertTrue(gate.accept("I never said that to her"))
    }

    @Test
    fun `too short pieces wait`() {
        val gate = gate()

        assertFalse(gate.accept("は"))
        assertFalse(gate.accept("12"))
    }

    @Test
    fun `long text is capped`() {
        val gate = gate()
        val long = "あ".repeat(300)

        assertEquals(OcrTextGate.MAX_SOURCE_LENGTH, gate.clean(listOf(long)).length)
    }

    @Test
    fun `reset forgets the line on screen`() {
        val gate = gate()
        gate.accept("今日はいい天気ですね")

        gate.reset()

        assertTrue(gate.accept("今日はいい天気ですね"))
        assertEquals("今日はいい天気ですね", gate.lastAccepted())
    }

    @Test
    fun `a kanji only line is treated as japanese`() {
        val text = gate().clean(listOf("天気予報"))

        assertEquals("天気予報", text)
    }
}
