package com.ryujini.jakolivesubtitle

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service (type mediaProjection) that owns the floating overlay and the
 * capture -> recognize -> translate pipeline.
 */
class SubtitleService : Service() {

    private lateinit var overlay: OverlayController
    private lateinit var engine: CaptionEngine
    private lateinit var ocr: OcrEngine

    /** v1.4.0: the screen is being read instead of the sound (the two never run together). */
    private var ocrActive = false
    private var ocrPaused = false

    override fun onCreate() {
        super.onCreate()
        engine = CaptionEngine(this)
        ocr = OcrEngine(this)
        overlay = OverlayController(
            context = this,
            onPlay = { onPlayClicked() },
            onPause = { onPauseClicked() },
            onExit = { stopEverything(exitApp = true) },
            onOcr = { onOcrClicked() }
        )
        engine.listener = object : CaptionEngine.Listener {
            override fun onStatus(status: String) {
                overlay.setStatus(status)
                updateNotification(status)
            }

            override fun onLines(lines: List<String>) {
                overlay.setLines(lines)
            }

            override fun onStopped(reason: String) {
                overlay.setActive(false)
                overlay.setStatus("$reason — ▶ 를 누르면 다시 시작합니다")
                updateNotification("중지됨")
                // The capture session is shared: if it ended, the OCR cannot read either.
                if (ocrActive) endOcr("화면 자막 읽기를 멈췄습니다", clearStatus = false)
            }
        }
        ocr.listener = object : OcrEngine.Listener {
            override fun onStatus(status: String) {
                overlay.setStatus(status)
                updateNotification(status)
            }

            override fun onLines(lines: List<String>) {
                overlay.setLines(lines)
            }

            override fun onStopped(reason: String) {
                ocrActive = false
                ocrPaused = false
                overlay.setOcrActive(false)
                overlay.setLines(emptyList())
                overlay.setStatus("$reason — ▶ 를 누르면 음성 자막을 시작합니다")
                updateNotification("중지됨")
            }
        }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundNotification()
                val data = projectionData(intent)
                if (data == null) {
                    stopEverything(exitApp = false)
                    return START_NOT_STICKY
                }
                overlay.show()
                overlay.setActive(true)
                // A fresh consent replaces the session the OCR was using.
                if (ocrActive) {
                    ocr.stop()
                    ocrActive = false
                    ocrPaused = false
                    overlay.setOcrActive(false)
                }
                engine.start(intent.getIntExtra(EXTRA_RESULT_CODE, 0), data)
            }

            ACTION_PAUSE -> {
                if (ocrActive) {
                    ocr.pause()
                    ocrPaused = true
                } else {
                    engine.pause()
                }
                overlay.setPaused(true)
                updateNotification("일시정지됨")
            }

            ACTION_RESUME -> {
                if (ocrActive) {
                    ocr.resume()
                    ocrPaused = false
                } else {
                    engine.resume()
                }
                overlay.setPaused(false)
                updateNotification("듣는 중")
            }

