package com.ryujini.jakolivesubtitle

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit

/**
 * One Gemini Live API session over OkHttp's WebSocket.
 *
 * The client only moves bytes and JSON: it connects, sends the `setup` message, then forwards
 * `realtimeInput` messages put together by [GeminiLiveProtocol] and hands every server event to
 * [Listener]. Deciding what is speech, when a turn starts/ends and how the text becomes a
 * subtitle stays in [CaptionEngine].
 */
class GeminiLiveClient(
    private val apiKey: String,
    private val profile: GeminiLiveProtocol.Profile,
    private val listener: Listener,
    /** Only the unit tests point this somewhere other than the real Live API. */
    private val endpoint: String = GeminiLiveProtocol.endpoint(apiKey)
) {

    interface Listener {
        /** `setupComplete` arrived: audio may be sent now. */
        fun onReady()

        /** Any other server message, already parsed. */
        fun onEvent(event: GeminiLiveProtocol.Event)

        /** The socket closed (server side or by us). */
        fun onClosed(reason: String)

        /** The socket failed; the session is dead until the caller reconnects. */
        fun onFailure(message: String)
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // A live session is idle between lines, so a read timeout would kill it.
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var socket: WebSocket? = null

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var isClosed: Boolean = false
        private set

    fun connect() {
        if (socket != null) return
        val request = Request.Builder()
            .url(endpoint)
            .header("User-Agent", "JaKoLiveSubtitle/1.3")
            .build()
        socket = http.newWebSocket(request, SocketListener())
    }

    /** True when the chunk was handed to a ready socket. */
    fun sendAudio(pcm: ByteArray): Boolean {
        if (!isReady || pcm.isEmpty()) return false
        return socket?.send(GeminiLiveProtocol.audioMessage(pcm)) == true
    }

    fun startTurn(): Boolean {
        if (!isReady) return false
        return socket?.send(GeminiLiveProtocol.activityStartMessage()) == true
    }

    fun endTurn(): Boolean {
        if (!isReady) return false
        return socket?.send(GeminiLiveProtocol.activityEndMessage()) == true
    }

    /** Closes the socket; the OkHttp client itself is discarded with the session. */
    fun close() {
        isReady = false
        isClosed = true
        val ws = socket
        socket = null
        try {
            ws?.close(1000, "bye")
        } catch (e: Exception) {
            Log.w(TAG, "socket close", e)
        }
    }

    private inner class SocketListener : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            Log.i(TAG, "live socket open (${profile.model})")
            webSocket.send(GeminiLiveProtocol.setupMessage(profile))
        }

        /** Some servers send control messages as text frames; both paths must be handled. */
        override fun onMessage(webSocket: WebSocket, text: String) {
            dispatch(text)
        }

        /**
         * v1.3.3: **the Live API sends every server message as a binary frame**.
         *
         * `setupComplete`, `serverContent`, errors — all of them arrive as UTF-8 JSON inside a
         * WebSocket *binary* message, so the text overload above never fires. Without this
         * override the session saw no answer at all and died on the setup timeout.
         */
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            dispatch(bytes.utf8())
        }

        private fun dispatch(message: String) {
            for (event in GeminiLiveProtocol.parse(message)) {
                if (event is GeminiLiveProtocol.Event.SetupComplete) {
                    isReady = true
                    listener.onReady()
                }
                listener.onEvent(event)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            isReady = false
            isClosed = true
            webSocket.close(1000, null)
            listener.onClosed("socket closing ($code) ${reason.take(80)}".trim())
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            isReady = false
            isClosed = true
            listener.onClosed("socket closed ($code) ${reason.take(80)}".trim())
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            isReady = false
            isClosed = true
            val detail = response?.let { "HTTP ${it.code} ${it.message}" }
                ?: (t.message ?: t.javaClass.simpleName)
            Log.w(TAG, "live socket failed: $detail", t)
            listener.onFailure(detail)
        }
    }

    companion object {
        private const val TAG = "GeminiLiveClient"
    }
}

