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

    override fun onCreate() {
        super.onCreate()
        engine = CaptionEngine(this)
        overlay = OverlayController(
            context = this,
            onPlay = { onPlayClicked() },
            onPause = { onPauseClicked() },
            onExit = { stopEverything(exitApp = true) }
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
                engine.start(intent.getIntExtra(EXTRA_RESULT_CODE, 0), data)
            }

            ACTION_PAUSE -> {
                engine.pause()
                overlay.setPaused(true)
                updateNotification("일시정지됨")
            }

            ACTION_RESUME -> {
                engine.resume()
                overlay.setPaused(false)
                updateNotification("듣는 중")
            }

            ACTION_STOP -> stopEverything(exitApp = true)
        }
        return START_NOT_STICKY
    }

    private fun onPlayClicked() {
        if (engine.isActive) {
            engine.resume()
            overlay.setPaused(false)
            overlay.setActive(true)
            return
        }
        // No capture session (never started or dropped): ask for screen-capture consent again.
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_START_CAPTURE, true)
        }
        startActivity(intent)
        overlay.setStatus("화면 캡처를 허용해 주세요")
    }

    private fun onPauseClicked() {
        if (!engine.isActive) return
        engine.pause()
        overlay.setPaused(true)
        updateNotification("일시정지됨")
    }

    private fun stopEverything(exitApp: Boolean) {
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
