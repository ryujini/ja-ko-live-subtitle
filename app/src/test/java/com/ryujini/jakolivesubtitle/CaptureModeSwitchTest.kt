package com.ryujini.jakolivesubtitle

import com.ryujini.jakolivesubtitle.CaptureModeSwitch.Action
import com.ryujini.jakolivesubtitle.CaptureModeSwitch.Mode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v1.4.0: speech and screen OCR share one capture session, so the buttons have to switch between
 * them instead of running both. These tests pin the transitions down.
 */
class CaptureModeSwitchTest {

    @Test
    fun `OCR chip starts reading while listening`() {
        assertEquals(Action.START_OCR, CaptureModeSwitch.onOcrPressed(Mode.SPEECH))
    }

    @Test
    fun `OCR chip stops reading when pressed again`() {
        assertEquals(Action.STOP_OCR, CaptureModeSwitch.onOcrPressed(Mode.OCR))
    }

    @Test
    fun `play goes back to speech while OCR reads`() {
        assertEquals(
            Action.START_SPEECH,
            CaptureModeSwitch.onPlayPressed(Mode.OCR, ocrPaused = false, speechActive = false)
        )
    }

    @Test
    fun `play resumes a paused OCR instead of switching`() {
        assertEquals(
            Action.RESUME_OCR,
            CaptureModeSwitch.onPlayPressed(Mode.OCR, ocrPaused = true, speechActive = false)
        )
    }

    @Test
    fun `play resumes listening that is already running`() {
        assertEquals(
            Action.RESUME_SPEECH,
            CaptureModeSwitch.onPlayPressed(Mode.SPEECH, ocrPaused = false, speechActive = true)
        )
    }

    @Test
    fun `play without a session asks for capture again`() {
        assertEquals(
            Action.REQUEST_CAPTURE,
            CaptureModeSwitch.onPlayPressed(Mode.SPEECH, ocrPaused = false, speechActive = false)
        )
    }

    @Test
    fun `pause pauses whichever engine is running`() {
        assertEquals(Action.PAUSE_OCR, CaptureModeSwitch.onPausePressed(Mode.OCR))
        assertEquals(Action.PAUSE_SPEECH, CaptureModeSwitch.onPausePressed(Mode.SPEECH))
    }

    @Test
    fun `a full round trip never leaves both engines running`() {
        var mode = Mode.SPEECH
        var speechActive = true

        // OCR on: listening must stop, reading starts.
        assertEquals(Action.START_OCR, CaptureModeSwitch.onOcrPressed(mode))
        speechActive = false
        mode = Mode.OCR

        // Pause the reading.
        assertEquals(Action.PAUSE_OCR, CaptureModeSwitch.onPausePressed(mode))
        var ocrPaused = true

        // Play resumes the reading, not the listening.
        assertEquals(Action.RESUME_OCR, CaptureModeSwitch.onPlayPressed(mode, ocrPaused, speechActive))
        ocrPaused = false

        // OCR off: nothing runs until ▶.
        assertEquals(Action.STOP_OCR, CaptureModeSwitch.onOcrPressed(mode))
        mode = Mode.SPEECH

        // Play starts listening again on the same capture session.
        assertEquals(
            Action.REQUEST_CAPTURE,
            CaptureModeSwitch.onPlayPressed(mode, ocrPaused, speechActive = false)
        )
        speechActive = true

        assertEquals(
            Action.RESUME_SPEECH,
            CaptureModeSwitch.onPlayPressed(mode, ocrPaused, speechActive)
        )
    }
}
