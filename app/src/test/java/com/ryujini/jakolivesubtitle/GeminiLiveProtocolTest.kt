package com.ryujini.jakolivesubtitle

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Live API wire format is the part that breaks silently when a field name or nesting is
 * wrong, so every message the app sends and every server message it must understand is pinned
 * down here.
 */
class GeminiLiveProtocolTest {

    // ---------------------------------------------------------------- client -> server

    @Test
    fun `endpoint points at BidiGenerateContent with the key`() {
        val url = GeminiLiveProtocol.endpoint("  AIzaTESTKEY  ")
        assertTrue(url.startsWith("wss://generativelanguage.googleapis.com/ws/"))
        assertTrue(url.contains("google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"))
        assertTrue(url.endsWith("?key=AIzaTESTKEY"))
        assertFalse("key must be trimmed", url.contains("AIzaTESTKEY "))
    }

    @Test
    fun `transcribe setup asks for text and final transcripts`() {
        val setup = JSONObject(GeminiLiveProtocol.setupMessage()).getJSONObject("setup")

        assertEquals("models/gemini-3.5-transcribe-live", setup.getString("model"))

        val config = setup.getJSONObject("generationConfig")
        val modalities = config.getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("TEXT", modalities.getString(0))

        val transcription = setup.getJSONObject("inputAudioTranscription")
        assertEquals("VERBATIM", transcription.getString("mode"))
        assertEquals(0, transcription.getJSONArray("languageCodes").length())

        // Our own Silero gate owns turn taking, so server VAD must be off.
        val vad = setup.getJSONObject("realtimeInputConfig")
            .getJSONObject("automaticActivityDetection")
        assertTrue(vad.getBoolean("disabled"))

        // The transcription model does not take a subtitle persona.
        assertFalse(setup.has("systemInstruction"))
    }

    @Test
    fun `subtitle agent setup carries the Korean subtitle instruction and limits output`() {
        val setup = JSONObject(
            GeminiLiveProtocol.setupMessage(GeminiLiveProtocol.Profile.SUBTITLE_AGENT)
        ).getJSONObject("setup")

        assertEquals("models/gemini-3.8-live", setup.getString("model"))

        val config = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", config.getJSONArray("responseModalities").getString(0))
        assertEquals(0.2, config.getDouble("temperature"), 0.0001)
        assertEquals(120, config.getInt("maxOutputTokens"))

        // The spoken answer's transcript is what becomes the subtitle.
        assertTrue(setup.has("outputAudioTranscription"))

        val instruction = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertTrue(instruction.contains("Korean subtitle"))
        assertTrue(instruction.contains("English and Japanese"))
        assertTrue(instruction.contains("No quotation marks"))
        assertTrue(
            "must say what to do when nobody speaks",
            instruction.contains("empty response")
        )

        assertTrue(
            setup.getJSONObject("realtimeInputConfig")
                .getJSONObject("automaticActivityDetection")
                .getBoolean("disabled")
        )
    }

    @Test
    fun `audio message is base64 PCM with the 16 kHz mime type`() {
        val pcm = ByteArray(640) { (it % 251).toByte() }
        val json = JSONObject(GeminiLiveProtocol.audioMessage(pcm))
        val blob = json.getJSONObject("realtimeInput").getJSONObject("audio")

        assertEquals("audio/pcm;rate=16000", blob.getString("mimeType"))
        assertTrue(pcm.contentEquals(GeminiLiveProtocol.decodePcm(blob.getString("data"))))
        // 16-bit mono at 16 kHz: 32 ms is 512 samples = 1024 bytes.
        assertEquals(1024, GeminiLiveProtocol.decodePcm(
            JSONObject(GeminiLiveProtocol.audioMessage(ByteArray(1024)))
                .getJSONObject("realtimeInput")
                .getJSONObject("audio")
                .getString("data")
        ).size)
    }

    @Test
    fun `activity start and end are realtime input markers`() {
        val start = JSONObject(GeminiLiveProtocol.activityStartMessage()).getJSONObject("realtimeInput")
        assertTrue(start.has("activityStart"))
        val end = JSONObject(GeminiLiveProtocol.activityEndMessage()).getJSONObject("realtimeInput")
        assertTrue(end.has("activityEnd"))
    }

    // ---------------------------------------------------------------- server -> client

    @Test
    fun `setup complete is recognised`() {
        val events = GeminiLiveProtocol.parse("""{"setupComplete":{}}""")
        assertEquals(1, events.size)
        assertTrue(events[0] is GeminiLiveProtocol.Event.SetupComplete)
    }

    @Test
    fun `final transcript is recognised`() {
        val events = GeminiLiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"そんなはずはない"}}}"""
        )
        val transcript = events.filterIsInstance<GeminiLiveProtocol.Event.Transcript>()
        assertEquals(1, transcript.size)
        assertEquals("そんなはずはない", transcript[0].text)
    }

    @Test
    fun `interim transcript is kept apart from the final one`() {
        val events = GeminiLiveProtocol.parse(
            """{"serverContent":{"interimInputTranscription":{"text":"I never"}}}"""
        )
        assertEquals(1, events.size)
        assertEquals(
            "I never",
            (events[0] as GeminiLiveProtocol.Event.InterimTranscript).text
        )
    }

    @Test
    fun `model turn text parts are joined and turnComplete follows`() {
        val events = GeminiLiveProtocol.parse(
            """{"serverContent":{"modelTurn":{"parts":[{"text":"저건 "},{"text":"거짓말이야."}]},"turnComplete":true}}"""
        )
        val text = events.filterIsInstance<GeminiLiveProtocol.Event.ModelText>()
        assertEquals(1, text.size)
        assertEquals("저건 거짓말이야.", text[0].text)
        assertTrue(events.last() is GeminiLiveProtocol.Event.TurnComplete)
    }

    @Test
    fun `output transcription of the spoken answer is model text`() {
        val events = GeminiLiveProtocol.parse(
            """{"serverContent":{"outputTranscription":{"text":"괜찮아요?"}}}"""
        )
        val text = events.filterIsInstance<GeminiLiveProtocol.Event.ModelText>()
        assertEquals(1, text.size)
        assertEquals("괜찮아요?", text[0].text)
    }

    @Test
    fun `audio-only model parts do not leak into the subtitle`() {
        val events = GeminiLiveProtocol.parse(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"AAAA"}}]}}}"""
        )
        assertTrue(events.filterIsInstance<GeminiLiveProtocol.Event.ModelText>().isEmpty())
    }

    @Test
    fun `server error becomes a failure with code and message`() {
        val events = GeminiLiveProtocol.parse(
            """{"error":{"code":403,"message":"API key not valid. Please pass a valid API key."}}"""
        )
        val failure = events.filterIsInstance<GeminiLiveProtocol.Event.Failure>()
        assertEquals(1, failure.size)
        assertEquals(403, failure[0].code)
        assertTrue(failure[0].message.contains("API key not valid"))
    }

    @Test
    fun `generation complete closes the turn like turnComplete`() {
        // The streaming transcription model ends a turn with generationComplete, not turnComplete.
        val events = GeminiLiveProtocol.parse("""{"serverContent":{"generationComplete":true}}""")
        assertEquals(1, events.size)
        assertTrue(events[0] is GeminiLiveProtocol.Event.TurnComplete)
    }

    @Test
    fun `unknown or broken messages are ignored`() {
        assertTrue(GeminiLiveProtocol.parse("not json").isEmpty())
        assertTrue(GeminiLiveProtocol.parse("""{"serverContent":{}}""").isEmpty())
    }
}
