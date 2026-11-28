package com.ryujini.jakolivesubtitle

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Online translation engines for the "high performance AI" modes.
 *
 * Both take a short WAV clip (16 kHz, 16-bit, mono PCM) of the drama's audio and return a
 * single Korean subtitle line. Nothing is kept on the server side by us; the clip is only
 * the 2-4 seconds that were just spoken.
 */
object AiClient {

    private const val TAG = "AiClient"
    const val SAMPLE_RATE = 16_000

    private const val GEMINI_MODEL = "gemini-2.5-flash"
    private const val GEMINI_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent"
    private const val OPENAI_TRANSCRIBE = "https://api.openai.com/v1/audio/transcriptions"
    private const val OPENAI_CHAT = "https://api.openai.com/v1/chat/completions"

    class AiException(val status: Int, message: String) : Exception(message)

    private const val GEMINI_PROMPT = """You are a Korean subtitle writer for Japanese TV dramas.
Listen to this audio clip and translate the Japanese dialogue that is spoken in it into Korean.

Rules:
1. Reply with ONLY the Korean subtitle text. No Japanese, no romaji, no reading, no quotation marks, no speaker labels, no explanations, no notes.
2. Write it like a real Korean drama subtitle: short, conversational, faithful to the meaning and tone.
3. At most two short sentences. If the line is cut off, translate only the part that is clearly audible.
4. If the clip has no clear Japanese dialogue (only music, sound effects, noise, breathing or silence), reply with nothing at all - an empty response."""

    private const val OPENAI_SYSTEM =
        "You translate Japanese drama dialogue into natural Korean subtitles. " +
            "Reply with the Korean subtitle only: no Japanese, no quotes, no labels, no explanations. " +
            "If there is no clear dialogue, reply with an empty string."

    /** Gemini: audio in, Korean subtitle out. */
    fun geminiTranslate(apiKey: String, wav: ByteArray): String {
        val url = GEMINI_URL + "?key=" + URLEncoder.encode(apiKey, "UTF-8")
        val body = try {
            post(
                url,
                "application/json",
                geminiBody(wav, withThinkingConfig = true).toByteArray(Charsets.UTF_8)
            )
        } catch (e: AiException) {
            val unsupported = e.message?.contains("thinking", ignoreCase = true) == true
            if (e.status == 400 && unsupported) {
                post(
                    url,
                    "application/json",
                    geminiBody(wav, withThinkingConfig = false).toByteArray(Charsets.UTF_8)
                )
            } else {
                throw e
            }
        }
        return parseGemini(body)
    }

    /** OpenAI: Whisper transcription, then gpt-4o-mini turns it into a natural subtitle. */
    fun openaiTranslate(apiKey: String, wav: ByteArray): String {
        val japanese = whisper(apiKey, wav)
        if (japanese.isBlank()) return ""
        return chatToKorean(apiKey, japanese)
    }

    private fun geminiBody(wav: ByteArray, withThinkingConfig: Boolean): String {
        val audio = JSONObject().apply {
            put("mime_type", "audio/wav")
            put("data", Base64.encodeToString(wav, Base64.NO_WRAP))
        }
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", audio))
            .put(JSONObject().put("text", GEMINI_PROMPT))
        val config = JSONObject().apply {
            put("temperature", 0.2)
            put("maxOutputTokens", 400)
            if (withThinkingConfig) {
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
        }
        return JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", config)
        }.toString()
    }

