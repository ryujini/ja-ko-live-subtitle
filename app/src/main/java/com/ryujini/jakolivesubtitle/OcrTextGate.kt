package com.ryujini.jakolivesubtitle

import kotlin.math.max

/**
 * Decides what the OCR actually sends to the translator.
 *
 * Two jobs, both about not wasting translations (and never reading the app's own output):
 *
 *  1. [clean] drops anything that is not Japanese or English text. The subtitle box is opaque
 *     and shows Korean, so a partly visible Korean line — after a capture frame caught the
 *     window before it was hidden — is refused here instead of being translated back into
 *     nonsense (the OCR feedback loop).
 *  2. [accept] keeps the same on-screen line from being translated over and over. A subtitle
 *     stays up for seconds; only a real change (a new line, or at least [minChangeRatio] of the
 *     normalised text differing) is worth a new translation.
 *
 * "Substantially different" is measured on the text without spaces or punctuation, so
 * "Hello  there!" / "Hello there" count as the same line.
 */
class OcrTextGate(
    private val minChangeRatio: Double = DEFAULT_MIN_CHANGE_RATIO,
    private val maxLength: Int = MAX_SOURCE_LENGTH
) {

    private var lastAccepted = ""
    private var lastNormalized = ""

    /** Forget the line that was last translated (mode switch, new session). */
    fun reset() {
        lastAccepted = ""
        lastNormalized = ""
    }

    /**
     * Joins the recognised lines of one frame into a single source sentence.
     *
     * @return the cleaned sentence, or "" when nothing translatable is on screen.
     */
    fun clean(lines: List<String>): String {
        if (lines.isEmpty()) return ""
        val joined = lines
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .replace(WHITESPACE, " ")
            .trim()
        if (joined.isEmpty()) return ""

        // The app's own Korean subtitle: never a source line. This is the loop guard.
        if (HANGUL.containsMatchIn(joined)) return ""

        val hasJapanese = KANA.containsMatchIn(joined) || KANJI.containsMatchIn(joined)
        val hasLatin = LATIN.containsMatchIn(joined)
        if (!hasJapanese && !hasLatin) return ""

        if (joined.count { it.isLetterOrDigit() } < 2) return ""
        return joined.take(maxLength)
    }

    /**
     * True when [text] is a new subtitle worth translating. The text is remembered, so the
     * next identical frame is refused; call [reset] to start a fresh session.
     */
    fun accept(text: String): Boolean {
        val normalized = normalize(text)
        if (normalized.length < 2) return false
        if (normalized.none { it.isLetter() }) return false
        if (normalized == lastNormalized) return false
        if (lastNormalized.isNotEmpty()) {
            val similarity = 1.0 - editDistance(normalized, lastNormalized).toDouble() /
                max(normalized.length, lastNormalized.length)
            if (similarity > 1.0 - minChangeRatio) return false
        }
        lastAccepted = text
        lastNormalized = normalized
        return true
    }

    /** The last text that passed [accept]. Handy for status lines and tests. */
    fun lastAccepted(): String = lastAccepted

    private fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    /** Levenshtein distance over the short, normalised subtitle lines. */
    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(
                    previous[j] + 1,          // delete
                    current[j - 1] + 1,       // insert
                    previous[j - 1] + cost    // replace
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    companion object {
        /** 25% of the line has to change before it is translated again. */
        const val DEFAULT_MIN_CHANGE_RATIO = 0.25
        const val MAX_SOURCE_LENGTH = 160

        private val WHITESPACE = Regex("\\s+")
        private val HANGUL = Regex("[\\uAC00-\\uD7A3\\u1100-\\u11FF\\u3130-\\u318F]")
        private val KANA = Regex("[\\u3040-\\u30FF]")
        private val KANJI = Regex("[\\u4E00-\\u9FFF]")
        private val LATIN = Regex("[A-Za-z]")
    }
}
