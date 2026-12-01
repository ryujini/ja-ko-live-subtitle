package com.ryujini.jakolivesubtitle

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Wire format of the Gemini **Live API** (BidiGenerateContent over WebSocket), kept apart from
 * the networking so it can be unit tested on the JVM.
 *
 * Everything here mirrors the documented JSON of
 * `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent`:
 *
 *   client -> {"setup": {...}}                          (first and only message of its kind)
 *   client -> {"realtimeInput": {"activityStart": {}}}
 *   client -> {"realtimeInput": {"audio": {mimeType, data}}}
 *   client -> {"realtimeInput": {"activityEnd": {}}}
 *   server -> {"setupComplete": {}}
 *   server -> {"serverContent": {"interimInputTranscription": ..., "inputTranscription": ...,
 *                                "modelTurn": {"parts": [{"text": ...}]},
 *                                "generationComplete": true}}   (transcribe model)
 *   server -> {"serverContent": {..., "turnComplete": true}}    (conversational model)
 *
 * Every one of these server messages arrives as a **binary** WebSocket frame (v1.3.3).
 *
 * Audio is raw 16-bit little-endian mono PCM at 16 kHz, base64 encoded inside the JSON.
 */
object GeminiLiveProtocol {

    const val WS_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    /** Input audio format Gemini expects. */
    const val MIME_TYPE = "audio/pcm;rate=16000"

    /**
     * Which Live model we talk to.
     *
     *  - [TRANSCRIBE] is a dedicated streaming speech-to-text model (the only current Live
     *    model that answers with `TEXT`), so the phone turns its transcript into a Korean line.
     *  - [SUBTITLE_AGENT] is a conversational Live model asked to answer with a Korean
     *    subtitle; its spoken answer comes back as a text transcript. Used as a fallback when
     *    the transcription model is not available to the key.
     *
     * Both are tried through the same listener/pipeline, so switching is a one-line change.
     */
    enum class Profile(val model: String) {
        TRANSCRIBE("models/gemini-3.5-transcribe-live"),
        SUBTITLE_AGENT("models/gemini-3.8-live")
    }

    /**
     * A live subtitle writer: Korean only, no quotes, no labels, nothing when nobody speaks.
     * Sent as the system instruction of the conversational profile.
     */
    const val KOREAN_SUBTITLE_INSTRUCTION =
        "You are a real-time Korean subtitle writer for English and Japanese drama or video dialogue. " +
            "You receive a short stretch of the video's audio. Answer with ONLY the natural Korean subtitle " +
            "for the dialogue you hear.\n" +
            "Rules:\n" +
            "1. Korean only. Never output English or Japanese, no romaji, no reading of the original.\n" +
            "2. No quotation marks, no speaker labels, no timestamps, no explanations, no notes.\n" +
            "3. At most two short sentences, written like a broadcast subtitle, faithful to meaning and tone.\n" +
            "4. If the audio has no clear speech (music, effects, noise, silence), answer with an empty response."

    /** `?key=...` is how the API key is passed to the WebSocket endpoint. */
    fun endpoint(apiKey: String): String = WS_URL + "?key=" + apiKey.trim()

