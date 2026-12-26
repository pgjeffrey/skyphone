package com.skyphone.overlay.remote

import android.annotation.SuppressLint
import com.skyphone.overlay.OverlayLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Accepts exactly one server certificate: the one named in the pairing code. */
@SuppressLint("CustomX509TrustManager")
internal class PinnedTrust(private val pin: String) : X509TrustManager {
    fun matches(cert: X509Certificate?) = cert != null &&
        MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(cert.encoded), pin.decodeHex())

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (!matches(chain?.firstOrNull())) throw CertificateException("Server certificate does not match the pairing code")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Not a server")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun String.decodeHex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

enum class LinkState { CONNECTING, ONLINE, REFUSED }

/** The phone's outgoing connection to the backend. Reconnects by itself until [close]. */
class BackendLink(
    private val pairing: Pairing,
    private val scope: CoroutineScope,
    private val hello: () -> JSONObject,
    private val onMessage: (JSONObject) -> Unit,
    client: OkHttpClient = client(pairing),
    private val firstRetryMs: Long = 1_000,
) {
    private sealed interface Event {
        data class Opened(val socket: WebSocket) : Event
        data class Text(val socket: WebSocket, val json: JSONObject) : Event
        data class Lost(val socket: WebSocket, val code: Int?) : Event
    }

    private val http = client
    val state = MutableStateFlow(LinkState.CONNECTING)
    private var closing = false
    private val answers = HashMap<String, CompletableDeferred<JSONObject>>()
    private var live: WebSocket? = null
    private var job: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        job = scope.launch {
            var wait = firstRetryMs
            while (true) {
                val events = Channel<Event>(Channel.UNLIMITED)
                val socket = http.newWebSocket(
                    Request.Builder().url(pairing.url).header("Authorization", "Bearer ${pairing.token}").build(),
                    Listener(events))
                var refused = false
                try {
                    for (event in events) when (event) {
                        is Event.Opened -> {
                            live = socket
                            wait = firstRetryMs
                            socket.send(hello().put("type", "hello").toString())
                            state.value = LinkState.ONLINE
                        }
                        is Event.Text -> if (event.json.optString("type") == "answer") {
                            answers.remove(event.json.optString("ref"))?.complete(event.json)
                        } else onMessage(event.json)
                        is Event.Lost -> {
                            refused = event.code == 401
                            break
                        }
                    }
                } finally {
                    live = null
                    // A graceful close still delivers what was queued, such as the result of the last task.
                    if (closing) socket.close(1000, null) else socket.cancel()
                    answers.values.forEach { it.completeExceptionally(ModelLost("backend connection lost")) }
                    answers.clear()
                }
                state.value = if (refused) LinkState.REFUSED else LinkState.CONNECTING
                withTimeoutOrNull(if (refused) 60_000 else wait) { wake.receive() }
                wait = (wait * 2).coerceAtMost(30_000)
            }
        }
    }

    /** The network came back: do not sit out the rest of the delay. */
    fun retryNow() {
        wake.trySend(Unit)
    }

    /** The phone moved to another network, so the old connection is dead even if it does not know it yet. */
    fun reconnect() {
        live?.cancel()
        retryNow()
    }

    fun send(message: JSONObject): Boolean = live?.send(message.toString()) == true

    /** The backend holds the model key, so it exchanges the WebRTC offer for an answer. */
    suspend fun handshake(taskId: String, sdp: String): String {
        withTimeoutOrNull(30_000) { state.first { it == LinkState.ONLINE } } ?: throw ModelLost("backend offline")
        val ref = UUID.randomUUID().toString()
        val answer = CompletableDeferred<JSONObject>()
        answers[ref] = answer
        try {
            if (!send(JSONObject().put("type", "offer").put("id", taskId).put("ref", ref).put("sdp", sdp))) {
                throw ModelLost("backend offline")
            }
            val json = withTimeoutOrNull(30_000) { answer.await() } ?: throw ModelLost("no handshake answer")
            json.optString("error").takeIf { it.isNotEmpty() }?.let { throw ModelLost(it.take(200)) }
            return json.getString("sdp")
        } finally {
            answers.remove(ref)
        }
    }

    fun close() {
        closing = true
        job?.cancel()
    }

    private class Listener(private val events: Channel<Event>) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            events.trySend(Event.Opened(webSocket))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            runCatching { JSONObject(text) }.onSuccess { events.trySend(Event.Text(webSocket, it)) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            events.trySend(Event.Lost(webSocket, null))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            OverlayLog.w("Backend link lost: ${t.javaClass.simpleName} ${response?.code ?: ""}")
            events.trySend(Event.Lost(webSocket, response?.code))
        }
    }

    companion object {
        fun client(pairing: Pairing): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false)
            pairing.pin?.let { pin ->
                val trust = PinnedTrust(pin)
                val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
                builder.sslSocketFactory(tls.socketFactory, trust)
                // The certificate itself is pinned, so the name in it adds nothing. The pin is still checked here.
                builder.hostnameVerifier { _, session ->
                    trust.matches(runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull())
                }
            }
            return builder.build()
        }
    }
}