/**
 * v1.3.5 「완성 문장만 보기」 모드의 문장 조립기.
 *
 * Live API 는 아직 말하는 중인 문장을 조각조각(`interimInputTranscription` / `modelTurn` 일부) 보내고,
 * 같은 문장을 처음부터 다시 보내기도 합니다. 그 조각을 그대로 화면에 덮어쓰면 글자가 계속 바뀌어
 * 읽기 어렵습니다. 이 클래스는 조각을 **내부 버퍼에만 모아 두었다가**, 문장이 끝났다고 판단되는
 * 순간(문장 종결 부호 `.` `?` `!` `。` `！` `？`)이나 발화(turn)가 끝났을 때 완성된 문장 하나를
 * 돌려줍니다. 화면에는 이 완성 문장만 한 줄씩 추가됩니다.
 *
 * - 조각은 누적형("今日は" -> "今日はいい天気")과 증분형("今日は" + "いい天気") 둘 다 받습니다.
 * - 이미 돌려보낸 문장은 [committed] 에 적어 두고, 다음 조각이 그 문장을 앞부분에 다시 담고 오면
 *   잘라 냅니다. 같은 문장이 두 번 번역되는 일이 없습니다.
 * - 서버가 마침표를 문장 중간에 다시 보내는 경우(소수점 `3.5`, 약어 `Mr.`)는 문장 끝으로 보지 않습니다.
 * - 순수 Kotlin 이라 JVM 단위 테스트로 검증합니다.
 */
