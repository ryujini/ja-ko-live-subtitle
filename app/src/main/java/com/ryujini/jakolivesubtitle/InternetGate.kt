package com.ryujini.jakolivesubtitle

import android.content.Context

/**
 * v1.5.0: 설정의 '외부 인터넷 연결 허용' 한 곳에서 앱이 바깥으로 나가는 모든 길을 막습니다.
 *
 * 안드로이드는 앱 하나의 통신만 OS 차원에서 끊는 방법을 주지 않으므로, 앱이 실제로 연결을
 * 여는 지점(제미나이 라이브 WebSocket, GitHub 업데이트 확인·APK 내려받기, SenseVoice 모델,
 * ML Kit 번역 모델, Android 음성인식)이 모두 이 판단을 먼저 거칩니다.
 */
object InternetGate {

    /** 차단 중일 때 화면에 그대로 보여 주는 안내. */
    const val NOTICE =
        "외부 인터넷 연결이 꺼져 있습니다 — 설정의 '외부 인터넷 연결 허용'을 켜면 다시 연결합니다."

    /** 이 기기에서 인터넷을 써도 되는지(사용자 설정, 기본 ON). */
    fun allowed(context: Context): Boolean = Prefs.internetAllowed(context)

    /**
     * 내려받기가 필요한 자원(모델·APK)을 지금 받아도 되는지.
     *
     * 이미 폰에 있는 파일은 인터넷 없이도 쓸 수 있으므로, 인터넷이 꺼져 있어도 [alreadyOnPhone]
     * 이면 그대로 진행합니다. 순수 함수라 JVM 단위 테스트로 확인합니다.
     */
    fun mayDownload(allowed: Boolean, alreadyOnPhone: Boolean): Boolean =
        allowed || alreadyOnPhone

    /** 설정에서 인터넷을 꺼 둔 상태라 연결을 시작하지 않을 때의 짧은 이유. */
    fun blockedReason(what: String): String = "$what — $NOTICE"
}
