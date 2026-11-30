package com.ryujini.jakolivesubtitle

import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ~100 Hz high-pass is what keeps music bass and rumble out of both the VAD and the cloud. */
class HighPassFilterTest {

    private val sampleRate = 16_000

    private fun sine(hz: Double, amplitude: Double, count: Int): ShortArray =
        ShortArray(count) {
            (amplitude * sin(2.0 * Math.PI * hz * it / sampleRate)).toInt().toShort()
        }

    private fun peak(samples: ShortArray, from: Int = 0): Double {
        var max = 0.0
        for (i in from until samples.size) max = maxOf(max, kotlin.math.abs(samples[i].toDouble()))
        return max
    }

    @Test
    fun `constant offset is removed`() {
        val dc = ShortArray(sampleRate) { 8000 }
        val out = HighPassFilter().process(dc)
        // Let the filter settle, then nothing of a constant signal may remain.
        assertTrue("DC leaked: ${peak(out, sampleRate / 2)}", peak(out, sampleRate / 2) < 100.0)
    }

    @Test
    fun `low bass is attenuated`() {
        val input = sine(50.0, 8000.0, sampleRate)
        val out = HighPassFilter().process(input)
        val before = peak(input, sampleRate / 2)
        val after = peak(out, sampleRate / 2)
        assertTrue("50 Hz should drop a lot: $after / $before", after < before * 0.4)
    }

    @Test
    fun `speech band passes through`() {
        val input = sine(1000.0, 8000.0, sampleRate)
        val out = HighPassFilter().process(input)
        val before = peak(input, sampleRate / 2)
        val after = peak(out, sampleRate / 2)
        assertTrue("1 kHz should survive: $after / $before", after > before * 0.8)
    }

    @Test
    fun `reset forgets the previous signal`() {
        val filter = HighPassFilter()
        filter.process(ShortArray(1000) { 8000 })
        filter.reset()
        val out = filter.process(ShortArray(64) { 8000 })
        // After a reset the first samples start from zero state, exactly like a fresh filter.
        assertEquals(HighPassFilter().process(ShortArray(64) { 8000 }).toList(), out.toList())
    }
}
