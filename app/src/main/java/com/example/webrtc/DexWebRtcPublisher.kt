package com.example.webrtc

import android.content.Context
import android.content.Intent
import com.example.model.PeerSignalingState
import com.example.model.ResolutionPreset
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
 * Hardware-accelerated Android WebRTC P2P + TURN 443 video publisher.
 *
 * Handshake Flow (Android initiates media Offer):
 * 1) Tesla browser opens a PeerJS DataConnection (`peer.connect('dexlink-sender-<PIN>', { serialization: 'json' })`).
 * 2) Android answers the DataConnection (`dataPeerConnection`) and listens on the WebRTC DataChannel.
 * 3) Tesla sends `{ type: 'viewer-ready', viewerId: peer.id }` on `conn.on('open')`.
 * 4) Android immediately creates `mediaPeerConnection` with the 2K 60fps Samsung DeX VideoTrack,
 *    prioritizes H.264 / VP8 in the SDP Offer, sends the PeerJS Media Offer, and trickles ICE candidates
 *    over both local Wi-Fi P2P and free OpenRelay/Metered TURN TCP/UDP 80/443 fallback servers.
 */
class DexWebRtcPublisher(
    private val context: Context,
    private val peerId: String,
    private val resolution: ResolutionPreset,
    private val displayId: Int,
    private val projectionResultCode: Int,
    private val projectionResultData: Intent,
    private val onStateChanged: (PeerSignalingState, String?, String?) -> Unit,
    private val onIceStateChanged: (String) -> Unit,
    private val onStatsUpdated: (WebRtcStatsSnapshot) -> Unit,
    private val onProjectionStopped: () -> Unit
) : PeerJsSignalingClient.Listener {

    companion object {
        private val factoryInitialized = AtomicBoolean(false)

        private fun ensureFactoryInitialized(context: Context) {
            if (factoryInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
            }
        }

        private fun buildIceServers(): List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302")
                .createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80?transport=tcp")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:443")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turns:global.relay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer()
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isDisposed = AtomicBoolean(false)

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var screenCapturer: DexScreenCapturer? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null

    private var signalingClient: PeerJsSignalingClient? = null

    // Control DataConnection state (receives `{ type: 'viewer-ready', viewerId }` from Tesla)
    @Volatile
    private var dataPeerConnection: PeerConnection? = null
    @Volatile
    private var activeDataChannel: DataChannel? = null
    @Volatile
    private var activeDataViewerId: String? = null
    @Volatile
    private var activeDataConnectionId: String? = null
    @Volatile
    private var dataRemoteDescSet: Boolean = false
    private val pendingDataCandidates = CopyOnWriteArrayList<IceCandidate>()

    // Video MediaConnection state (Android-initiated SDP Offer with H.264/VP8 2K 60fps VideoTrack)
    @Volatile
    private var mediaPeerConnection: PeerConnection? = null
    @Volatile
    private var activeMediaViewerId: String? = null
    @Volatile
    private var activeMediaConnectionId: String? = null
    @Volatile
    private var mediaRemoteDescSet: Boolean = false
    private val pendingMediaCandidates = CopyOnWriteArrayList<IceCandidate>()

    private var statsJob: Job? = null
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
                    val currentState = if (mediaPeerConnection != null && activeMediaViewerId != null) {
                        PeerSignalingState.CONNECTED
                    } else {
                        PeerSignalingState.WAITING_TESLA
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

        onStateChanged(PeerSignalingState.REGISTERING, "new", null)
        val signaling = PeerJsSignalingClient(peerId = peerId, listener = this)
        signalingClient = signaling
        signaling.connect()
    }

    override fun onRegistered(peerId: String) {
        if (isDisposed.get()) return
        if (mediaPeerConnection == null) {
            onStateChanged(PeerSignalingState.WAITING_TESLA, "waiting", null)
        }
    }

    override fun onIncomingDataOffer(viewerPeerId: String, connectionId: String, sdp: String) {
        if (isDisposed.get()) return
        scope.launch {
            answerControlDataOffer(viewerPeerId, connectionId, sdp)
        }
    }

    override fun onIncomingMediaOffer(viewerPeerId: String, connectionId: String, sdp: String) {
        if (isDisposed.get()) return
        // Reversed direction: always have Android initiate the clean H.264/VP8 media Offer
        scope.launch {
            initiateMediaOffer(viewerPeerId)
        }
    }

    override fun onRemoteAnswer(
        viewerPeerId: String,
        connectionId: String,
        payloadType: String,
        sdp: String
    ) {
        if (isDisposed.get()) return
        if (viewerPeerId != activeMediaViewerId || connectionId != activeMediaConnectionId) return
        val pc = mediaPeerConnection ?: return

        val answerDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    mediaRemoteDescSet = true
                    flushCandidates(pc, pendingMediaCandidates)
                }

                override fun onSetFailure(error: String?) {
                    onStateChanged(
                        PeerSignalingState.WAITING_TESLA,
                        "failed",
                        "Falha SDP Answer: ${error ?: "desconhecido"}"
                    )
                }
            },
            answerDesc
        )
    }

    override fun onRemoteCandidate(
        viewerPeerId: String,
        connectionId: String,
        payloadType: String,
        candidate: String,
        sdpMid: String,
        sdpMLineIndex: Int
    ) {
        if (isDisposed.get()) return
        val ice = IceCandidate(sdpMid, sdpMLineIndex, candidate)

        val isDataCand = payloadType == "data" ||
            (connectionId.isNotBlank() && connectionId == activeDataConnectionId)
        val isMediaCand = payloadType == "media" ||
            (connectionId.isNotBlank() && connectionId == activeMediaConnectionId)

        if (isDataCand && viewerPeerId == activeDataViewerId) {
            val dpc = dataPeerConnection
            if (dpc != null && dataRemoteDescSet) {
                dpc.addIceCandidate(ice)
            } else {
                pendingDataCandidates.add(ice)
            }
            return
        }

        if (isMediaCand && viewerPeerId == activeMediaViewerId) {
            val mpc = mediaPeerConnection
            if (mpc != null && mediaRemoteDescSet) {
                mpc.addIceCandidate(ice)
            } else {
                pendingMediaCandidates.add(ice)
            }
        }
    }

    override fun onRemotePeerLeft(viewerPeerId: String) {
        if (isDisposed.get()) return
        if (viewerPeerId == activeDataViewerId) {
            closeDataPeerConnection()
        }
        if (viewerPeerId == activeMediaViewerId) {
            closeMediaPeerConnection()
            onStateChanged(PeerSignalingState.WAITING_TESLA, "closed", null)
        }
    }

    override fun onSignalingDisconnected(reason: String?) {
        if (isDisposed.get()) return
        if (mediaPeerConnection == null) {
            onStateChanged(PeerSignalingState.REGISTERING, "disconnected", reason)
        }
    }

    private fun buildRtcConfig(): PeerConnection.RTCConfiguration {
        return PeerConnection.RTCConfiguration(buildIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceCandidatePoolSize = 4
        }
    }

    /**
     * Step 1: Answers Tesla's PeerJS DataConnection (`peer.connect`), then waits for
     * `{ type: 'viewer-ready', viewerId }` on the open DataChannel to initiate the video Offer.
     */
    private fun answerControlDataOffer(viewerPeerId: String, connectionId: String, remoteSdp: String) {
        closeDataPeerConnection()

        activeDataViewerId = viewerPeerId
        activeDataConnectionId = connectionId
        dataRemoteDescSet = false
        pendingDataCandidates.clear()

        onStateChanged(PeerSignalingState.NEGOTIATING, "checking", null)

        val pcFactory = factory ?: return
        val dpc = pcFactory.createPeerConnection(
            buildRtcConfig(),
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate != null && !isDisposed.get()) {
                        signalingClient?.sendIceCandidate(
                            dstViewerId = viewerPeerId,
                            connectionId = connectionId,
                            payloadType = "data",
                            candidate = candidate
                        )
                    }
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    if (isDisposed.get() || newState == null) return
                    // Only display control ICE state until the video PC starts negotiating
                    if (mediaPeerConnection == null) {
                        onIceStateChanged(newState.name.lowercase())
                    }
                    if (newState == PeerConnection.IceConnectionState.FAILED && mediaPeerConnection == null) {
                        onStateChanged(
                            PeerSignalingState.WAITING_TESLA,
                            "failed",
                            "ICE controlo falhou (failed). A aguardar nova tentativa do Tesla…"
                        )
                    }
                }

                override fun onDataChannel(dc: DataChannel?) {
                    if (dc == null || isDisposed.get()) return
                    activeDataChannel = dc
                    dc.registerObserver(
                        object : DataChannel.Observer {
                            override fun onBufferedAmountChange(previousAmount: Long) = Unit
                            override fun onStateChange() = Unit

                            override fun onMessage(buffer: DataChannel.Buffer) {
                                if (isDisposed.get()) return
                                try {
                                    val bytes = ByteArray(buffer.data.remaining())
                                    buffer.data.get(bytes)
                                    val text = String(bytes, StandardCharsets.UTF_8)
                                    val json = JSONObject(text)
                                    if (json.optString("type") == "viewer-ready") {
                                        val targetViewerId = json.optString("viewerId")
                                            .ifBlank { viewerPeerId }
                                        scope.launch {
                                            initiateMediaOffer(targetViewerId)
                                        }
                                    }
                                } catch (_: Throwable) {
                                    // Fallback: if non-JSON knock arrives on open channel, start media offer
                                    scope.launch {
                                        initiateMediaOffer(viewerPeerId)
                                    }
                                }
                            }
                        }
                    )
                }

                override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = Unit
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                override fun onAddStream(stream: MediaStream?) = Unit
                override fun onRemoveStream(stream: MediaStream?) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) = Unit
            }
        ) ?: return

        dataPeerConnection = dpc

        val offerDesc = SessionDescription(SessionDescription.Type.OFFER, remoteSdp)
        dpc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    dataRemoteDescSet = true
                    flushCandidates(dpc, pendingDataCandidates)

                    dpc.createAnswer(
                        object : SimpleSdpObserver() {
                            override fun onCreateSuccess(desc: SessionDescription?) {
                                if (desc == null || isDisposed.get()) return
                                dpc.setLocalDescription(
                                    object : SimpleSdpObserver() {
                                        override fun onSetSuccess() {
                                            signalingClient?.sendDataAnswer(
                                                dstViewerId = viewerPeerId,
                                                connectionId = connectionId,
                                                sdp = desc.description
                                            )
                                        }
                                    },
                                    desc
                                )
                            }
                        },
                        MediaConstraints()
                    )
                }
            },
            offerDesc
        )
    }

    /**
     * Step 2: Android creates the video SDP Offer (H.264 / VP8 prioritized, 2K 60fps VideoTrack, no audio)
     * and trickles ICE candidates immediately to the Tesla browser via PeerJS.
     */
    private fun initiateMediaOffer(viewerPeerId: String) {
        closeMediaPeerConnection()

        val connId = "mc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        activeMediaViewerId = viewerPeerId
        activeMediaConnectionId = connId
        mediaRemoteDescSet = false
        pendingMediaCandidates.clear()

        onStateChanged(PeerSignalingState.NEGOTIATING, "checking", null)

        val pcFactory = factory ?: return
        val mpc = pcFactory.createPeerConnection(
            buildRtcConfig(),
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate != null && !isDisposed.get()) {
                        // Trickle ICE candidate immediately via PeerJS signaling
                        signalingClient?.sendIceCandidate(
                            dstViewerId = viewerPeerId,
                            connectionId = connId,
                            payloadType = "media",
                            candidate = candidate
                        )
                    }
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    if (isDisposed.get() || newState == null) return
                    val stateName = newState.name.lowercase()
                    onIceStateChanged(stateName)

                    when (newState) {
                        PeerConnection.IceConnectionState.CHECKING,
                        PeerConnection.IceConnectionState.NEW -> {
                            onStateChanged(PeerSignalingState.NEGOTIATING, stateName, null)
                        }
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            onStateChanged(PeerSignalingState.CONNECTED, stateName, null)
                            startStatsPolling()
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            if (activeMediaViewerId == viewerPeerId) {
                                closeMediaPeerConnection()
                                onStateChanged(
                                    PeerSignalingState.WAITING_TESLA,
                                    "failed",
                                    "Ligação ICE falhou (failed). A aguardar reconexão automática do Tesla…"
                                )
                            }
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            if (activeMediaViewerId == viewerPeerId) {
                                onStateChanged(PeerSignalingState.NEGOTIATING, stateName, null)
                            }
                        }
                        PeerConnection.IceConnectionState.CLOSED -> {
                            if (activeMediaViewerId == viewerPeerId) {
                                closeMediaPeerConnection()
                                onStateChanged(PeerSignalingState.WAITING_TESLA, stateName, null)
                            }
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

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        mpc.createOffer(
            object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null || isDisposed.get()) return
                    // Prioritize H.264 first, VP8 second for Tesla Chromium hardware decode
                    val prioritizedSdp = SdpCodecHelper.preferH264AndVp8(desc.description)
                    val tunedOffer = SessionDescription(desc.type, prioritizedSdp)

                    mpc.setLocalDescription(
                        object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                signalingClient?.sendMediaOffer(
                                    dstViewerId = viewerPeerId,
                                    connectionId = connId,
                                    sdp = tunedOffer.description,
                                    width = resolution.width,
                                    height = resolution.height,
                                    fps = resolution.targetFps
                                )
                            }

                            override fun onSetFailure(error: String?) {
                                onStateChanged(
                                    PeerSignalingState.WAITING_TESLA,
                                    "failed",
                                    "Falha SDP Local Offer: ${error ?: "desconhecido"}"
                                )
                            }
                        },
                        tunedOffer
                    )
                }

                override fun onCreateFailure(error: String?) {
                    onStateChanged(
                        PeerSignalingState.WAITING_TESLA,
                        "failed",
                        "Falha ao criar Offer: ${error ?: "desconhecido"}"
                    )
                }
            },
            constraints
        )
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

    private fun flushCandidates(pc: PeerConnection, queue: CopyOnWriteArrayList<IceCandidate>) {
        for (ice in queue) {
            pc.addIceCandidate(ice)
        }
        queue.clear()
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
                        "relay" -> "TURN 443"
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

    private fun closeDataPeerConnection() {
        dataRemoteDescSet = false
        pendingDataCandidates.clear()
        activeDataViewerId = null
        activeDataConnectionId = null
        try {
            activeDataChannel?.close()
            activeDataChannel?.dispose()
            dataPeerConnection?.close()
            dataPeerConnection?.dispose()
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            activeDataChannel = null
            dataPeerConnection = null
        }
    }

    private fun closeMediaPeerConnection() {
        statsJob?.cancel()
        statsJob = null
        mediaRemoteDescSet = false
        pendingMediaCandidates.clear()
        activeMediaViewerId = null
        activeMediaConnectionId = null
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
        closeDataPeerConnection()
        closeMediaPeerConnection()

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
