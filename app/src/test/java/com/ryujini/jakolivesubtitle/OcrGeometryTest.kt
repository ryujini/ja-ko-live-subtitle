package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * v1.4.0: the OCR reads exactly the floating subtitle box, so these tests pin down the crop
 * rectangle — clamped to the screen, and scaled when the mirrored frame does not have the same
 * resolution as the display.
 */
class OcrGeometryTest {

    @Test
    fun `box on screen is used as it is`() {
        val box = PixelRect(40, 1800, 1000, 1950)

        val rect = OcrGeometry.captureRect(1080, 2400, box)

        assertEquals(PixelRect(40, 1800, 1000, 1950), rect)
        assertEquals(960, rect?.width)
        assertEquals(150, rect?.height)
    }

    @Test
    fun `box hanging off the screen is clamped`() {
        val box = PixelRect(-30, 2350, 1110, 2500)

        val rect = OcrGeometry.captureRect(1080, 2400, box)

        assertEquals(PixelRect(0, 2350, 1080, 2400), rect)
    }

    @Test
    fun `box below the screen is not read`() {
        val box = PixelRect(40, 2500, 1000, 2600)

        assertNull(OcrGeometry.captureRect(1080, 2400, box))
    }

    @Test
    fun `box thinner than the minimum is refused`() {
        val box = PixelRect(40, 1800, 1000, 1808)

        assertNull(OcrGeometry.captureRect(1080, 2400, box))
    }

    @Test
    fun `unknown screen size is refused`() {
        val box = PixelRect(40, 1800, 1000, 1950)

        assertNull(OcrGeometry.captureRect(0, 2400, box))
        assertNull(OcrGeometry.captureRect(1080, 0, box))
    }

    @Test
    fun `frame with the same size keeps the rectangle`() {
        val rect = PixelRect(40, 1800, 1000, 1950)

        assertEquals(rect, OcrGeometry.fitToFrame(rect, 1080, 2400, 1080, 2400))
    }

    @Test
    fun `frame at half resolution scales the rectangle`() {
        val rect = PixelRect(40, 1800, 1000, 1950)

        val frame = OcrGeometry.fitToFrame(rect, 1080, 2400, 540, 1200)

        assertEquals(PixelRect(20, 900, 500, 975), frame)
    }

    @Test
    fun `rectangle after scaling has to stay inside the frame`() {
        val rect = PixelRect(0, 2300, 1080, 2400)

        val frame = OcrGeometry.fitToFrame(rect, 1080, 2400, 500, 1000)

        assertEquals(500, frame?.right)
        assertEquals(1000, frame?.bottom)
    }

    @Test
    fun `an empty or invalid frame is refused`() {
        val rect = PixelRect(10, 10, 300, 100)

        assertNull(OcrGeometry.fitToFrame(rect, 1080, 2400, 0, 1200))
        assertNull(OcrGeometry.fitToFrame(PixelRect(10, 10, 10, 100), 1080, 2400, 1080, 2400))
    }
}
