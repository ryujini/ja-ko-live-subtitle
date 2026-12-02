package com.ryujini.jakolivesubtitle

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import java.io.File

/**
 * v1.3.4: 새 버전 APK 를 내려받는 포그라운드 서비스(`dataSync`).
 *
 * v1.3.3 까지는 `MainActivity` 의 코루틴이 APK 를 받았기 때문에, 설정 화면에서 다른 앱으로
 * 넘어가거나 화면이 꺼지면 안드로이드가 앱 프로세스를 정리하면서 내려받기가 끊겼습니다.
 * 이제 내려받기는 이 서비스가 맡고, 알림바에 진행률을 그립니다.
 *
 * 끝나면
 *  - 앱 화면이 앞에 떠 있으면: 화면([MainActivity])이 곧바로 설치 화면을 엽니다.
 *  - 백그라운드·화면 꺼짐이면: "준비 완료" 알림을 띄우고, 그 알림을 누르면 곧바로 설치
 *    화면이 열립니다(PendingIntent 로 시작하는 화면은 백그라운드 시작 제한에 걸리지 않음).
 */
class UpdateService : Service() {

    @Volatile private var cancelled = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        UpdateNotifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            // 워커가 읽기 루프에서 스스로 멈추고 정리합니다(파일은 이어 받기 위해 남깁니다).
            cancelled = true
            UpdateNotifications.showProgress(this, UpdateStatus.version, -1)
            return START_NOT_STICKY
        }

        // v1.5.0: '외부 인터넷 연결 허용'이 꺼져 있으면 포그라운드로 올라가지 않고 바로 끝냅니다.
        if (!Prefs.internetAllowed(this)) {
            UpdateStatus.failed("외부 인터넷 연결이 꺼져 있어 내려받지 않았습니다")
            stopEverything()
            return START_NOT_STICKY
        }

        val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
        val version = intent?.getStringExtra(EXTRA_VERSION).orEmpty()
        val name = intent?.getStringExtra(EXTRA_NAME).orEmpty()
        val bytes = intent?.getLongExtra(EXTRA_BYTES, 0L) ?: 0L
        if (url.isBlank() || worker?.isAlive == true) {
            if (url.isBlank()) {
                UpdateStatus.failed("내려받기 주소가 없습니다")
                stopEverything()
            }
            return START_NOT_STICKY
        }

        val release = UpdateChecker.Release(
            tag = "v$version",
            name = "",
            notes = "",
            assetName = name,
            assetUrl = url,
            assetBytes = bytes
        )

        // 알림바 진행률을 그리려면 곧바로 포그라운드로 올라가야 합니다(수 초 안에).
        UpdateNotifications.ensureChannels(this)
        val first = UpdateNotifications.progress(this, version, 0)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    UpdateNotifications.FOREGROUND_ID,
                    first,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(UpdateNotifications.FOREGROUND_ID, first)
            }
        } catch (e: Exception) {
            // 포그라운드를 못 올리면 내려받기도 포기하고 화면에 알립니다.
            UpdateStatus.failed("백그라운드 내려받기를 시작하지 못했습니다")
            stopEverything()
            return START_NOT_STICKY
        }
        acquireWakeLock()

        UpdateStatus.downloading(this, version, 0)
        cancelled = false
        val thread = Thread({ run(release, version) }, "update-download")
        worker = thread
        thread.start()
        return START_NOT_STICKY
    }

    private fun run(release: UpdateChecker.Release, version: String) {
        var lastShown = -1L
        val result = UpdateDownloader.fetch(
            applicationContext,
            release,
            // 설정에서 인터넷을 끄면 진행 중인 내려받기도 다음 블록에서 곧바로 멈춥니다.
            isCancelled = { cancelled || !Prefs.internetAllowed(this) }
        ) { percent ->
            val shown = if (percent < 0) -2L else percent.toLong()
            if (shown != lastShown) {
                lastShown = shown
                if (percent >= 0) UpdateStatus.downloading(this, version, percent)
                UpdateNotifications.showProgress(this, version, percent)
            }
        }
        when (result) {
            is UpdateDownloader.Result.Done -> onDone(result.apk, version)
            is UpdateDownloader.Result.Failed -> onFailed(result.message, version)
            is UpdateDownloader.Result.Cancelled -> {
                UpdateStatus.failed("내려받기를 취소했습니다")
                UpdateNotifications.clearProgress(this)
            }
        }
        stopEverything()
    }

    private fun onDone(apk: File, version: String) {
        UpdateStatus.ready(this, version, apk)
        UpdateNotifications.clearProgress(this)
        // 화면이 떠 있으면 MainActivity 가 바로 설치 화면을 엽니다.
        if (!UpdateStatus.activityVisible) {
            UpdateNotifications.showReady(this, version, apk)
        }
    }

    private fun onFailed(message: String, version: String) {
        UpdateStatus.failed(message)
        if (!UpdateStatus.activityVisible) {
            UpdateNotifications.showFailed(this, version, message)
        }
        UpdateNotifications.clearProgress(this)
    }

    private fun acquireWakeLock() {
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JaKo:update").apply {
                setReferenceCounted(false)
                acquire(15 * 60 * 1000L)
            }
        } catch (e: Exception) {
            // 화면이 꺼져도 대개는 네트워크가 살아 있습니다. 잠금을 못 잡아도 계속합니다.
        }
    }

    private fun stopEverything() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            // 이미 풀렸습니다.
        }
        wakeLock = null
        worker = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            // 무시
        }
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.ryujini.jakolivesubtitle.action.UPDATE_START"
        const val ACTION_CANCEL = "com.ryujini.jakolivesubtitle.action.UPDATE_CANCEL"

        private const val EXTRA_URL = "url"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_VERSION = "version"
        private const val EXTRA_BYTES = "bytes"

        /** 설정 화면의 '업데이트 설치' 버튼이 부릅니다. */
        fun start(context: Context, release: UpdateChecker.Release) {
            val intent = Intent(context, UpdateService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URL, release.assetUrl)
                putExtra(EXTRA_NAME, release.assetName)
                putExtra(EXTRA_VERSION, release.version)
                putExtra(EXTRA_BYTES, release.assetBytes)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            try {
                context.startService(
                    Intent(context, UpdateService::class.java).setAction(ACTION_CANCEL)
                )
            } catch (e: Exception) {
                // 서비스가 없습니다.
            }
        }
    }
}
