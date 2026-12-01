package com.ryujini.jakolivesubtitle

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * v1.3.4: 업데이트 내려받기 알림.
 *
 * 안드로이드 기본 내려받기(DownloadManager) 알림을 누르면 아무 일도 없고 '내 파일'을 열어야
 * 하는 기기가 많아서, 진행률과 "설치" 알림을 앱이 직접 만듭니다. 완료 알림의 탭 동작은
 * [PendingIntent.getActivity] 로 감싼 설치 인텐트라서, 앱이 백그라운드여도 누르면 곧바로
 * 안드로이드 패키지 설치 화면이 열립니다.
 */
object UpdateNotifications {

    private const val CHANNEL_PROGRESS = "update_download"
    private const val CHANNEL_READY = "update_ready"
    private const val ID_PROGRESS = 2001
    private const val ID_READY = 2002
    private const val ID_FAILED = 2003

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val progress = NotificationChannel(
            CHANNEL_PROGRESS,
            "업데이트 내려받기",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "새 버전 APK 를 내려받는 동안 진행률을 보여 줍니다."
            setShowBadge(false)
        }
        val ready = NotificationChannel(
            CHANNEL_READY,
            "업데이트 설치",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "새 버전 내려받기가 끝나면 알려 줍니다. 누르면 설치 화면이 열립니다."
        }
        manager.createNotificationChannel(progress)
        manager.createNotificationChannel(ready)
    }

    fun progress(context: Context, version: String, percent: Int): Notification {
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancel = PendingIntent.getService(
            context,
            1,
            Intent(context, UpdateService::class.java).setAction(UpdateService.ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (percent >= 0) "v$version 내려받는 중… $percent%" else "v$version 내려받는 중…"
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle("일영 한글자막 업데이트")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "취소", cancel)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (percent >= 0) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    /**
     * 다운로드 완료 알림. 누르면 [UpdateChecker.installIntent] 가 그대로 열립니다.
     * (앱이 백그라운드여도 PendingIntent 로 시작하는 화면은 막히지 않습니다.)
     */
    fun ready(context: Context, version: String, apk: java.io.File): Notification {
        val install = PendingIntent.getActivity(
            context,
            ID_READY,
            UpdateChecker.installIntent(context, apk),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_READY)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle("일영 한글자막 v$version 준비 완료")
            .setContentText("눌러서 바로 설치하세요")
            .setStyle(NotificationCompat.BigTextStyle().bigText("눌러서 바로 설치하세요"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setContentIntent(install)
            .build()
    }

    fun failed(context: Context, version: String, why: String): Notification {
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_READY)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle("일영 한글자막 v$version 내려받기 실패")
            .setContentText("$why — 앱을 열어 다시 시도해 주세요")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
    }

    /** 진행 중 알림을 지웁니다(완료·실패 알림으로 바뀔 때). */
    fun clearProgress(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(ID_PROGRESS)
    }

    fun showProgress(context: Context, version: String, percent: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(ID_PROGRESS, progress(context, version, percent))
        } catch (e: Exception) {
            // 알림을 못 보내도 내려받기는 계속합니다.
        }
    }

    fun showReady(context: Context, version: String, apk: java.io.File) {
        clearProgress(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(ID_READY, ready(context, version, apk))
        } catch (e: Exception) {
            // 알림 권한이 없으면 다음에 앱을 열 때 설치 화면을 대신 띄웁니다.
        }
    }

    fun showFailed(context: Context, version: String, why: String) {
        clearProgress(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(ID_FAILED, failed(context, version, why))
        } catch (e: Exception) {
            // 무시
        }
    }

    const val FOREGROUND_ID = ID_PROGRESS
}
