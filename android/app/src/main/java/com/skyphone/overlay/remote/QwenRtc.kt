package com.skyphone.overlay.remote

import android.content.Context
import android.media.MediaRecorder
import android.os.SystemClock
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.webrtc.SkydiveRtcClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The WebRTC side of remote tasks. Tracks live as long as the service; each model session gets its own peer. */
class QwenRtc(context: Context) {
    private val egl = EglBase.create()

    // The service refuses video until it has received some audio, and this library can only make audio from the
    // recorder. It is muted before it ever starts (the samples are zeroed) and stops after about a second.
    private val audio: JavaAudioDeviceModule = JavaAudioDeviceModule.builder(context.applicationContext)
        .setAudioSource(MediaRecorder.AudioSource.MIC)
        .setUseHardwareAcousticEchoCanceler(false)
        .setUseHardwareNoiseSuppressor(false)
        .createAudioDeviceModule()
        .apply {
            setMicrophoneMute(true)
            setSpeakerMute(true)
        }
    private val factory: PeerConnectionFactory
    val helper: SurfaceTextureHelper
    private val videoSource: org.webrtc.VideoSource
    private val videoTrack: org.webrtc.VideoTrack
    private val audioSource: org.webrtc.AudioSource
    private val audioTrack: org.webrtc.AudioTrack
    val observer: CapturerObserver get() = videoSource.capturerObserver

    init {
        SkydiveRtcClient.initialize(context)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .setAudioDeviceModule(audio)
            .createPeerConnectionFactory()
        helper = SurfaceTextureHelper.create("SkyRemoteCapture", egl.eglBaseContext)
        videoSource = factory.createVideoSource(true)
        videoTrack = factory.createVideoTrack("screen", videoSource)
        audioSource = factory.createAudioSource(MediaConstraints())
        audioTrack = factory.createAudioTrack("silence", audioSource)
    }

    /** Call on the main thread, like [ModelSession.close]. [setStreaming] opens and closes the video tap. */
    suspend fun connect(scope: CoroutineScope, setStreaming: (Boolean) -> Unit, handshake: suspend (String) -> String): ModelSession {
        val session = Session(scope, setStreaming)
        try {
            session.open(handshake)
            return session
        } catch (e: ModelLost) {
            val details = session.diagnose()
            session.close()
            throw ModelLost(e.message + details)
        } catch (e: Throwable) {
            session.close()
            throw e
        }
    }

    fun dispose() {
        videoTrack.dispose()
        audioTrack.dispose()
        videoSource.dispose()
        audioSource.dispose()
        helper.dispose()
        factory.dispose()
        audio.release()
        egl.release()
    }

