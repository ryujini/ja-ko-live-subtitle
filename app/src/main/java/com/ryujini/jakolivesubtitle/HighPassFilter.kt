package com.ryujini.jakolivesubtitle

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Second-order (RBJ) Butterworth high-pass, default 100 Hz at 16 kHz.
 *
 * It runs before the speech gate and before anything leaves the phone: a drama's soundtrack
 * keeps most of its energy in the bass, and playback capture also picks up a low rumble from
 * the speaker path. Dropping everything under ~100 Hz leaves the speech band, so the VAD
 * fires on voices instead of music and the cloud recognizer gets cleaner audio.
 */
class HighPassFilter(
    private val sampleRate: Double = 16_000.0,
    private val cutoffHz: Double = 100.0
) {

    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double

    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        val w0 = 2.0 * PI * cutoffHz / sampleRate
        val cosW = cos(w0)
        val alpha = sin(w0) / (2.0 * Q)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cosW) / 2.0) / a0
        b1 = (-(1.0 + cosW)) / a0
        b2 = ((1.0 + cosW) / 2.0) / a0
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }

    /** Filters the first [count] 16-bit samples and returns them as a new array. */
    fun process(samples: ShortArray, count: Int = samples.size): ShortArray {
        val out = ShortArray(count)
        for (i in 0 until count) {
            val x0 = samples[i] / 32768.0
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
            val scaled = (y0 * 32768.0).toInt()
            out[i] = scaled.coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    companion object {
        /** Butterworth Q: flattest pass band without peaking at the corner. */
        private const val Q = 0.7071067811865476
    }
}

/** Root-mean-square level of 16-bit samples, used as the cheap energy gate. */
internal fun rmsLevel(samples: ShortArray, count: Int = samples.size): Double {
    if (count <= 0) return 0.0
    var sum = 0.0
    for (i in 0 until count) {
        val v = samples[i].toDouble()
        sum += v * v
    }
    return sqrt(sum / count)
}
