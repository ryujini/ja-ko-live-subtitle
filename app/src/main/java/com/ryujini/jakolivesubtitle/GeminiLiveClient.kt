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
