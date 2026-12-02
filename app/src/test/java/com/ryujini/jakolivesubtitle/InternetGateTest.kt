package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.0: 앱이 바깥으로 나가는 길을 막는 규칙과, 엔진 선택지가 정확히 둘뿐인지 고정합니다.
 */
class InternetGateTest {

    @Test
    fun `a model already on the phone is used even with the internet switched off`() {
        assertTrue(InternetGate.mayDownload(allowed = false, alreadyOnPhone = true))
        assertTrue(InternetGate.mayDownload(allowed = true, alreadyOnPhone = false))
        assertTrue(InternetGate.mayDownload(allowed = true, alreadyOnPhone = true))
        assertFalse(InternetGate.mayDownload(allowed = false, alreadyOnPhone = false))
    }

    @Test
    fun `the blocked notice points at the settings switch`() {
        val text = InternetGate.blockedReason("자동 업데이트")
        assertTrue(text.startsWith("자동 업데이트"))
        assertTrue(text.contains("외부 인터넷 연결 허용"))
    }

    @Test
    fun `the engine chooser offers exactly the two settled engines`() {
        val modes = Prefs.Mode.entries
        assertEquals(2, modes.size)
        assertEquals(Prefs.Mode.OFFLINE, modes[0])
        assertEquals(Prefs.Mode.GEMINI, modes[1])
        assertTrue(modes[0].label.contains("SenseVoice"))
        assertTrue(modes[1].label.contains("제미나이"))
        // 예전 버전이 저장해 둔 엔진 이름은 기본(내장 SenseVoice)으로 되돌아옵니다.
        assertEquals(Prefs.Mode.OFFLINE, Prefs.Mode.from("openai"))
        assertEquals(Prefs.Mode.OFFLINE, Prefs.Mode.from(null))
        assertEquals(Prefs.Mode.GEMINI, Prefs.Mode.from("gemini"))
    }
}
