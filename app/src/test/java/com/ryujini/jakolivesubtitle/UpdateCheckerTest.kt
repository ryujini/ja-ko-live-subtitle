package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The update check decides on its own whether the APK on GitHub is worth installing, so the
 * version comparison and the release parsing are pinned down here.
 */
class UpdateCheckerTest {

    private val sample = """
        {
          "tag_name": "v1.3.3",
          "name": "일영 한글자막 v1.3.3",
          "body": "자막 지연 개선",
          "assets": [
            {"name": "checksum.txt", "browser_download_url": "https://example.com/checksum.txt", "size": 12},
            {"name": "ja-ko-live-subtitle-v1.3.3.apk", "browser_download_url": "https://example.com/app.apk", "size": 15728640}
          ]
        }
    """.trimIndent()

    @Test
    fun `normalizes the tag into a dotted version`() {
        assertEquals("1.3.2", UpdateChecker.normalizeVersion("v1.3.2"))
        assertEquals("1.3.2", UpdateChecker.normalizeVersion(" V1.3.2 "))
        assertEquals("1.3.2", UpdateChecker.normalizeVersion("1.3.2-beta"))
    }

    @Test
    fun `compares dotted versions numerically`() {
        assertTrue(UpdateChecker.isNewer("1.3.10", "1.3.9"))
        assertTrue(UpdateChecker.isNewer("1.4", "1.3.99"))
        assertTrue(UpdateChecker.isNewer("v1.3.3", "1.3.2"))
        assertFalse(UpdateChecker.isNewer("1.3.2", "1.3.2"))
        assertFalse(UpdateChecker.isNewer("1.2.9", "1.3.2"))
    }

    @Test
    fun `reads the apk asset of the latest release`() {
        val release = UpdateChecker.parseRelease(sample)
        assertNotNull(release)
        release!!
        assertEquals("1.3.3", release.version)
        assertEquals("ja-ko-live-subtitle-v1.3.3.apk", release.assetName)
        assertEquals("https://example.com/app.apk", release.assetUrl)
        assertEquals(15L * 1024 * 1024, release.assetBytes)
        assertEquals("15MB", release.sizeText())
    }

    @Test
    fun `does not touch the network when the internet switch is off`() {
        // v1.5.0: '외부 인터넷 연결 허용'이 꺼져 있으면 GitHub 에 묻지도 않습니다.
        val blocked = UpdateChecker.check("1.4.0", internetAllowed = false)
        assertTrue(blocked is UpdateChecker.Result.Blocked)
        assertEquals(
            UpdateChecker.BLOCKED_MESSAGE,
            (blocked as UpdateChecker.Result.Blocked).message
        )
        assertTrue(blocked.message.contains("외부 인터넷 연결 허용"))
    }

    @Test
    fun `ignores releases without an apk and broken json`() {
        assertNull(
            UpdateChecker.parseRelease(
                """{"tag_name":"v9.9.9","assets":[{"name":"notes.txt","browser_download_url":"x","size":1}]}"""
            )
        )
        assertNull(UpdateChecker.parseRelease("not json"))
        assertNull(UpdateChecker.parseRelease("""{"tag_name":"v1.0.0"}"""))
    }
}
