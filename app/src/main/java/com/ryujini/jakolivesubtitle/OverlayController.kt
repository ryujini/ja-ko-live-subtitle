package com.ryujini.jakolivesubtitle

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One floating panel over other apps: a compact ▶ / ⏸ / OCR / ✕ pill with a tiny status label,
 * attached right above the subtitle box (three Korean lines).
 *
 * v1.4.0: the subtitle box doubles as the OCR read area — [ocrRegion] reports where it is on
 * screen and the box is hidden for the single frame that is captured.
 *
 * The window has a fixed, comfortable width — min(screen * 0.88, 360dp) — so the control
 * bar and the subtitle box are exactly the same width and line up cleanly. The whole panel
 * can be dragged by touch anywhere except that a tap on a button still performs its action
 * (a touch only becomes a drag once it moves past the touch slop).
 */
class OverlayController(
    private val context: Context,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onExit: () -> Unit,
    private val onOcr: () -> Unit = {}
) : OcrEngine.RegionSource {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var panel: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var panelWidth = 0
    private var subtitleText: TextView? = null
    private var subtitleBox: View? = null
    private var statusText: TextView? = null
    private var playButton: ImageButton? = null
    private var pauseButton: ImageButton? = null
    private var ocrButton: TextView? = null

    private var pendingLines: List<String> = emptyList()
    private var pendingStatus: String = ""

    private var pausedState = false
    private var activeState = false
    private var ocrState = false
    private var visible = false

    val isShowing: Boolean get() = visible

    fun show() {
        visible = true
        main.post {
            if (!Settings.canDrawOverlays(context)) {
                visible = false
                return@post
            }
            if (panel == null) addPanel()
            applyPressedState()
            renderLines()
            statusText?.text = pendingStatus
        }
    }

    fun hide() {
        visible = false
        panelWidth = 0
        main.post {
            panel?.let { view ->
                try {
                    windowManager.removeView(view)
                } catch (e: Exception) {
                    // already detached
                }
            }
            panel = null
            params = null
            subtitleText = null
            subtitleBox = null
            statusText = null
            playButton = null
            pauseButton = null
            ocrButton = null
        }
    }

    fun setLines(lines: List<String>) {
        pendingLines = lines
        if (!visible) return
        main.post { renderLines() }
    }

    fun setStatus(status: String) {
        pendingStatus = status
        if (!visible) return
        main.post {
            if (panel == null) addPanel()
            statusText?.text = status
        }
    }

    fun setPaused(paused: Boolean) {
        pausedState = paused
        if (!visible) return
        main.post { applyPressedState() }
    }

    fun setActive(active: Boolean) {
        activeState = active
        if (!visible) return
        main.post { applyPressedState() }
    }

    /** v1.4.0: the OCR chip is lit while the screen is being read. */
    fun setOcrActive(active: Boolean) {
        ocrState = active
        if (!visible) return
        main.post { applyOcrState() }
    }

    private fun applyPressedState() {
        playButton?.alpha = if (activeState && !pausedState) 0.45f else 1f
        pauseButton?.alpha = if (activeState && !pausedState) 1f else 0.45f
    }

    private fun applyOcrState() {
        val button = ocrButton ?: return
        button.setTextColor(if (ocrState) Color.WHITE else OcrChipText)
        button.setBackgroundResource(
            if (ocrState) R.drawable.bg_ocr_chip_on else R.drawable.bg_ocr_chip
        )
        // OCR 모드에서는 번역이 아래 원문을 완전히 덮도록 상자를 불투명하게 바꿉니다.
        subtitleBox?.setBackgroundResource(
            if (ocrState) R.drawable.bg_subtitle_ocr else R.drawable.bg_subtitle
        )
    }

    // ------------------------------------------------------------- OCR read area

    /**
     * The subtitle box's rectangle on screen: the OCR reads exactly this area.
     *
     * Called from the OCR engine's worker thread, so the view is measured on the main thread
     * and the answer is waited for (bounded).
     */
    override fun ocrRegion(): PixelRect? {
        if (Looper.myLooper() == Looper.getMainLooper()) return regionNow()
        var rect: PixelRect? = null
        val latch = CountDownLatch(1)
        main.post {
            try {
                rect = regionNow()
            } finally {
                latch.countDown()
            }
        }
        latch.await(VIEW_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return rect
    }

    private fun regionNow(): PixelRect? {
        val box = subtitleBox ?: return null
        if (!box.isShown || box.width <= 0 || box.height <= 0) return null
        val location = IntArray(2)
        box.getLocationOnScreen(location)
        return PixelRect(
            location[0],
            location[1],
            location[0] + box.width,
            location[1] + box.height
        )
    }

    /**
     * Hides the subtitle box for the capture instant and only the box: the controls stay put,
     * and the window does not change size (INVISIBLE keeps its space), so nothing jumps.
     * Returns only once the change has reached the window, which is what makes the capture
     * timestamp in [OcrEngine] reliable.
     */
    override fun hideForCapture() {
        onMainBlocking { subtitleBox?.visibility = View.INVISIBLE }
    }

    override fun showAfterCapture() {
        onMainBlocking { subtitleBox?.visibility = View.VISIBLE }
    }

    private fun onMainBlocking(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        main.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(VIEW_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun renderLines() {
        if (panel == null) return
        subtitleText?.text = pendingLines.joinToString("\n")
    }

    /** Fixed panel width: almost the whole screen, but never wider than 360dp. */
    private fun preferredWidth(metrics: android.util.DisplayMetrics): Int {
        val byScreen = (metrics.widthPixels * PANEL_SCREEN_FRACTION).roundToInt()
        val byDp = (PANEL_MAX_DP * metrics.density).roundToInt()
        return min(byScreen, byDp)
    }

    private fun addPanel() {
        val inflater = LayoutInflater.from(context)
        val view = inflater.inflate(R.layout.overlay_panel, null)
        val metrics = context.resources.displayMetrics
        panelWidth = preferredWidth(metrics)

        val layoutParams = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Placed for real once the panel has been measured (see below).
            x = 0
            y = metrics.heightPixels
        }

        val text = view.findViewById<TextView>(R.id.subtitleText)
        val box = view.findViewById<View>(R.id.subtitleBox)
        val status = view.findViewById<TextView>(R.id.statusText)
        val play = view.findViewById<ImageButton>(R.id.btnPlay)
        val pause = view.findViewById<ImageButton>(R.id.btnPause)
        val ocr = view.findViewById<TextView>(R.id.btnOcr)
        val exit = view.findViewById<ImageButton>(R.id.btnExit)

        play.setOnTouchListener(DragTouch(layoutParams, view) { onPlay() })
        pause.setOnTouchListener(DragTouch(layoutParams, view) { onPause() })
        ocr.setOnTouchListener(DragTouch(layoutParams, view) { onOcr() })
        exit.setOnTouchListener(DragTouch(layoutParams, view) { onExit() })
        view.setOnTouchListener(DragTouch(layoutParams, view, null))

        try {
            windowManager.addView(view, layoutParams)
        } catch (e: Exception) {
            return
        }

        panel = view
        params = layoutParams
        subtitleText = text
        subtitleBox = box
        statusText = status
        playButton = play
        pauseButton = pause
        ocrButton = ocr

        text.text = pendingLines.joinToString("\n")
        status.text = pendingStatus
        applyOcrState()

        view.post { placeInitial(layoutParams, view) }
    }

    private fun placeInitial(layoutParams: WindowManager.LayoutParams, view: View) {
        val metrics = context.resources.displayMetrics
        val width = if (layoutParams.width > 0) layoutParams.width else panelWidth
        val height = if (view.height > 0) view.height else view.measuredHeight
        val maxX = max(0, metrics.widthPixels - width)
        val maxY = max(0, metrics.heightPixels - height)

        val saved = Prefs.overlayPosition(context)
        if (saved != null) {
            layoutParams.x = saved.first.coerceIn(0, maxX)
            layoutParams.y = saved.second.coerceIn(0, maxY)
        } else {
            layoutParams.x = maxX / 2
            layoutParams.y = max(0, metrics.heightPixels - height - dp(110))
        }
        try {
            windowManager.updateViewLayout(view, layoutParams)
        } catch (e: Exception) {
            // panel already gone
        }
    }

    /** Drag anywhere; a touch that never passes the slop turns into the button's click. */
    private inner class DragTouch(
        private val layoutParams: WindowManager.LayoutParams,
        private val view: View,
        private val click: (() -> Unit)?
    ) : View.OnTouchListener {

        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = layoutParams.x
                    startY = layoutParams.y
                    dragging = false
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val metrics = context.resources.displayMetrics
                        val width = if (view.width > 0) view.width else view.measuredWidth
                        val height = if (view.height > 0) view.height else view.measuredHeight
                        layoutParams.x = (startX + dx)
                            .coerceIn(0, max(0, metrics.widthPixels - width))
                        layoutParams.y = (startY + dy)
                            .coerceIn(dp(2), max(dp(2), metrics.heightPixels - height - dp(2)))
                        try {
                            windowManager.updateViewLayout(view, layoutParams)
                        } catch (e: Exception) {
                            // panel already gone
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        Prefs.saveOverlayPosition(context, layoutParams.x, layoutParams.y)
                    } else {
                        click?.invoke()
                    }
                    dragging = false
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    return true
                }
            }
            return false
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    companion object {
        /** Panel takes 88% of the screen width, but no more than 360dp. */
        private const val PANEL_SCREEN_FRACTION = 0.88f
        private const val PANEL_MAX_DP = 360f

        private const val VIEW_CALL_TIMEOUT_MS = 400L
        private const val OcrChipText = 0xCCFFFFFF.toInt()
    }
}