class CompleteSentenceBuffer(
    /** 이 길이를 넘도록 종결 부호가 없으면, 모아 둔 것을 한 문장으로 내보냅니다(유실 방지). */
    private val maxChars: Int = 600,
    /** 한 글자짜리 조각("。")은 문장으로 내보내지 않습니다. */
    private val minSentenceChars: Int = 2
) {

    /** 아직 문장이 끝나지 않아 모아 둔 원문. */
    private val pending = StringBuilder()

    /** 이번 발화에서 이미 내보낸 문장들(서버가 앞부분을 다시 보낼 때 잘라 내는 기준). */
    private val committed = StringBuilder()

    private var lastCommitted = ""

    /** 새 발화(turn) 시작: 모아 둔 것과 기록을 모두 비웁니다. */
    @Synchronized
    fun startTurn() {
        pending.setLength(0)
        committed.setLength(0)
        lastCommitted = ""
    }

    /** 아직 완성되지 않아 버퍼에 남아 있는 원문. */
    @Synchronized
    fun pendingText(): String = pending.toString()

    /**
     * 중간/확정 조각 하나를 넣고, 이 조각으로 **문장이 완성된 것들**을 돌려줍니다.
     * 아직 문장이 끝나지 않았으면 빈 목록입니다.
     */
    @Synchronized
    fun accept(piece: String): List<String> {
        val text = piece.trim()
        if (text.isEmpty()) return emptyList()
        val fresh = stripAlreadyCommitted(text)
        if (fresh.isEmpty()) return emptyList()
        merge(fresh)
        return drainComplete()
    }

    /**
     * 발화가 끝났을 때(확정 자막 / `turnComplete`): 남아 있는 글자는 더 기다리지 않고 한 문장으로
     * 내보냅니다. 종결 부호가 없는 일본어 회화도 이때 한 줄로 떨어집니다.
     */
    @Synchronized
    fun flush(): List<String> {
        val text = trimSentence(pending.toString())
        pending.setLength(0)
        if (text.length < minSentenceChars) return emptyList()
        rememberCommitted(text)
        return listOf(text)
    }

    // ------------------------------------------------------------------ internals

    /** 버퍼 안에서 문장이 끝난 곳을 차례로 잘라 내보냅니다. */
    private fun drainComplete(): List<String> {
        val out = ArrayList<String>(2)
        while (true) {
            val text = pending.toString()
            val end = sentenceEnd(text) ?: break
            val sentence = trimSentence(text.substring(0, end))
            pending.delete(0, end)
            trimLeading(pending)
            if (sentence.length < minSentenceChars) continue
            rememberCommitted(sentence)
            out.add(sentence)
        }
        // 종결 부호 없이 너무 길게 쌓이면(긴 독백·자막 없는 노래) 유실되지 않도록 끊어 냅니다.
        if (pending.length > maxChars) {
            val text = trimSentence(pending.toString())
            pending.setLength(0)
            if (text.length >= minSentenceChars) {
                rememberCommitted(text)
                out.add(text)
            }
        }
        return out
    }

    /**
     * 아직 문장이 끝나지 않은 조각을 버퍼에 합칩니다. 누적형과 증분형 둘 다 같은 문장이 되도록
     * [PartialSubtitleGate] 와 같은 규칙을 씁니다.
     */
    private fun merge(piece: String) {
        val current = pending.toString()
        when {
            current.isEmpty() -> pending.append(piece)
            piece == current -> Unit
            // 누적형: 새 조각이 지금까지의 문장을 앞부분에 담고 있습니다.
            piece.startsWith(current) -> {
                pending.setLength(0)
                pending.append(piece)
            }
            // 같은 꼬리를 다시 보낸 경우: 새 내용이 없습니다.
            current.endsWith(piece) || current.contains(piece) -> Unit
            else -> pending.append(' ').append(piece)
        }
    }

    /**
     * 서버가 앞부분을 다시 담아 보낸 경우, 이미 내보낸 문장을 잘라 냅니다.
     * 띄어쓰기 차이는 무시하고 비교합니다.
     */
    private fun stripAlreadyCommitted(text: String): String {
        val seen = committed.toString().trim()
        if (seen.isEmpty()) return text

        val at = text.indexOf(seen)
        if (at == 0) return text.substring(seen.length).trimStart()

        val cut = indexAfterNormalisedPrefix(text, normalise(seen))
        if (cut > 0) return text.substring(cut).trimStart()
        return text
    }

    /** `prefix`(공백 제거본)와 같은 글자 수를 원문에서 소비한 위치를 돌려줍니다. 없으면 -1. */
    private fun indexAfterNormalisedPrefix(text: String, prefix: String): Int {
        if (prefix.isEmpty()) return -1
        var matched = 0
        var i = 0
        while (i < text.length && matched < prefix.length) {
            val c = text[i]
            if (c.isWhitespace()) {
                i++
                continue
            }
            if (!c.equals(prefix[matched], ignoreCase = true)) return -1
            matched++
            i++
        }
        return if (matched == prefix.length) i else -1
    }

    private fun normalise(text: String): String =
        text.filterNot { it.isWhitespace() }.lowercase()

    private fun rememberCommitted(sentence: String) {
        if (sentence.isBlank()) return
        lastCommitted = sentence
        if (committed.isNotEmpty()) committed.append(' ')
        committed.append(sentence)
    }

    private fun trimSentence(text: String): String {
        var value = text.trim()
        value = value.trimStart('、', ',', '.', '…')
        return value.trim()
    }

    private fun trimLeading(builder: StringBuilder) {
        var i = 0
        while (i < builder.length && (builder[i].isWhitespace() || builder[i] == '、' || builder[i] == ',')) i++
        if (i > 0) builder.delete(0, i)
    }

    /**
     * `text` 안에서 첫 문장이 끝나는 위치(그 글자 **다음** 인덱스)를 찾습니다. 없으면 null.
     *
     * 마침표는 다음 글자가 공백이거나 글 끝일 때만 문장 끝으로 봅니다(`3.5`, `U.S.` 보호).
     * 약어(`Mr.` `Dr.`) 뒤의 마침표도 문장 끝이 아닙니다.
     */
    private fun sentenceEnd(text: String): Int? {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\n' -> return i
                c == '。' || c == '！' || c == '？' || c == '!' || c == '?' -> return i + 1
                c == '.' || c == '…' -> {
                    // "..." 이나 "……" 는 한 묶음으로 봅니다.
                    var j = i
                    while (j < text.length && (text[j] == '.' || text[j] == '…')) j++
                    val next = text.getOrNull(j)
                    val before = text.getOrNull(i - 1)
                    // 글 끝: 숫자 뒤(3.)나 약어(Mr.)는 문장 끝이 아닙니다.
                    val boundary = if (next == null) {
                        before?.isDigit() != true && !isAbbreviation(text, i)
                    } else {
                        next.isWhitespace() && !isAbbreviation(text, i)
                    }
                    if (boundary) return j
                    i = j
                    continue
                }
            }
            i++
        }
        return null
    }

    /** 마침표 바로 앞 단어가 흔한 약어인지. */
    private fun isAbbreviation(text: String, dotIndex: Int): Boolean {
        var start = dotIndex - 1
        while (start >= 0 && text[start].isLetter()) start--
        val word = text.substring(start + 1, dotIndex).lowercase()
        return word.isNotEmpty() && word in ABBREVIATIONS
    }

    private companion object {
        val ABBREVIATIONS = setOf(
            "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "no", "co", "inc", "ltd"
        )
    }
}
