package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared-model status decides what the settings screen says about 지니 AI 허브. */
class JiniAiHubTest {

    @Test
    fun `a ready hub shows the model and its size`() {
        val status = JiniAiHub.Status.fromValues(
            modelId = "gemma-4-2b",
            fileName = "gemma4.litertlm",
            sizeBytes = 2L * 1024 * 1024 * 1024,
            readyFlag = 1,
            version = "1.0.0"
        )
        assertTrue(status.installed)
        assertTrue(status.ready)
        assertTrue(status.summary().contains("준비됨"))
        assertTrue(status.summary().contains("gemma4.litertlm"))
        assertTrue(status.summary().contains("2.0GB"))
    }

    @Test
    fun `an installed hub without the model is not ready`() {
        val status = JiniAiHub.Status.fromValues("gemma-4-2b", "gemma4.litertlm", 0L, 0, "1.0.0")
        assertTrue(status.installed)
        assertFalse(status.ready)
        assertTrue(status.summary().contains("모델 준비 전"))
    }

    @Test
    fun `a missing hub and a permission failure read differently`() {
        assertEquals(
            "지니 AI 허브 미설치 — 설치하면 Gemma 모델을 나눠 씁니다",
            JiniAiHub.Status.MISSING.summary()
        )
        val denied = JiniAiHub.Status(installed = false, ready = false, error = "같은 서명 키가 아닙니다")
        assertTrue(denied.summary().contains("연결 불가"))
        assertTrue(denied.summary().contains("같은 서명 키가 아닙니다"))
    }

    @Test
    fun `blank names fall back to a readable label`() {
        val status = JiniAiHub.Status.fromValues("", "", 500L * 1024 * 1024, 1, "")
        assertTrue(status.summary().contains("모델 500MB"))
    }
}
