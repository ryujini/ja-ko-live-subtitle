package com.ryujini.jakolivesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared Gemma model is what keeps four 지니 apps from holding four copies, so the
 * provider row parsing, the four authorities and the settings wording are pinned down here.
 */
class ModelShareTest {

    @Test
    fun `a ready provider row carries model name, size and version`() {
        val status = ModelShare.fromColumns(
            mapOf(
                "model_id" to "gemma-4-E2B-it",
                "file_name" to "gemma-4-E2B-it.litertlm",
                "size_bytes" to "2588147712",
                "ready" to "1",
                "version" to "1"
            )
        )
        assertTrue(status.ready)
        assertEquals("gemma-4-E2B-it.litertlm", status.fileName)
        assertEquals(2_588_147_712L, status.sizeBytes)
        assertEquals("2.6GB", status.sizeLabel)
        assertTrue(status.summary("지니장기").contains("지니장기"))
    }

    @Test
    fun `ready accepts true and 0 means not ready`() {
        assertTrue(ModelShare.fromColumns(mapOf("ready" to "true")).ready)
        assertFalse(ModelShare.fromColumns(mapOf("ready" to "0", "file_name" to "x.litertlm")).ready)
        val empty = ModelShare.fromColumns(emptyMap())
        assertFalse(empty.ready)
        assertEquals(JiniModel.FILE_NAME, empty.fileName)
        assertTrue(empty.summary().contains("모델 없음"))
    }

    @Test
    fun `the four jini apps are all asked, this app included`() {
        val authorities = ModelShare.PEERS.map { it.authority }
        assertTrue(authorities.contains("com.ryujini.cleanshieldbrowser.modelshare"))
        assertTrue(authorities.contains("com.ryujini.jinijanggi.modelshare"))
        assertTrue(authorities.contains("com.ryujini.jakolivesubtitle.modelshare"))
        assertTrue(authorities.contains("com.ryujini.jiniphoto.modelshare"))
        assertEquals(ModelShareProvider.AUTHORITY, ModelShare.SELF_AUTHORITY)
        assertEquals("com.ryujini.permission.JINI_MODEL_SHARE", ModelShare.PERMISSION)
    }

    @Test
    fun `the download target is the litert-lm build of gemma 4 e2b`() {
        assertEquals("gemma-4-E2B-it.litertlm", JiniModel.FILE_NAME)
        assertTrue(JiniModel.DEFAULT_URL.startsWith("https://huggingface.co/litert-community/gemma-4"))
        assertTrue(JiniModel.EXPECTED_BYTES > 2_000_000_000L)
        assertEquals("약 2.6GB", JiniModel.downloadSummary())
    }
}
