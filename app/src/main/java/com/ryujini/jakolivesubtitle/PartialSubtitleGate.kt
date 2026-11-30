package com.ryujini.jakolivesubtitle

/**
 * Keeps the *unfinished* half of a live subtitle moving.
 *
 * The Live API sends `interimInputTranscription` while the sentence is still being spoken, but
 * translating and drawing every one of those pieces would melt the phone (ML Kit translate) and
 * flicker on screen. So this little gate answers one question per interim transcript: **is it
 * worth translating right now?**
 *
 *  - The first partial of a turn goes out as soon as a few characters are in, so the viewer sees
 *    something within the first second instead of waiting for the sentence to end.
 *  - After that a new piece is only let through every [intervalMs] (default 380 ms) **and** only
 *    when it grew by at least [minGrowth] characters — steady updates, without a translation
 *    storm.
 *  - Interim texts arrive either cumulative ("今日は" -> "今日はいい天気") or incremental; both
 *    shapes are merged into one sentence.
 *
 * Pure Kotlin and time passed in from outside, so it is covered by JVM unit tests.
 */
class PartialSubtitleGate(
    private val intervalMs: Long = 380L,
    private val minGrowth: Int = 4,
    private val maxChars: Int = 200
) {

    private val source = StringBuilder()
    private var lastEmitAt = NEVER
    private var lastEmittedLength = 0

    /** True while a turn is worth showing a partial line for. */
    var isOpen: Boolean = false
        private set

    /** Starts a new turn with an empty sentence. */
    @Synchronized
    fun start() {
        source.setLength(0)
        lastEmitAt = NEVER
        lastEmittedLength = 0
        isOpen = true
    }

    /** Forgets the turn (final line shown, stop, reconnect). */
    @Synchronized
    fun reset() {
        source.setLength(0)
        lastEmitAt = NEVER
        lastEmittedLength = 0
        isOpen = false
    }

    /** The sentence built so far, in the source language. */
    @Synchronized
    fun sourceText(): String = source.toString()

    /**
     * Feeds one interim transcript and returns the whole sentence so far when it should be
     * translated now, or null when it should wait for more text (or for the final transcript).
     */
    @Synchronized
    fun accept(interim: String, nowMs: Long): String? {
        val piece = interim.trim()
        if (piece.isEmpty()) return null
        if (!isOpen) start()

        merge(piece)
        val text = source.toString()
        if (text.length < minGrowth) return null

        val grown = text.length - lastEmittedLength >= minGrowth
        val due = lastEmitAt == NEVER || nowMs - lastEmitAt >= intervalMs
        if (!grown || !due) return null

        lastEmitAt = nowMs
        lastEmittedLength = text.length
        return text
    }

    /** Cumulative ("今日は" -> "今日はいい天気") and incremental pieces both end up as one sentence. */
    private fun merge(piece: String) {
        val current = source.toString()
        when {
            current.isEmpty() -> source.append(piece)
            piece == current -> Unit
            // Cumulative transcript: the new text already contains everything we have.
            piece.startsWith(current) -> {
                source.setLength(0)
                source.append(piece)
            }
            // Repeated tail or a re-sent fragment: nothing new.
            current.endsWith(piece) || current.contains(piece) -> Unit
            else -> source.append(' ').append(piece)
        }
        if (source.length > maxChars) source.setLength(maxChars)
    }

    companion object {
        private const val NEVER = Long.MIN_VALUE

        /** How far into a new piece the previous line may still be repeated by the server. */
        private const val CARRY_OVER_TOLERANCE = 8

        /**
         * Interim transcripts sometimes start with the line that was already finalized (the
         * server keeps a little context). Left in, the Korean subtitle would repeat the previous
         * sentence, so the already-heard part is dropped when it sits at the very start.
         */
        fun dropPreviouslyHeard(text: String, previous: String): String {
            if (text.isBlank() || previous.isBlank()) return text
            val at = text.indexOf(previous)
            if (at < 0 || at > CARRY_OVER_TOLERANCE) return text
            return text.substring(at + previous.length).trim()
        }
    }
}