            ACTION_STOP -> stopEverything(exitApp = true)
        }
        return START_NOT_STICKY
    }

    private fun onPlayClicked() {
        when (CaptureModeSwitch.onPlayPressed(mode(), ocrPaused, engine.isActive)) {
            CaptureModeSwitch.Action.RESUME_OCR -> {
                ocr.resume()
                ocrPaused = false
                overlay.setPaused(false)
                return
            }

            CaptureModeSwitch.Action.START_SPEECH -> {
                // OCR hands the capture session back: stop reading, start listening on it.
                endOcr("음성 자막으로 돌아갑니다", clearStatus = false)
                if (engine.startWithExistingCapture()) {
                    overlay.setActive(true)
                    overlay.setPaused(false)
                } else {
                    requestCaptureConsent()
                }
                return
            }

            CaptureModeSwitch.Action.RESUME_SPEECH -> {
                engine.resume()
                overlay.setPaused(false)
                overlay.setActive(true)
                return
            }

            CaptureModeSwitch.Action.REQUEST_CAPTURE -> requestCaptureConsent()
            else -> Unit
        }
    }

    private fun requestCaptureConsent() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_START_CAPTURE, true)
        }
        startActivity(intent)
        overlay.setStatus("화면 캡처를 허용해 주세요")
    }

    private fun onPauseClicked() {
        if (CaptureModeSwitch.onPausePressed(mode()) == CaptureModeSwitch.Action.PAUSE_OCR) {
            if (!ocr.isActive || ocr.isPaused) return
            ocr.pause()
            ocrPaused = true
            overlay.setPaused(true)
            updateNotification("OCR 일시정지됨")
            return
        }
        if (!engine.isActive) return
        engine.pause()
        overlay.setPaused(true)
        updateNotification("일시정지됨")
    }

    // ------------------------------------------------------------- OCR (v1.4.0)

    private fun mode(): CaptureModeSwitch.Mode =
        if (ocrActive) CaptureModeSwitch.Mode.OCR else CaptureModeSwitch.Mode.SPEECH

    /**
     * The `OCR` chip: press once to read the screen, press again to stop.
     *
     * Starting OCR stops listening (and frees the microphone) but keeps the screen-capture
     * session, because Android allows only one capture consent and one virtual display per
     * session — that is the very session the OCR mirrors with.
     */
    private fun onOcrClicked() {
        when (CaptureModeSwitch.onOcrPressed(mode())) {
            CaptureModeSwitch.Action.START_OCR -> beginOcr()
            CaptureModeSwitch.Action.STOP_OCR -> endOcr("OCR 꺼짐 — ▶ 를 누르면 음성 자막을 시작합니다")
            else -> Unit
        }
    }

    private fun beginOcr() {
        val projection = engine.projection()
        if (projection == null) {
            overlay.setStatus("화면 캡처 세션이 없습니다 — ▶ 를 눌러 다시 허용해 주세요")
            return
        }
        if (engine.isActive) engine.stopForOcr()
        ocrActive = true
        ocrPaused = false
        overlay.setActive(true)
        overlay.setPaused(false)
        overlay.setOcrActive(true)
        overlay.setLines(emptyList())
        ocr.start(projection, overlay)
        updateNotification("화면 자막 읽는 중 (OCR)")
    }

    private fun endOcr(reason: String, clearStatus: Boolean = true) {
        ocr.stop()
        ocrActive = false
        ocrPaused = false
        overlay.setOcrActive(false)
        overlay.setLines(emptyList())
        if (clearStatus) {
            overlay.setStatus(reason)
            updateNotification("OCR 꺼짐")
        }
    }

    private fun stopEverything(exitApp: Boolean) {
        ocr.stop()
        ocrActive = false
        ocrPaused = false
        overlay.setOcrActive(false)
        engine.stop()
        overlay.hide()
        isRunning = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            // ignore
        }
        stopSelf()
        if (exitApp) {
            sendBroadcast(Intent(ACTION_EXIT_APP).setPackage(packageName))
        }
    }

    private fun projectionData(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

    override fun onDestroy() {
        ocr.release()
        engine.release()
        overlay.hide()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "실시간 자막",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "플로팅 자막이 켜져 있는 동안 표시됩니다."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundNotification() {
        val notification = buildNotification("준비 중…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isRunning = true
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SubtitleService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "종료", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(status: String) {
        if (!isRunning) return
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification(status))
        } catch (e: Exception) {
            // notification manager unavailable
        }
    }

    companion object {
        const val ACTION_START = "com.ryujini.jakolivesubtitle.action.START"
        const val ACTION_PAUSE = "com.ryujini.jakolivesubtitle.action.PAUSE"
        const val ACTION_RESUME = "com.ryujini.jakolivesubtitle.action.RESUME"
        const val ACTION_STOP = "com.ryujini.jakolivesubtitle.action.STOP"
        const val ACTION_EXIT_APP = "com.ryujini.jakolivesubtitle.action.EXIT_APP"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "live_caption"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, SubtitleService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun control(context: Context, action: String) {
            try {
                context.startService(Intent(context, SubtitleService::class.java).setAction(action))
            } catch (e: Exception) {
                // service not running
            }
        }
    }
}
