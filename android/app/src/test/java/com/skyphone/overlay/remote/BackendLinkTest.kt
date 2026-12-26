package com.skyphone.overlay.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher

class BackendLinkTest {
    private val server = MockWebServer()
    private val thread = Executors.newSingleThreadExecutor()
    private val main = thread.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val atServer = Channel<JSONObject>(Channel.UNLIMITED)
    private val atPhone = Channel<JSONObject>(Channel.UNLIMITED)

    @After
    fun stop() {
        scope.cancel()
        runCatching { server.shutdown() }
        thread.shutdown()
    }

    private fun accept(onText: (WebSocket, JSONObject) -> Unit = { _, _ -> }) = MockResponse().withWebSocketUpgrade(
        object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = JSONObject(text)
                atServer.trySend(json)
                onText(webSocket, json)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
        })

    private fun link(): BackendLink {
        val pairing = Pairing("ws://${server.hostName}:${server.port}/v1/phone", "t".repeat(43), null)
        return BackendLink(pairing, scope, { JSONObject().put("device", "test") }, { atPhone.trySend(it) }, firstRetryMs = 20)
    }

    @Test
    fun saysHelloAgainAfterTheConnectionDrops() = runBlocking {
        server.enqueue(accept { socket, _ -> socket.close(1001, null) })
        server.enqueue(MockResponse().setResponseCode(502))
        server.enqueue(accept { socket, _ -> socket.send("""{"type":"task","id":"1"}""") })
        val link = link()
        withContext(main) { link.start() }
        withTimeout(10_000) {
            repeat(2) { assertEquals("hello", atServer.receive().getString("type")) }
            assertEquals("task", atPhone.receive().getString("type"))
            assertEquals(LinkState.ONLINE, link.state.value)
        }
        assertEquals("Bearer " + "t".repeat(43), server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun matchesHandshakeAnswersAndReportsRefusals() = runBlocking {
        server.enqueue(accept { socket, json ->
            if (json.getString("type") == "offer") {
                val answer = JSONObject().put("type", "answer").put("ref", json.getString("ref"))
                if (json.getString("sdp") == "good") answer.put("sdp", "v=0") else answer.put("error", "no such task")
                socket.send(JSONObject().put("type", "answer").put("ref", "someone else").put("sdp", "wrong").toString())
                socket.send(answer.toString())
            }
        })
        val link = link()
        withTimeout(10_000) {
            withContext(main) {
                link.start()
                assertEquals("v=0", link.handshake("1", "good"))
                val error = runCatching { link.handshake("1", "bad") }.exceptionOrNull()
                assertTrue(error is ModelLost && error.message == "no such task")
            }
        }
    }

    @Test
    fun aWrongTokenIsReportedAsRefused() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val link = link()
        withContext(main) { link.start() }
        withTimeout(10_000) { link.state.first { it == LinkState.REFUSED } }
        Unit
    }

    @Test
    fun closingStillDeliversTheLastResult() = runBlocking {
        server.enqueue(accept())
        val link = link()
        withTimeout(10_000) {
            withContext(main) { link.start() }
            assertEquals("hello", atServer.receive().getString("type"))
            withContext(main) {
                link.send(JSONObject().put("type", "done"))
                link.close()
            }
            assertEquals("done", atServer.receive().getString("type"))
        }
    }
}
