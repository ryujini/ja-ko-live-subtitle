package com.ryujini.jakolivesubtitle

import kotlin.math.roundToInt

/**
 * An integer rectangle in screen pixels (top-left origin).
 *
 * Deliberately plain Kotlin instead of [android.graphics.Rect] so the OCR crop maths below can
 * run in the JVM unit tests.
 */
data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {

    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun isEmpty(): Boolean = width <= 0 || height <= 0

    /** The same rectangle cut down so that it lies inside a [width] x [height] surface. */
    fun clampedTo(width: Int, height: Int): PixelRect = PixelRect(
        left.coerceIn(0, width),
        top.coerceIn(0, height),
        right.coerceIn(0, width),
        bottom.coerceIn(0, height)
    )
}

/**
 * Where the OCR looks.
 *
 * v1.4.0 has no separate recognition box: the floating subtitle window *is* the recognition
 * area, exactly as the user asked ("그 플로팅 자막 구역 … 걔가 인식 박스야"). The controller hands
 * over the subtitle box's on-screen rectangle and this object turns it into the rectangle that
 * is cut out of the mirrored screen frame.
 */
object OcrGeometry {

    /** A box thinner than this is not worth recognising (and may be a window mid-layout). */
    const val MIN_CAPTURE_SIDE_PX = 16

    /**
     * The part of the screen to read: the subtitle box clamped to the screen.
     *
     * @return null when the screen size is unknown or the box lies completely outside it.
     */
    fun captureRect(screenWidth: Int, screenHeight: Int, box: PixelRect): PixelRect? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val clamped = box.clampedTo(screenWidth, screenHeight)
        if (clamped.width < MIN_CAPTURE_SIDE_PX || clamped.height < MIN_CAPTURE_SIDE_PX) return null
        return clamped
    }

    /**
     * The same rectangle expressed in the pixels of the captured frame.
     *
     * Some phones mirror the screen at a lower resolution than the display reports, so the
     * frame that arrives can be smaller (or larger) than the screen rectangle the overlay
     * measured. Scaling keeps the read area exactly under the floating box.
     */
    fun fitToFrame(
        rect: PixelRect,
        screenWidth: Int,
        screenHeight: Int,
        frameWidth: Int,
        frameHeight: Int
    ): PixelRect? {
        if (screenWidth <= 0 || screenHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return null
        if (rect.isEmpty()) return null
        val scaled = if (frameWidth == screenWidth && frameHeight == screenHeight) {
            rect
        } else {
            val xScale = frameWidth.toDouble() / screenWidth
            val yScale = frameHeight.toDouble() / screenHeight
            PixelRect(
                (rect.left * xScale).roundToInt(),
                (rect.top * yScale).roundToInt(),
                (rect.right * xScale).roundToInt(),
                (rect.bottom * yScale).roundToInt()
            )
        }
        val clamped = scaled.clampedTo(frameWidth, frameHeight)
        if (clamped.width < MIN_CAPTURE_SIDE_PX || clamped.height < MIN_CAPTURE_SIDE_PX) return null
        return clamped
    }
}
