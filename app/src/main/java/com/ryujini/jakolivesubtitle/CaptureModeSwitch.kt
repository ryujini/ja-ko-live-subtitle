package com.ryujini.jakolivesubtitle

/**
 * What the two buttons of the floating panel mean while speech and screen OCR take turns.
 *
 * The panel has one ▶/⏸ pair, one ✕ and (v1.4.0) one `OCR` chip. Both the speech engine and
 * the OCR engine want the same screen-capture session, so only one of them ever runs: starting
 * OCR stops listening, starting speech stops OCR. Keeping the decision here — instead of in the
 * service's click handlers — makes the transitions testable without Android.
 */
object CaptureModeSwitch {

    /** Which engine currently owns the capture session. */
    enum class Mode { SPEECH, OCR }

    /** What the service should do for a button press. */
    enum class Action {
        /** ▶ with OCR running and paused: continue reading the screen. */
        RESUME_OCR,

        /** ▶ with OCR running: stop OCR and start listening again. */
        START_SPEECH,

        /** ▶ with speech already running: just make sure it is not paused. */
        RESUME_SPEECH,

        /** ▶ without a session: ask for screen capture again (speech needs a live session). */
        REQUEST_CAPTURE,

        /** `OCR` pressed while listening: stop listening (keep the capture session) and read. */
        START_OCR,

        /** `OCR` pressed while reading: stop reading. */
        STOP_OCR,

        PAUSE_OCR,
        PAUSE_SPEECH
    }

    /**
     * @param mode who owns the capture session now
     * @param speechActive whether the audio pipeline is still running
     */
    fun onOcrPressed(mode: Mode): Action =
        if (mode == Mode.OCR) Action.STOP_OCR else Action.START_OCR

    /**
     * ▶ in the panel.
     *
     * @param ocrPaused true when OCR is running but paused (the app is in OCR mode)
     * @param speechActive true when the listening pipeline is alive
     */
    fun onPlayPressed(mode: Mode, ocrPaused: Boolean, speechActive: Boolean): Action = when {
        mode == Mode.OCR && ocrPaused -> Action.RESUME_OCR
        mode == Mode.OCR -> Action.START_SPEECH
        speechActive -> Action.RESUME_SPEECH
        else -> Action.REQUEST_CAPTURE
    }

    fun onPausePressed(mode: Mode): Action =
        if (mode == Mode.OCR) Action.PAUSE_OCR else Action.PAUSE_SPEECH
}
