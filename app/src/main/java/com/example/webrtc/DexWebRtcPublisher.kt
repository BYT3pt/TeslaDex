package com.example.webrtc

import android.content.Context
import android.content.Intent
import com.example.model.IceCandidateCounts
import com.example.model.ResolutionPreset
import com.example.model.SignalingState
import com.example.model.StreamSettings
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

data class WebRtcStatsSnapshot(
    val fps: Int,
    val bitrateMbps: Float,
    val iceRouteLabel: String,
    val activeCodec: String
)

/**
 * Hardware-accelerated Android WebRTC P2P publisher (free public STUN only, zero accounts)
 * using unified MQTT over WebSocket (`wss://broker.emqx.io:8084/mqtt`) signaling.
 *
 * Runs strictly inside `ScreenCaptureService` (`ForegroundService`) so UI transitions
 * (Touchpad mode / screen rotation) never drop the stream or signaling socket.
 */
class DexWebRtcPublisher(
    private val context: Context,
    private val settings: StreamSettings,
    private val displayId: Int,
    private val projectionResultCode: Int,
    private val projectionResultData: Intent,
    private val onStateChanged: (SignalingState, String?, String?) -> Unit,
    private val onIceStateChanged: (String) -> Unit,
    private val onIceCandidatesChanged: (IceCandidateCounts) -> Unit,
    private val onStatsUpdated: (WebRtcStatsSnapshot) -> Unit,
    private val onProjectionStopped: () -> Unit
) : MqttSignalingClient.Listener {

    companion object {
        internal val FREE_STUN_SERVERS: List<String> = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:stun.cloudflare.com:3478"
        )

        private val factoryInitialized = AtomicBoolean(false)
        private const val ICE_DISCONNECT_RESTART_DELAY_MS = 2_500L
        private const val ICE_RESTART_TIMEOUT_MS = 6_000L

        private fun ensureFactoryInitialized(context: Context) {
            if (factoryInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
            }
        }

        internal fun extractCandidateType(sdpCandidate: String): String {
            val tokens = sdpCandidate.trim().split(Regex("\\s+"))
            val typIndex = tokens.indexOf("typ")
            return if (typIndex >= 0 && typIndex + 1 < tokens.size) {
                tokens[typIndex + 1].lowercase()
            } else {
                ""
            }
        }
    }

    private val resolution: ResolutionPreset = settings.resolution
    private val roomPin: String = settings.roomPin.trim().ifBlank { "1234" }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isDisposed = AtomicBoolean(false)

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var screenCapturer: DexScreenCapturer? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null

    private var signalingClient: MqttSignalingClient? = null

    // Single media PeerConnection with strict pendingIceCandidates queue
    private val mediaIceLock = Any()
    @Volatile
    private var mediaPeerConnection: PeerConnection? = null
    @Volatile
    private var activeMediaSessionId: String? = null
    @Volatile
    private var mediaRemoteDescSet: Boolean = false
    private val offerSequence = AtomicInteger(0)
    @Volatile
    private var lastAnsweredOfferSeq: Int = 0
    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private val seenRemoteCandidateKeys = Collections.synchronizedSet(HashSet<String>())

    // Live generated ICE candidate counters for P2P diagnostics
    private val hostCount = AtomicInteger(0)
    private val srflxCount = AtomicInteger(0)

    private var statsJob: Job? = null
    private var iceRecoveryJob: Job? = null
    private var lastBytesSent: Long = 0L
    private var lastStatsTimestampMs: Long = 0L

    fun start() {
        ensureFactoryInitialized(context)

        val egl = EglBase.create()
        eglBase = egl

        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

        val pcFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        factory = pcFactory

        val helper = SurfaceTextureHelper.create("DeXWebRtcCapture", egl.eglBaseContext)
        surfaceTextureHelper = helper

        val source = pcFactory.createVideoSource(/* isScreencast = */ true)
        videoSource = source

        val capturer = DexScreenCapturer(
            mediaProjectionResultCode = projectionResultCode,
            mediaProjectionResultData = projectionResultData,
            targetDisplayId = displayId,
            onProjectionStopped = onProjectionStopped,
            onVisibilityWarning = { warning ->
                if (!isDisposed.get()) {
                    val currentState = if (mediaPeerConnection != null && activeMediaSessionId != null) {
                        SignalingState.CONNECTED
                    } else {
                        SignalingState.WAITING_TESLA
                    }
                    onStateChanged(currentState, null, warning)
                }
            }
        )
        screenCapturer = capturer

        capturer.initialize(helper, context.applicationContext, source.capturerObserver)
        source.adaptOutputFormat(resolution.width, resolution.height, resolution.targetFps)
        capturer.startCapture(resolution.width, resolution.height, resolution.targetFps)

        val track = pcFactory.createVideoTrack("dexlink_video", source)
        track.setEnabled(true)
        videoTrack = track

        onStateChanged(SignalingState.REGISTERING, "new", null)

        val signaling = MqttSignalingClient(roomPin = roomPin, listener = this)
        signalingClient = signaling
        signaling.connect()
    }

    override fun onMqttConnected(topicPrefix: String) {
        if (isDisposed.get()) return
        if (mediaPeerConnection == null) {
            onStateChanged(SignalingState.WAITING_TESLA, "waiting", null)
        }
    }

    override fun onViewerReady(payload: String) {
        if (isDisposed.get()) return
        val sessionId = try {
            JSONObject(payload).optString("sessionId").ifBlank { "session-${System.currentTimeMillis()}" }
        } catch (_: Throwable) {
            "session-${System.currentTimeMillis()}"
        }

        // Ignore duplicate viewer-ready for a session that is already active
        if (sessionId == activeMediaSessionId && mediaPeerConnection != null) {
            return
        }

        scope.launch {
            initiateMediaOffer(sessionId)
        }
    }

    override fun onRemoteAnswer(payload: String) {
        if (isDisposed.get()) return
        try {
            val json = JSONObject(payload)
            val sessionId = json.optString("sessionId")
            val sdp = json.optString("sdp")
            val ansOfferSeq = json.optInt("offerSeq", offerSequence.get())
            if (sdp.isNotBlank()) {
                handleRemoteSdpAnswer(sessionId, ansOfferSeq, sdp)
            }
        } catch (_: Throwable) {
            // Ignore malformed JSON answer
        }
    }

    override fun onRemoteIceCandidate(payload: String) {
        if (isDisposed.get()) return
        try {
            val json = JSONObject(payload)
            val sessionId = json.optString("sessionId")
            val nested = json.optJSONObject("candidate")
            val candStr = nested?.optString("candidate") ?: json.optString("candidate")
            if (candStr.isBlank()) return
            val sdpMid = nested?.optString("sdpMid", "0") ?: json.optString("sdpMid", "0")
            val sdpMLineIndex = nested?.optInt("sdpMLineIndex", 0) ?: json.optInt("sdpMLineIndex", 0)
            handleRemoteMediaIceCandidate(sessionId, candStr, sdpMid, sdpMLineIndex)
        } catch (_: Throwable) {
            // Ignore malformed ICE candidate
        }
    }

    override fun onMqttDisconnected(reason: String?) {
        if (isDisposed.get()) return
        if (mediaPeerConnection == null) {
            onStateChanged(SignalingState.REGISTERING, "reconnecting", null)
        }
    }

    private fun buildRtcConfig(): PeerConnection.RTCConfiguration {
        val iceServers = FREE_STUN_SERVERS.map { uri ->
            PeerConnection.IceServer.builder(uri).createIceServer()
        }
        return PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceCandidatePoolSize = 4
        }
    }

    private fun recordLocalCandidateType(candidate: IceCandidate) {
        when (extractCandidateType(candidate.sdp)) {
            "host" -> hostCount.incrementAndGet()
            "srflx", "prflx" -> srflxCount.incrementAndGet()
            else -> return
        }
        onIceCandidatesChanged(
            IceCandidateCounts(
                host = hostCount.get(),
                srflx = srflxCount.get()
            )
        )
    }

    private fun resetCandidateCounters() {
        hostCount.set(0)
        srflxCount.set(0)
        onIceCandidatesChanged(IceCandidateCounts())
    }

    private fun initiateMediaOffer(sessionId: String) {
        if (isDisposed.get()) return

        closeMediaPeerConnection()
        resetCandidateCounters()

        synchronized(mediaIceLock) {
            activeMediaSessionId = sessionId
            mediaRemoteDescSet = false
            lastAnsweredOfferSeq = 0
            pendingIceCandidates.clear()
            seenRemoteCandidateKeys.clear()
        }

        onStateChanged(SignalingState.NEGOTIATING, "checking", null)

        val pcFactory = factory ?: return
        val mpc = pcFactory.createPeerConnection(
            buildRtcConfig(),
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate == null || isDisposed.get()) return
                    if (activeMediaSessionId != sessionId) return
                    recordLocalCandidateType(candidate)

                    val candPayload = JSONObject()
                        .put("sessionId", sessionId)
                        .put("candidate", candidate.sdp)
                        .put("sdpMid", candidate.sdpMid ?: "0")
                        .put("sdpMLineIndex", candidate.sdpMLineIndex)
                        .toString()
                    signalingClient?.publishIceCandidate(candPayload)
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    if (isDisposed.get() || newState == null) return
                    if (activeMediaSessionId != sessionId) return
                    val stateName = newState.name.lowercase()
                    onIceStateChanged(stateName)

                    when (newState) {
                        PeerConnection.IceConnectionState.CHECKING,
                        PeerConnection.IceConnectionState.NEW -> {
                            onStateChanged(SignalingState.NEGOTIATING, stateName, null)
                        }
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            iceRecoveryJob?.cancel()
                            iceRecoveryJob = null
                            onStateChanged(SignalingState.CONNECTED, stateName, null)
                            startStatsPolling()
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            onStateChanged(SignalingState.NEGOTIATING, stateName, null)
                            scheduleIceRestartRecovery(sessionId = sessionId, immediate = false)
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            onStateChanged(SignalingState.NEGOTIATING, "failed", null)
                            scheduleIceRestartRecovery(sessionId = sessionId, immediate = true)
                        }
                        PeerConnection.IceConnectionState.CLOSED -> {
                            iceRecoveryJob?.cancel()
                            iceRecoveryJob = null
                            closeMediaPeerConnection()
                            onStateChanged(SignalingState.WAITING_TESLA, stateName, null)
                        }
                    }
                }

                override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = Unit
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                override fun onAddStream(stream: MediaStream?) = Unit
                override fun onRemoveStream(stream: MediaStream?) = Unit
                override fun onDataChannel(dataChannel: DataChannel?) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) = Unit
            }
        ) ?: return

        mediaPeerConnection = mpc
        attachVideoTrack(mpc)
        createAndSendOffer(mpc, sessionId, isIceRestart = false)
    }

    /**
     * Automatically triggers `restartIce()` on `DISCONNECTED` or `FAILED`, ensuring MQTT WSS
     * is connected on the exact same PIN. If ICE restart does not recover within 6s, resets the
     * media PeerConnection and re-publishes retained `online` status for instant viewer recovery.
     */
    private fun scheduleIceRestartRecovery(sessionId: String, immediate: Boolean) {
        iceRecoveryJob?.cancel()
        iceRecoveryJob = scope.launch {
            if (!immediate) {
                delay(ICE_DISCONNECT_RESTART_DELAY_MS)
            }
            if (isDisposed.get() || activeMediaSessionId != sessionId) return@launch

            val pc = mediaPeerConnection ?: return@launch
            val currentIce = pc.iceConnectionState()
            if (currentIce == PeerConnection.IceConnectionState.CONNECTED ||
                currentIce == PeerConnection.IceConnectionState.COMPLETED
            ) {
                return@launch
            }

            if (signalingClient?.isConnected() != true) {
                signalingClient?.forceReconnect()
                delay(1200L)
            }
            if (isDisposed.get() || activeMediaSessionId != sessionId) return@launch

            try {
                pc.restartIce()
            } catch (_: Throwable) {
                // Fallback handled by IceRestart constraint below
            }
            createAndSendOffer(pc, sessionId, isIceRestart = true)

            delay(ICE_RESTART_TIMEOUT_MS)
            if (isDisposed.get() || activeMediaSessionId != sessionId) return@launch
            val stateAfterRestart = mediaPeerConnection?.iceConnectionState()
            if (stateAfterRestart != PeerConnection.IceConnectionState.CONNECTED &&
                stateAfterRestart != PeerConnection.IceConnectionState.COMPLETED
            ) {
                closeMediaPeerConnection()
                if (signalingClient?.isConnected() != true) {
                    signalingClient?.forceReconnect()
                } else {
                    signalingClient?.publishStatus(online = true)
                }
                onStateChanged(SignalingState.WAITING_TESLA, "reconnecting", null)
            }
        }
    }

    private fun createAndSendOffer(
        mpc: PeerConnection,
        sessionId: String,
        isIceRestart: Boolean
    ) {
        val seq = offerSequence.incrementAndGet()
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            if (isIceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }

        mpc.createOffer(
            object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null || isDisposed.get()) return
                    val prioritizedSdp = SdpCodecHelper.preferH264AndVp8(desc.description)
                    val tunedOffer = SessionDescription(desc.type, prioritizedSdp)

                    mpc.setLocalDescription(
                        object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                val offerPayload = JSONObject()
                                    .put("sessionId", sessionId)
                                    .put("offerSeq", seq)
                                    .put("iceRestart", isIceRestart)
                                    .put("sdp", tunedOffer.description)
                                    .toString()
                                signalingClient?.publishOffer(offerPayload)
                            }

                            override fun onSetFailure(error: String?) {
                                if (!isIceRestart) {
                                    onStateChanged(
                                        SignalingState.WAITING_TESLA,
                                        "failed",
                                        "Falha SDP Local Offer: ${error ?: "desconhecido"}"
                                    )
                                }
                            }
                        },
                        tunedOffer
                    )
                }

                override fun onCreateFailure(error: String?) {
                    if (!isIceRestart) {
                        onStateChanged(
                            SignalingState.WAITING_TESLA,
                            "failed",
                            "Falha ao criar Offer: ${error ?: "desconhecido"}"
                        )
                    }
                }
            },
            constraints
        )
    }

    private fun handleRemoteSdpAnswer(sessionId: String, offerSeq: Int, sdp: String) {
        if (isDisposed.get()) return
        if (sessionId.isNotBlank() && sessionId != activeMediaSessionId) return
        synchronized(mediaIceLock) {
            if (offerSeq <= lastAnsweredOfferSeq) return
            lastAnsweredOfferSeq = offerSeq
        }
        val pc = mediaPeerConnection ?: return

        val answerDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    synchronized(mediaIceLock) {
                        mediaRemoteDescSet = true
                        for (ice in pendingIceCandidates) {
                            pc.addIceCandidate(ice)
                        }
                        pendingIceCandidates.clear()
                    }
                }

                override fun onSetFailure(error: String?) {
                    onStateChanged(
                        SignalingState.WAITING_TESLA,
                        "failed",
                        "Falha SDP Answer: ${error ?: "desconhecido"}"
                    )
                }
            },
            answerDesc
        )
    }

    private fun handleRemoteMediaIceCandidate(
        sessionId: String,
        candidateStr: String,
        sdpMid: String,
        sdpMLineIndex: Int
    ) {
        if (isDisposed.get()) return
        if (sessionId.isNotBlank() && sessionId != activeMediaSessionId) return
        val dedupKey = "$sessionId|$sdpMid|$sdpMLineIndex|$candidateStr"
        if (!seenRemoteCandidateKeys.add(dedupKey)) return

        val ice = IceCandidate(sdpMid, sdpMLineIndex, candidateStr)
        synchronized(mediaIceLock) {
            val pc = mediaPeerConnection
            if (pc != null && mediaRemoteDescSet && pc.remoteDescription != null) {
                pc.addIceCandidate(ice)
            } else {
                pendingIceCandidates.add(ice)
            }
        }
    }

    private fun attachVideoTrack(pc: PeerConnection) {
        val track = videoTrack ?: return
        val init = RtpTransceiver.RtpTransceiverInit(
            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
            listOf("dexlink_stream")
        )
        val transceiver = pc.addTransceiver(track, init)
        configureHighPerformanceVideoSender(transceiver?.sender)
    }

    private fun configureHighPerformanceVideoSender(sender: RtpSender?) {
        if (sender == null) return
        try {
            val params = sender.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            params.encodings?.forEach { encoding ->
                encoding.maxBitrateBps = resolution.maxBitrateBps
                encoding.minBitrateBps = 2_000_000
                encoding.maxFramerate = resolution.targetFps
                encoding.scaleResolutionDownBy = 1.0
            }
            sender.parameters = params
        } catch (_: Throwable) {
            // Keep default parameters if device rejects custom tuning
        }
    }

    private fun startStatsPolling() {
        statsJob?.cancel()
        lastBytesSent = 0L
        lastStatsTimestampMs = System.currentTimeMillis()

        statsJob = scope.launch {
            while (isActive && !isDisposed.get()) {
                delay(1000L)
                val pc = mediaPeerConnection ?: break
                pc.getStats { report ->
                    var currentFps = 0
                    var bytesSent = 0L
                    var codecId: String? = null
                    var selectedLocalCandidateId: String? = null
                    val candidateTypes = mutableMapOf<String, String>()
                    val codecMimeById = mutableMapOf<String, String>()

                    for (stat in report.statsMap.values) {
                        when (stat.type) {
                            "outbound-rtp" -> {
                                val kind = stat.members["kind"] as? String
                                    ?: stat.members["mediaType"] as? String
                                if (kind == "video") {
                                    (stat.members["framesPerSecond"] as? Number)?.let {
                                        currentFps = it.toInt()
                                    }
                                    (stat.members["bytesSent"] as? Number)?.let {
                                        bytesSent = it.toLong()
                                    }
                                    codecId = stat.members["codecId"] as? String
                                }
                            }
                            "codec" -> {
                                val mime = stat.members["mimeType"] as? String
                                if (mime != null) {
                                    codecMimeById[stat.id] = mime.substringAfter('/').uppercase()
                                }
                            }
                            "candidate-pair" -> {
                                val state = stat.members["state"] as? String
                                val nominated = stat.members["nominated"] as? Boolean ?: false
                                if (state == "succeeded" && nominated) {
                                    selectedLocalCandidateId = stat.members["localCandidateId"] as? String
                                }
                            }
                            "local-candidate" -> {
                                val candType = stat.members["candidateType"] as? String
                                if (candType != null) {
                                    candidateTypes[stat.id] = candType
                                }
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    val deltaMs = (now - lastStatsTimestampMs).coerceAtLeast(1L)
                    val deltaBytes = if (lastBytesSent > 0L && bytesSent >= lastBytesSent) {
                        bytesSent - lastBytesSent
                    } else {
                        0L
                    }
                    lastBytesSent = bytesSent
                    lastStatsTimestampMs = now

                    val mbps = (deltaBytes * 8f) / (deltaMs * 1000f)
                    val routeLabel = when (candidateTypes[selectedLocalCandidateId]) {
                        "host" -> "Wi-Fi P2P"
                        "srflx", "prflx" -> "STUN P2P"
                        else -> "P2P"
                    }
                    val negotiatedCodec = codecId?.let { codecMimeById[it] } ?: "--"

                    onStatsUpdated(
                        WebRtcStatsSnapshot(
                            fps = currentFps,
                            bitrateMbps = mbps,
                            iceRouteLabel = routeLabel,
                            activeCodec = negotiatedCodec
                        )
                    )
                }
            }
        }
    }

    private fun closeMediaPeerConnection() {
        iceRecoveryJob?.cancel()
        iceRecoveryJob = null
        statsJob?.cancel()
        statsJob = null
        synchronized(mediaIceLock) {
            mediaRemoteDescSet = false
            lastAnsweredOfferSeq = 0
            pendingIceCandidates.clear()
            seenRemoteCandidateKeys.clear()
            activeMediaSessionId = null
        }
        try {
            mediaPeerConnection?.close()
            mediaPeerConnection?.dispose()
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            mediaPeerConnection = null
        }
        onStatsUpdated(
            WebRtcStatsSnapshot(
                fps = 0,
                bitrateMbps = 0f,
                iceRouteLabel = "--",
                activeCodec = "--"
            )
        )
    }

    fun stop() {
        if (!isDisposed.compareAndSet(false, true)) return
        closeMediaPeerConnection()
        resetCandidateCounters()

        signalingClient?.disconnect()
        signalingClient = null

        try {
            videoTrack?.setEnabled(false)
            videoTrack?.dispose()
            screenCapturer?.stopCapture()
            screenCapturer?.dispose()
            videoSource?.dispose()
            surfaceTextureHelper?.dispose()
            factory?.dispose()
            eglBase?.release()
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            videoTrack = null
            screenCapturer = null
            videoSource = null
            surfaceTextureHelper = null
            factory = null
            eglBase = null
        }

        scope.cancel()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }
}