    /** First message of the session. The server must answer with `setupComplete` before audio. */
    fun setupMessage(profile: Profile = Profile.TRANSCRIBE): String {
        val setup = JSONObject()
        setup.put("model", profile.model)

        // We do our own Silero VAD on the phone, so the server must not cut turns by itself:
        // it would reply to half-heard speech and its silence window would add delay.
        setup.put(
            "realtimeInputConfig",
            JSONObject().put(
                "automaticActivityDetection",
                JSONObject().put("disabled", true)
            )
        )

        when (profile) {
            Profile.TRANSCRIBE -> {
                val config = JSONObject().put("responseModalities", JSONArray().put("TEXT"))
                setup.put("generationConfig", config)
                // VERBATIM returns just the speech that was just finalized, which is what a
                // subtitle line needs; SMART mode returns the whole session transcript instead.
                setup.put(
                    "inputAudioTranscription",
                    JSONObject()
                        .put("languageCodes", JSONArray()) // empty = detect the language
                        .put("mode", "VERBATIM")
                )
            }

            Profile.SUBTITLE_AGENT -> {
                val config = JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put("temperature", 0.2)
                    .put("maxOutputTokens", 120)
                setup.put("generationConfig", config)
                // The model answers with speech; this is the text of what it said.
                setup.put("outputAudioTranscription", JSONObject())
                setup.put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", KOREAN_SUBTITLE_INSTRUCTION))
                    )
                )
            }
        }
        return JSONObject().put("setup", setup).toString()
    }

    /** Marks the beginning of one spoken turn (automatic VAD is off). */
    fun activityStartMessage(): String =
        JSONObject().put("realtimeInput", JSONObject().put("activityStart", JSONObject())).toString()

    /** Marks the end of one spoken turn: the server finalizes the transcript right away. */
    fun activityEndMessage(): String =
        JSONObject().put("realtimeInput", JSONObject().put("activityEnd", JSONObject())).toString()

    /** One chunk of 16 kHz PCM as base64 inside `realtimeInput.audio`. */
    fun audioMessage(pcm: ByteArray): String {
        val blob = JSONObject()
            .put("mimeType", MIME_TYPE)
            .put("data", encodePcm(pcm))
        return JSONObject()
            .put("realtimeInput", JSONObject().put("audio", blob))
            .toString()
    }

    fun encodePcm(pcm: ByteArray): String = Base64.getEncoder().encodeToString(pcm)

    fun decodePcm(data: String): ByteArray = Base64.getDecoder().decode(data)

    // ------------------------------------------------------------------ server -> client

    sealed class Event {
        /** The session is configured and audio may flow. */
        object SetupComplete : Event()

        /** Speculative transcript of speech still in progress (source language). */
        data class InterimTranscript(val text: String) : Event()

        /** Finalized transcript of the turn just spoken (source language). */
        data class Transcript(val text: String) : Event()

        /** Text the model itself produced (already the Korean subtitle in the agent profile). */
        data class ModelText(val text: String) : Event()

        /** The model finished its turn. */
        object TurnComplete : Event()

        /** The server reported an error (bad key, unknown model, quota, ...). */
        data class Failure(val code: Int, val message: String) : Event()

        /** The session is going away; the client should reconnect. */
        data class GoAway(val message: String) : Event()
    }

    /**
     * Turns one server message into the events it carries. A single message may carry several
     * (for example a text part and `turnComplete`), so this returns a list.
     */
    fun parse(message: String): List<Event> {
        val json = try {
            JSONObject(message)
        } catch (e: Exception) {
            return emptyList()
        }

        val out = ArrayList<Event>(2)
        if (json.has("setupComplete")) out.add(Event.SetupComplete)

        json.optJSONObject("error")?.let { error ->
            out.add(Event.Failure(error.optInt("code", 0), error.optString("message")))
        }
        json.optJSONObject("goAway")?.let { away ->
            out.add(Event.GoAway(away.optString("message").ifBlank { "session closing" }))
        }

        val content = json.optJSONObject("serverContent") ?: return out

        content.optJSONObject("interimInputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
            ?.let { out.add(Event.InterimTranscript(it)) }

        content.optJSONObject("inputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
            ?.let { out.add(Event.Transcript(it)) }

        content.optJSONObject("outputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
            ?.let { out.add(Event.ModelText(it)) }

        val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            val text = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val piece = part.optString("text")
                // Audio parts only carry inlineData; never pull their bytes into memory here.
                if (piece.isNotEmpty()) text.append(piece)
            }
            if (text.isNotBlank()) out.add(Event.ModelText(text.toString()))
        }

        // The transcription model closes a turn with `generationComplete`; the conversational
        // model uses `turnComplete`. Either one means "this answer is finished", so both are
        // reported as [Event.TurnComplete] and the subtitle is committed once.
        if (content.optBoolean("turnComplete", false) ||
            content.optBoolean("generationComplete", false)
        ) {
            out.add(Event.TurnComplete)
        }

        return out
    }
}
