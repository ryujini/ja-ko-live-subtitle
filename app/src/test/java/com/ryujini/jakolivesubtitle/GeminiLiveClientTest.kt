package com.ryujini.jakolivesubtitle

import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * v1.3.3: the Live API answers in **binary** WebSocket frames.
 *
 * v1.3.2 only implemented `onMessage(webSocket, text)`, so `setupComplete`, the transcripts and
 * every error were dropped and the app always ended on "연결 시간 초과". These tests run a real
 * WebSocket server in the JVM and push exactly the frames the real service sends, so the bug
 * cannot come back unnoticed.
 */
class GeminiLiveClientTest {

    /** UTF-8 JSON as the binary WebSocket frame the Live API actually uses. */
    private fun binary(json: String): ByteString = json.encodeUtf8()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        try {
            server.shutdown()
        } catch (e: Exception) {
            // already shut down by the test
        }
    }

    /** Everything the app's [GeminiLiveClient.Listener] was told, plus latches to wait on. */
    private class Recorder : GeminiLiveClient.Listener {
        val ready = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val events = CopyOnWriteArrayList<GeminiLiveProtocol.Event>()

        @Volatile
        var failure: String? = null

        @Volatile
        var closeReason: String? = null

        override fun onReady() {
            ready.countDown()
        }

        override fun onEvent(event: GeminiLiveProtocol.Event) {
            events.add(event)
        }

        override fun onClosed(reason: String) {
            closeReason = reason
            closed.countDown()
        }

        override fun onFailure(message: String) {
            failure = message
            ready.countDown()
            closed.countDown()
        }

        /** Waits for the listener to have seen an event the filter accepts. */
        fun awaitEvent(timeoutMs: Long = 5_000, filter: (GeminiLiveProtocol.Event) -> Boolean): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (events.any(filter)) return true
                Thread.sleep(20)
            }
            return false
        }

        fun firstOrNull(filter: (GeminiLiveProtocol.Event) -> Boolean): GeminiLiveProtocol.Event? =
            events.firstOrNull(filter)
    }

    private fun client(recorder: Recorder, key: String = "test-key"): GeminiLiveClient =
        GeminiLiveClient(
            key,
            GeminiLiveProtocol.Profile.TRANSCRIBE,
            recorder,
            endpoint = "ws://${server.hostName}:${server.port}/ws"
        )

    @Test
    fun `setupComplete in a binary frame makes the session ready`() {
        var setupSent: String? = null
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    setupSent = text
                    // Exactly what the service does: UTF-8 JSON inside a BINARY frame.
                    webSocket.send(binary("""{"setupComplete":{}}"""))
                }
            })
        )

        val recorder = Recorder()
        val client = client(recorder)
        client.connect()

        assertTrue(
            "setupComplete is a binary frame — without onMessage(bytes) it is never seen",
            recorder.ready.await(5, TimeUnit.SECONDS)
        )
        assertNull("the session must not fail", recorder.failure)
        assertTrue(client.isReady)

        // The client's own setup message still names the streaming transcription model.
        assertTrue(setupSent != null)
        assertTrue(setupSent!!.contains("models/gemini-3.5-transcribe-live"))
        assertTrue(setupSent!!.contains("VERBATIM"))
    }

    @Test
    fun `binary server content frames reach the listener as events`() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send(binary("""{"setupComplete":{}}"""))
                    webSocket.send(
                        binary(
                            """{"serverContent":{"interimInputTranscription":{"text":"いや、そんな"}}}"""
                        )
                    )
                    webSocket.send(
                        binary(
                            """{"serverContent":{"inputTranscription":{"text":"いや、そんなはずはない。"}}}"""
                        )
                    )
                    webSocket.send(
                        binary("""{"serverContent":{"generationComplete":true}}""")
                    )
                }
            })
        )

        val recorder = Recorder()
        client(recorder).connect()

        assertTrue("interim transcript from a binary frame", recorder.awaitEvent { e ->
            e is GeminiLiveProtocol.Event.InterimTranscript && e.text == "いや、そんな"
        })
        assertTrue("final transcript from a binary frame", recorder.awaitEvent { e ->
            e is GeminiLiveProtocol.Event.Transcript && e.text == "いや、そんなはずはない。"
        })
        assertTrue("generationComplete closes the turn", recorder.awaitEvent { e ->
            e is GeminiLiveProtocol.Event.TurnComplete
        })
    }

    @Test
    fun `text frames are still understood`() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send("""{"setupComplete":{}}""")
                }
            })
        )

        val recorder = Recorder()
        val client = client(recorder)
        client.connect()

        assertTrue(recorder.ready.await(5, TimeUnit.SECONDS))
        assertTrue(client.isReady)
    }

    @Test
    fun `audio and turn markers are refused before the session is ready`() {
        val recorder = Recorder()
        val client = client(recorder)

        assertFalse(client.sendAudio(ByteArray(1024)))
        assertFalse(client.startTurn())
        assertFalse(client.endTurn())
    }

    @Test
    fun `a rejected handshake is reported with its http status`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"bad key"}"""))

        val recorder = Recorder()
        client(recorder, key = "rejected").connect()

        assertTrue(recorder.closed.await(5, TimeUnit.SECONDS))
        val failure = recorder.failure
        assertTrue("failure must name the status, was: $failure", failure != null && failure.contains("401"))
    }

    @Test
    fun `a server error frame carries the code and message`() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send(
                        binary(
                            """{"error":{"code":1007,"message":"Request contains an invalid argument."}}"""
                        )
                    )
                }
            })
        )

        val recorder = Recorder()
        client(recorder).connect()

        assertTrue(recorder.awaitEvent { e ->
            e is GeminiLiveProtocol.Event.Failure && e.code == 1007
        })
        val failure = recorder.firstOrNull { it is GeminiLiveProtocol.Event.Failure }
        assertEquals(
            "Request contains an invalid argument.",
            (failure as GeminiLiveProtocol.Event.Failure).message
        )
    }
}