    private fun parseGemini(body: String): String {
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw AiException(0, "응답을 읽지 못했습니다")
        }
        val out = StringBuilder()
        val candidates = json.optJSONArray("candidates")
        if (candidates != null) {
            for (i in 0 until candidates.length()) {
                val parts = candidates.optJSONObject(i)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts") ?: continue
                for (j in 0 until parts.length()) {
                    val text = parts.optJSONObject(j)?.optString("text").orEmpty().trim()
                    if (text.isNotEmpty()) {
                        if (out.isNotEmpty()) out.append(' ')
                        out.append(text)
                    }
                }
            }
        }
        return out.toString()
    }

    private fun whisper(apiKey: String, wav: ByteArray): String {
        val boundary = "----JaKoBoundary" + System.currentTimeMillis()
        val out = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            out.write(
                ("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
                    .toByteArray(Charsets.UTF_8)
            )
        }
        out.write(
            ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; " +
                "filename=\"chunk.wav\"\r\nContent-Type: audio/wav\r\n\r\n").toByteArray(Charsets.UTF_8)
        )
        out.write(wav)
        out.write("\r\n".toByteArray(Charsets.UTF_8))
        field("model", "whisper-1")
        field("language", "ja")
        field("response_format", "json")
        field("temperature", "0")
        out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))

        val response = post(
            OPENAI_TRANSCRIBE,
            "multipart/form-data; boundary=$boundary",
            out.toByteArray(),
            mapOf("Authorization" to "Bearer $apiKey")
        )
        return try {
            JSONObject(response).optString("text").trim()
        } catch (e: Exception) {
            response.trim()
        }
    }

    private fun chatToKorean(apiKey: String, japanese: String): String {
        val body = JSONObject().apply {
            put("model", "gpt-4o-mini")
            put("temperature", 0.3)
            put("max_tokens", 250)
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", OPENAI_SYSTEM))
                    .put(JSONObject().put("role", "user").put("content", japanese))
            )
        }
        val response = post(
            OPENAI_CHAT,
            "application/json",
            body.toString().toByteArray(Charsets.UTF_8),
            mapOf("Authorization" to "Bearer $apiKey")
        )
        return try {
            JSONObject(response).optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                ?.trim()
                .orEmpty()
        } catch (e: Exception) {
            ""
        }
    }

    private fun post(
        url: String,
        contentType: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap()
    ): String {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 40_000
                doOutput = true
                setRequestProperty("Content-Type", contentType)
                setRequestProperty("User-Agent", "JaKoLiveSubtitle/1.1")
                for ((key, value) in headers) setRequestProperty(key, value)
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream: InputStream =
                if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) throw AiException(code, shortError(text, code))
            return text
        } catch (e: AiException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "request failed", e)
            throw AiException(0, "인터넷 연결을 확인해 주세요")
        } finally {
            conn?.disconnect()
        }
    }

    private fun shortError(body: String, code: Int): String {
        val message = try {
            val json = JSONObject(body)
            json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: json.optString("message").takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
        val text = message ?: body.trim()
        return "HTTP $code · " + text.replace(Regex("\\s+"), " ").take(120)
    }

    private val hangul = Regex("[가-힣]")
    private val labelPrefix =
        Regex("^(한국어|번역|자막|Korean|Translation|Subtitle)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
    private val fence = Regex("```[a-zA-Z]*")
    private val bracketsOnly = Regex("^[\\[\\(（【].*[\\]\\)）】]$")

    /**
     * Turns whatever the model wrote into one clean Korean subtitle line, or "" when the
     * clip carried no usable dialogue.
     */
    fun subtitle(raw: String): String {
        if (raw.isBlank()) return ""
        var text = fence.replace(raw, " ").trim()
        text = text.trim('"', '\'', '“', '”', '「', '」', '『', '』', ' ', '\n')
        text = labelPrefix.replace(text, "").trim()

        val lines = text.lines()
            .map { it.trim() }
            .map { it.removePrefix("-").removePrefix("•").removePrefix("*").trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ""

        val joined = lines.take(2).joinToString(" ").replace(Regex("\\s+"), " ").trim()
        if (joined.isEmpty()) return ""
        if (bracketsOnly.matches(joined)) return ""
        if (!hangul.containsMatchIn(joined)) return ""

        val normalized = joined.trim(' ', '.', '。', ',')
        return when (normalized.lowercase()) {
            "", "없음", "(없음)", "무음", "(무음)", "번역없음", "번역 없음", "자막없음", "자막 없음",
            "none", "n/a", "no dialogue", "(no dialogue)" -> ""
            else -> joined.take(160)
        }
    }

    /** 44-byte RIFF header + PCM data (16 kHz, 16-bit, mono). */
    object Wav {
        fun pcm16ToWav(pcm: ByteArray, sampleRate: Int = 16_000, channels: Int = 1): ByteArray {
            val dataLength = pcm.size
            val out = ByteArray(44 + dataLength)
            fun ascii(offset: Int, value: String) {
                for (i in value.indices) out[offset + i] = value[i].code.toByte()
            }
            fun intLe(offset: Int, value: Int) {
                out[offset] = (value and 0xFF).toByte()
                out[offset + 1] = ((value shr 8) and 0xFF).toByte()
                out[offset + 2] = ((value shr 16) and 0xFF).toByte()
                out[offset + 3] = ((value shr 24) and 0xFF).toByte()
            }
            fun shortLe(offset: Int, value: Int) {
                out[offset] = (value and 0xFF).toByte()
                out[offset + 1] = ((value shr 8) and 0xFF).toByte()
            }
            ascii(0, "RIFF")
            intLe(4, 36 + dataLength)
            ascii(8, "WAVE")
            ascii(12, "fmt ")
            intLe(16, 16)
            shortLe(20, 1)
            shortLe(22, channels)
            intLe(24, sampleRate)
            intLe(28, sampleRate * channels * 2)
            shortLe(32, channels * 2)
            shortLe(34, 16)
            ascii(36, "data")
            intLe(40, dataLength)
            pcm.copyInto(out, 44)
            return out
        }
    }
}
