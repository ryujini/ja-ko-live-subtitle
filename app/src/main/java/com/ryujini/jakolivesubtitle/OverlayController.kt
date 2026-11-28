package com.ryujini.jakolivesubtitle

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Two floating windows over other apps:
 *  - a small draggable control bar (play / pause / exit) at the top
 *  - a bottom subtitle box showing up to three Korean lines plus a status line
 */
class OverlayController(
    private val context: Context,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onExit: () -> Unit
) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())

    private var barView: View? = null
    private var subtitleView: View? = null
    private var subtitleText: TextView? = null
    private var statusText: TextView? = null
    private var playButton: ImageButton? = null
    private var pauseButton: ImageButton? = null

    private var pendingLines: List<String> = emptyList()
    private var pendingStatus: String = ""

    private var visible = false

    val isShowing: Boolean get() = visible

    fun show() {
        visible = true
        main.post {
            if (!Settings.canDrawOverlays(context)) {
                visible = false
                return@post
            }
            if (barView == null) showBar()
            if (subtitleView == null) showSubtitle()
            applyPressedState()
        }
    }

    fun hide() {
        visible = false
        main.post {
            barView?.let { view ->
                try {
                    windowManager.removeView(view)
                } catch (e: Exception) {
                    // already detached
                }
            }
            subtitleView?.let { view ->
                try {
                    windowManager.removeView(view)
                } catch (e: Exception) {
                    // already detached
                }
            }
            barView = null
            subtitleView = null
            subtitleText = null
            statusText = null
            playButton = null
            pauseButton = null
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
            if (statusText == null) showSubtitle()
            statusText?.text = status
        }
    }

    fun setPaused(paused: Boolean) {
        if (!visible) return
        main.post {
            pausedState = paused
            applyPressedState()
        }
    }

    fun setActive(active: Boolean) {
        if (!visible) return
        main.post {
            activeState = active
            applyPressedState()
        }
    }

    private var pausedState = false
    private var activeState = false

    private fun applyPressedState() {
        playButton?.alpha = if (activeState && !pausedState) 0.45f else 1f
        pauseButton?.alpha = if (activeState && !pausedState) 1f else 0.45f
    }

    private fun renderLines() {
        if (subtitleText == null) showSubtitle()
        subtitleText?.text = pendingLines.joinToString("\n")
    }

    private fun showBar() {
        val inflater = LayoutInflater.from(context)
        val view = inflater.inflate(R.layout.overlay_bar, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }

        val play = view.findViewById<ImageButton>(R.id.btnPlay)
        val pause = view.findViewById<ImageButton>(R.id.btnPause)
        val exit = view.findViewById<ImageButton>(R.id.btnExit)

        play.setOnClickListener { onPlay() }
        pause.setOnClickListener { onPause() }
        exit.setOnClickListener { onExit() }

        playButton = play
        pauseButton = pause

        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            return
        }
        barView = view
        makeDraggable(view, params)
    }

    private fun showSubtitle() {
        if (subtitleView != null) return
        val inflater = LayoutInflater.from(context)
        val view = inflater.inflate(R.layout.overlay_subtitle, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(96)
        }

        val text = view.findViewById<TextView>(R.id.subtitleText)
        val status = view.findViewById<TextView>(R.id.statusText)

        val metrics = context.resources.displayMetrics
        text.maxWidth = (metrics.widthPixels * 0.92f).toInt()
        status.maxWidth = (metrics.widthPixels * 0.92f).toInt()
        text.text = pendingLines.joinToString("\n")
        status.text = pendingStatus

        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            return
        }
        subtitleView = view
        subtitleText = text
        statusText = status
    }

    private fun makeDraggable(view: View, params: WindowManager.LayoutParams) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).roundToInt()
                    val dy = (event.rawY - touchY).roundToInt()
                    if (dx != 0 || dy != 0) {
                        params.x = startX + dx
                        params.y = startY + dy
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (e: Exception) {
                            // window already gone
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}
