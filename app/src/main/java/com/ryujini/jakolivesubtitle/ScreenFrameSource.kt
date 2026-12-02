package com.ryujini.jakolivesubtitle

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.util.Log
import android.view.WindowManager
import android.content.Context

/**
 * The screen-mirroring half of the OCR: a [VirtualDisplay] fed by the app's existing
 * [MediaProjection] and an [ImageReader] that hands over the newest frame.
 *
 * Android 14 allows `MediaProjection#createVirtualDisplay` **once per consent**, so the display
 * is created lazily on the first OCR run and then kept: switching OCR off only detaches the
 * reader's surface, and a size change (rotation) is handled with `VirtualDisplay#resize` +
 * `setSurface`, exactly as the platform guide prescribes.
 */
class ScreenFrameSource(
    private val context: Context,
    private val projection: MediaProjection
) {

    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var created = false
    private var width = 0
    private var height = 0

    /** True once the virtual display exists (it then cannot be created again). */
    val hasDisplay: Boolean get() = created

    /**
     * Makes sure a display of [width] x [height] is mirroring into an ImageReader.
     *
     * @return true when frames can be read now.
     */
    fun prepare(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        if (created && width == this.width && height == this.height && reader != null) {
            return true
        }
        return try {
            if (!created) {
                val newReader = newReader(width, height)
                val virtualDisplay = projection.createVirtualDisplay(
                    DISPLAY_NAME,
                    width,
                    height,
                    context.resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface,
                    null,
                    null
                ) ?: return false
                reader = newReader
                display = virtualDisplay
                created = true
            } else {
                // Rotation / resize: the display exists for good, so resize it and swap surfaces.
                val old = reader
                val newReader = newReader(width, height)
                display?.resize(width, height, context.resources.displayMetrics.densityDpi)
                display?.surface = newReader.surface
                reader = newReader
                old?.close()
            }
            this.width = width
            this.height = height
            true
        } catch (e: Exception) {
            Log.e(TAG, "could not mirror the screen for OCR", e)
            false
        }
    }

    private fun newReader(width: Int, height: Int): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)

    /**
     * Waits for a frame composed **after** [afterNanoTime].
     *
     * The caller hides the floating box first and passes the time at which it did so; frames
     * still in flight carry the box's Korean text and are skipped, which is the second half of
     * the "never read our own subtitle" guard.
     *
     * @return the newest fresh frame, or null when none arrived in [timeoutMs].
     */
    fun awaitFrameAfter(afterNanoTime: Long, timeoutMs: Long): Image? {
        val source = reader ?: return null
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val image = try {
                source.acquireLatestImage()
            } catch (e: Exception) {
                Log.w(TAG, "acquireLatestImage failed", e)
                return null
            }
            if (image == null) {
                Thread.sleep(FRAME_POLL_MS)
                continue
            }
            if (image.timestamp >= afterNanoTime) return image
            image.close()
            Thread.sleep(FRAME_POLL_MS)
        }
        return null
    }

    /** Cuts the read area out of a full-screen frame as an ARGB bitmap. */
    fun crop(image: Image, rect: PixelRect): Bitmap? {
        if (image.width <= 0 || image.height <= 0) return null
        if (rect.left < 0 || rect.top < 0 || rect.right > image.width || rect.bottom > image.height) {
            return null
        }
        if (rect.isEmpty()) return null
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride <= 0 || rowStride <= 0) return null

        val out = IntArray(rect.width * rect.height)
        val row = ByteArray(rowStride)
        for (y in 0 until rect.height) {
            val rowStart = (rect.top + y).toLong() * rowStride
            if (rowStart >= buffer.limit()) break
            buffer.position(rowStart.toInt())
            val available = minOf(rowStride, buffer.remaining())
            if (available <= 0) break
            buffer.get(row, 0, available)
            var src = rect.left * pixelStride
            var dst = y * rect.width
            for (x in 0 until rect.width) {
                if (src + 2 < available) {
                    val r = row[src].toInt() and 0xFF
                    val g = row[src + 1].toInt() and 0xFF
                    val b = row[src + 2].toInt() and 0xFF
                    val a = if (pixelStride >= 4 && src + 3 < available) {
                        row[src + 3].toInt() and 0xFF
                    } else {
                        0xFF
                    }
                    out[dst++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                } else {
                    out[dst++] = 0
                }
                src += pixelStride
            }
        }
        return try {
            Bitmap.createBitmap(out, rect.width, rect.height, Bitmap.Config.ARGB_8888)
        } catch (e: Throwable) {
            Log.w(TAG, "could not build the OCR bitmap", e)
            null
        }
    }

    /** Stops mirroring while OCR is off, without giving up the one virtual display. */
    fun detachSurface() {
        try {
            display?.surface = null
        } catch (e: Exception) {
            Log.w(TAG, "could not detach the OCR surface", e)
        }
        reader?.close()
        reader = null
        width = 0
        height = 0
    }

    fun release() {
        try {
            reader?.close()
        } catch (e: Exception) {
            Log.w(TAG, "reader close", e)
        }
        reader = null
        try {
            display?.release()
        } catch (e: Exception) {
            Log.w(TAG, "virtual display release", e)
        }
        display = null
        created = false
        width = 0
        height = 0
    }

    /** The display size in pixels, used to line the read area up with the overlay window. */
    fun screenSize(): Pair<Int, Int> {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val bounds = manager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            manager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    companion object {
        private const val TAG = "ScreenFrameSource"
        private const val DISPLAY_NAME = "jako-ocr"
        private const val MAX_IMAGES = 2
        private const val FRAME_POLL_MS = 8L
    }
}
