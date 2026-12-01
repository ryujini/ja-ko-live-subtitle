package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v1.3.4: 백그라운드 내려받기가 알림바에 보여 줄 진행률과 저장 파일 이름을 고정해 둡니다.
 * 실제 내려받기는 안드로이드 서비스에서 돌지만, 이 두 가지는 순수 함수라 JVM 에서 확인합니다.
 */
class UpdateDownloaderTest {

    @Test
    fun `progress percent is clamped between zero and hundred`() {
        assertEquals(0, UpdateDownloader.percentOf(0, 1000))
        assertEquals(50, UpdateDownloader.percentOf(500, 1000))
        assertEquals(100, UpdateDownloader.percentOf(1000, 1000))
        // 서버가 알려 준 크기보다 더 받아도 100 을 넘지 않습니다.
        assertEquals(100, UpdateDownloader.percentOf(1200, 1000))
    }

    @Test
    fun `progress percent is zero when total size is unknown`() {
        assertEquals(0, UpdateDownloader.percentOf(0, 0))
        assertEquals(0, UpdateDownloader.percentOf(5000, -1))
    }

    @Test
    fun `asset name keeps only a plain apk file name`() {
        assertEquals(
            "ja-ko-live-subtitle-v1.3.4.apk",
            UpdateDownloader.safeName("ja-ko-live-subtitle-v1.3.4.apk", "update.apk")
        )
        // 경로를 벗어나려는 이름은 파일 이름만 남습니다.
        assertEquals("evil.apk", UpdateDownloader.safeName("../../evil.apk", "update.apk"))
        assertEquals("evil.apk", UpdateDownloader.safeName("..\\..\\evil.apk", "update.apk"))
        // APK 가 아니거나 빈 이름이면 기본 이름을 씁니다.
        assertEquals("update.apk", UpdateDownloader.safeName("notes.txt", "update.apk"))
        assertEquals("update.apk", UpdateDownloader.safeName("   ", "update.apk"))
    }
}