    private inner class Session(
        private val scope: CoroutineScope,
        private val setStreaming: (Boolean) -> Unit,
    ) : ModelSession {
        private val events = Channel<JSONObject>(Channel.UNLIMITED)
        private val gathered = CompletableDeferred<Unit>()
        private val connected = CompletableDeferred<Unit>()
        private val channels = ArrayList<DataChannel>()
        private var pc: PeerConnection? = null
        private var silence: Job? = null
        @Volatile private var eventChannel: DataChannel? = null
        @Volatile private var closed = false
        private val opened = SystemClock.elapsedRealtime()
        private val trail = ArrayDeque<String>()
        private var server = "?"

        private fun mark(what: String) = synchronized(trail) {
            trail += "%.1f %s".format(java.util.Locale.ROOT, (SystemClock.elapsedRealtime() - opened) / 1000f, what)
            while (trail.size > 12) trail.removeFirst()
        }

        private suspend fun stats(): List<RTCStats> {
            val peer = pc ?: return emptyList()
            if (closed) return emptyList()
            val result = CompletableDeferred<List<RTCStats>>()
            peer.getStats { result.complete(it.statsMap.values.toList()) }
            return withTimeoutOrNull(2_000) { result.await() }.orEmpty()
        }

        private fun List<RTCStats>.of(type: String, kind: String? = null) =
            filter { it.type == type && (kind == null || it.members["kind"] == kind) }

        override suspend fun diagnose(): String {
            val all = stats()
            fun RTCStats.pick(vararg names: String) = names.joinToString(" ") { "$it=${members[it]}" }
            val parts = listOf("server=$server") +
                all.of("outbound-rtp", "video").map { "video " + it.pick("encoderImplementation", "frameWidth", "frameHeight",
                    "framesEncoded", "keyFramesEncoded", "framesSent", "bytesSent", "nackCount", "pliCount", "firCount") } +
                all.of("remote-inbound-rtp").map { it.pick("kind", "packetsLost", "roundTripTime") } +
                all.of("outbound-rtp", "audio").map { "audio " + it.pick("packetsSent") } +
                all.of("candidate-pair").filter { it.members["nominated"] == true }
                    .map { it.pick("currentRoundTripTime", "availableOutgoingBitrate") } +
                ("events " + synchronized(trail) { trail.joinToString(", ") })
            return parts.joinToString("; ", " [", "]").also { OverlayLog.w("Model session:$it") }
        }

        suspend fun open(handshake: suspend (String) -> String) {
            val config = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
            val peer = factory.createPeerConnection(config, observer()) ?: throw ModelLost("no peer connection")
            pc = peer
            // The first picture is a full one, and the default start is too slow to deliver it in time.
            peer.setBitrate(300_000, 1_500_000, 2_500_000)
            peer.setAudioPlayout(false)
            peer.setAudioRecording(true)
            peer.addTrack(audioTrack, listOf("phone"))
            val sender = peer.addTrack(videoTrack, listOf("phone"))
            onlyH264(peer)
            channels += peer.createDataChannel("oai-events", DataChannel.Init()).also(::listen)

            peer.setLocalDescription(peer.offer())
            withTimeoutOrNull(5_000) { gathered.await() }
            val answer = handshake(peer.localDescription?.description ?: throw ModelLost("no local description"))
            server = Regex("candidate:\\S+ \\d \\S+ \\d+ (\\S+ \\d+)").find(answer)?.groupValues?.get(1) ?: "?"
            mark("answer")
            peer.setRemoteDescription(SessionDescription(SessionDescription.Type.ANSWER, answer))
            withTimeoutOrNull(15_000) { connected.await() } ?: throw ModelLost("media connection timed out")

            runCatching {
                sender.parameters = sender.parameters.apply {
                    degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    encodings.firstOrNull()?.apply {
                        minBitrateBps = 300_000
                        maxBitrateBps = 2_500_000
                    }
                }
            }
            silence = scope.launch {
                // Recorders take different times to start. Video sent before the first audio is refused.
                withTimeoutOrNull(4_000) {
                    while (stats().of("outbound-rtp", "audio").none { (it.members["packetsSent"] as? Number ?: 0).toLong() >= 10 }) {
                        delay(100)
                    }
                } ?: mark("no audio sent")
                delay(200)
                setStreaming(true)
                mark("video on")
                delay(1_000)
                if (!closed) peer.setAudioRecording(false)
            }
        }

        override fun send(event: JSONObject) {
            val channel = eventChannel ?: throw ModelLost("no event channel")
            if (!channel.send(DataChannel.Buffer(ByteBuffer.wrap(event.toString().toByteArray()), false))) {
                throw ModelLost("event channel closed")
            }
        }

        override suspend fun receive(): JSONObject = try {
            events.receive()
        } catch (e: ClosedReceiveChannelException) {
            throw ModelLost("connection closed")
        }

        override fun close() {
            if (closed) return
            closed = true
            setStreaming(false)
            silence?.cancel()
            events.close()
            channels.forEach { runCatching { it.unregisterObserver() } }
            val peer = pc ?: return
            runCatching { peer.setAudioRecording(false) }
            runCatching { peer.close() }
            channels.forEach { runCatching { it.dispose() } }
            runCatching { peer.dispose() }
        }

        private fun lost() {
            events.close()
            connected.completeExceptionally(ModelLost("media connection failed"))
        }

        // Events come on a channel the server opens. Answer on whichever one it uses.
        private fun listen(channel: DataChannel) = channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) = Unit
            override fun onStateChange() {
                if (channel === eventChannel && channel.state() == DataChannel.State.CLOSED) lost()
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (closed || buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                val event = runCatching { JSONObject(String(bytes)) }.getOrNull() ?: return
                eventChannel = channel
                event.optString("type").let { if (!it.endsWith(".delta")) mark(it.removePrefix("conversation.")) }
                events.trySend(event)
            }
        })

        private fun observer() = object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                OverlayLog.i("Remote model connection: $state")
                mark(state.name)
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> connected.complete(Unit)
                    PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> lost()
                    else -> Unit
                }
            }

            override fun onDataChannel(channel: DataChannel) {
                // Register here, not later on the main thread: the first event follows immediately.
                listen(channel)
                scope.launch { if (closed) channel.dispose() else channels += channel }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceCandidate(candidate: IceCandidate?) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
            override fun onAddStream(stream: MediaStream?) = Unit
            override fun onRemoveStream(stream: MediaStream?) = Unit
            override fun onRenegotiationNeeded() = Unit
        }

        private fun onlyH264(peer: PeerConnection) {
            val h264 = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
                .filter { it.name.equals("H264", ignoreCase = true) }
                .sortedByDescending { it.parameters["profile-level-id"].equals("42e01f", ignoreCase = true) }
            if (h264.isEmpty()) throw ModelLost("this phone has no H.264 encoder")
            for (t in peer.transceivers) if (t.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) {
                t.setCodecPreferences(h264)
                t.direction = RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
            }
        }
    }
}

private abstract class Sdp : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = Unit
    override fun onCreateFailure(error: String?) = Unit
    override fun onSetSuccess() = Unit
    override fun onSetFailure(error: String?) = Unit
}

private suspend fun PeerConnection.offer(): SessionDescription = suspendCancellableCoroutine { done ->
    createOffer(object : Sdp() {
        override fun onCreateSuccess(description: SessionDescription) = done.resume(description)
        override fun onCreateFailure(error: String?) = done.resumeWithException(ModelLost("offer: $error"))
    }, MediaConstraints())
}

private suspend fun PeerConnection.setLocalDescription(description: SessionDescription): Unit =
    suspendCancellableCoroutine { done ->
        setLocalDescription(object : Sdp() {
            override fun onSetSuccess() = done.resume(Unit)
            override fun onSetFailure(error: String?) = done.resumeWithException(ModelLost("local description: $error"))
        }, description)
    }

private suspend fun PeerConnection.setRemoteDescription(description: SessionDescription): Unit =
    suspendCancellableCoroutine { done ->
        setRemoteDescription(object : Sdp() {
            override fun onSetSuccess() = done.resume(Unit)
            override fun onSetFailure(error: String?) = done.resumeWithException(ModelLost("remote description: $error"))
        }, description)
    }
