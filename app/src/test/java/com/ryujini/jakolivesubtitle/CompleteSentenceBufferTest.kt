package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.3.5 「완성 문장만 보기」 — 중간 조각을 모아 완성된 문장만 돌려주는지 확인합니다. */
class CompleteSentenceBufferTest {

    @Test
    fun `cumulative interims emit nothing until the sentence ends`() {
        val buffer = CompleteSentenceBuffer()

        assertEquals(emptyList<String>(), buffer.accept("今日は"))
        assertEquals(emptyList<String>(), buffer.accept("今日はいい"))
        assertEquals(emptyList<String>(), buffer.accept("今日はいい天気ですね"))

        // 문장 종결 부호가 온 순간에만 한 문장이 나옵니다.
        assertEquals(listOf("今日はいい天気ですね。"), buffer.accept("今日はいい天気ですね。"))
        assertEquals("", buffer.pendingText())
    }

    @Test
    fun `a turn with no punctuation is flushed at the end`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(emptyList<String>(), buffer.accept("ちょっと待って"))
        assertEquals(emptyList<String>(), buffer.accept("ちょっと待ってください"))
        assertEquals(listOf("ちょっと待ってください"), buffer.flush())
        // 비운 뒤에는 다시 비어 있습니다.
        assertEquals(emptyList<String>(), buffer.flush())
    }

    @Test
    fun `one long interim carrying two sentences is split in order`() {
        val buffer = CompleteSentenceBuffer()
        val out = buffer.accept("I love you. Don't go.")
        assertEquals(listOf("I love you.", "Don't go."), out)
    }

    @Test
    fun `the last sentence waits for its own ending`() {
        val buffer = CompleteSentenceBuffer()
        val out = buffer.accept("Are you okay? I was")
        assertEquals(listOf("Are you okay?"), out)
        assertEquals("I was", buffer.pendingText())
    }

    @Test
    fun `english question and exclamation marks end a sentence`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(listOf("What?"), buffer.accept("What?"))
        assertEquals(listOf("Really!"), buffer.accept("Really!"))
    }

    @Test
    fun `japanese full stops and question marks end a sentence`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(listOf("そうか。"), buffer.accept("そうか。"))
        assertEquals(listOf("本当？"), buffer.accept("本当？"))
    }

    @Test
    fun `the finalized transcript does not repeat sentences already shown`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(listOf("I love you."), buffer.accept("I love you."))
        // 확정 자막은 발화 전체를 처음부터 다시 보냅니다.
        assertEquals(emptyList<String>(), buffer.accept("I love you."))
        assertEquals(emptyList<String>(), buffer.flush())
    }

    @Test
    fun `an intermediate transcript re-sent from the front is trimmed`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(listOf("今日はいい天気ですね。"), buffer.accept("今日はいい天気ですね。"))
        // 앞 문장을 다시 담아 보내며 이어지는 경우: 새 부분만 남습니다.
        assertEquals(emptyList<String>(), buffer.accept("今日はいい天気ですね。あしたは"))
        assertEquals("あしたは", buffer.pendingText())
        assertEquals(listOf("あしたは雨です。"), buffer.accept("あしたは雨です。"))
    }

    @Test
    fun `decimal numbers and abbreviations do not end a sentence`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(emptyList<String>(), buffer.accept("It costs 3.5 dollars"))
        assertEquals(emptyList<String>(), buffer.accept("Mr. Smith is here"))
        assertEquals(listOf("It costs 3.5 dollars Mr. Smith is here"), buffer.flush())
    }

    @Test
    fun `ellipsis still ends a sentence`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(listOf("I don't know…"), buffer.accept("I don't know…"))
    }

    @Test
    fun `startTurn clears everything`() {
        val buffer = CompleteSentenceBuffer()
        buffer.accept("Half a sentence")
        buffer.startTurn()
        assertEquals("", buffer.pendingText())
        assertEquals(emptyList<String>(), buffer.flush())
        // 이전 발화 기록도 지워져 새 문장이 그대로 나옵니다.
        assertEquals(listOf("New line."), buffer.accept("New line."))
    }

    @Test
    fun `a piece without terminal punctuation can still be merged incrementally`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(emptyList<String>(), buffer.accept("hello"))
        assertEquals(emptyList<String>(), buffer.accept("there"))
        assertEquals(listOf("hello there"), buffer.flush())
    }

    @Test
    fun `only punctuation is never emitted as a line`() {
        val buffer = CompleteSentenceBuffer()
        assertEquals(emptyList<String>(), buffer.accept("。"))
        assertTrue(buffer.flush().isEmpty())
    }
}
