package com.example.webrtc

import android.content.Context
import android.content.Intent
import com.example.model.PeerSignalingState
import com.example.model.ResolutionPreset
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
    val iceRouteLabel: String
)

/**
 * Hardware-accelerated Android WebRTC P2P video publisher.
 * Captures the Samsung DeX VirtualDisplay directly into a hardware VideoTrack (no audio)
 * and negotiates local-first Wi-Fi P2P ICE connections with the Tesla Model 3 browser via PeerJS.
 */
class DexWebRtcPublisher(
    private val context: Context,
    private val peerId: String,
    private val resolution: ResolutionPreset,
    private val displayId: Int,
    private val projectionResultCode: Int,
    private val projectionResultData: Intent,
    private val onStateChanged: (PeerSignalingState, String?) -> Unit,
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

    @Volatile
    private var peerConnection: PeerConnection? = null
    @Volatile
    private var activeViewerId: String? = null
    @Volatile
    private var activeConnectionId: String? = null
    @Volatile
    private var remoteDescriptionSet: Boolean = false
    private val pendingRemoteCandidates = CopyOnWriteArrayList<IceCandidate>()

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
                    val currentState = if (peerConnection != null && activeViewerId != null) {
                        PeerSignalingState.CONNECTED
                    } else {
                        PeerSignalingState.WAITING_TESLA
                    }
                    onStateChanged(currentState, warning)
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

        onStateChanged(PeerSignalingState.REGISTERING, null)
        val signaling = PeerJsSignalingClient(peerId = peerId, listener = this)
        signalingClient = signaling
        signaling.connect()
    }

    override fun onRegistered(peerId: String) {
        if (isDisposed.get()) return
        if (peerConnection == null) {
            onStateChanged(PeerSignalingState.WAITING_TESLA, null)
        }
    }

    override fun onViewerKnock(viewerPeerId: String) {
        if (isDisposed.get()) return
        scope.launch {
            initiateMediaOffer(viewerPeerId)
        }
    }

    override fun onIncomingMediaOffer(viewerPeerId: String, connectionId: String, sdp: String) {
        if (isDisposed.get()) return
        scope.launch {
            acceptIncomingMediaOffer(viewerPeerId, connectionId, sdp)
        }
    }

    override fun onRemoteAnswer(viewerPeerId: String, connectionId: String, sdp: String) {
        if (isDisposed.get()) return
        if (viewerPeerId != activeViewerId || connectionId != activeConnectionId) return
        val pc = peerConnection ?: return

        val answerDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    remoteDescriptionSet = true
                    flushPendingCandidates(pc)
                }
            },
            answerDesc
        )
    }

    override fun onRemoteCandidate(
        viewerPeerId: String,
        connectionId: String,
        candidate: String,
        sdpMid: String,
        sdpMLineIndex: Int
    ) {
        if (isDisposed.get()) return
        if (viewerPeerId != activeViewerId) return
        if (activeConnectionId != null && connectionId.isNotBlank() && connectionId != activeConnectionId) return

        val ice = IceCandidate(sdpMid, sdpMLineIndex, candidate)
        val pc = peerConnection
        if (pc != null && remoteDescriptionSet) {
            pc.addIceCandidate(ice)
        } else {
            pendingRemoteCandidates.add(ice)
        }
    }

    override fun onRemotePeerLeft(viewerPeerId: String) {
        if (isDisposed.get()) return
        if (viewerPeerId == activeViewerId) {
            closeActivePeerConnection()
            onStateChanged(PeerSignalingState.WAITING_TESLA, null)
        }
    }

    override fun onSignalingDisconnected(reason: String?) {
        if (isDisposed.get()) return
        if (peerConnection == null) {
            onStateChanged(PeerSignalingState.REGISTERING, reason)
        }
    }

    private fun initiateMediaOffer(viewerPeerId: String) {
        closeActivePeerConnection()

        val connId = "mc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        activeViewerId = viewerPeerId
        activeConnectionId = connId
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()

        onStateChanged(PeerSignalingState.NEGOTIATING, null)

        val pc = createPeerConnection(viewerPeerId, connId) ?: return
        peerConnection = pc
        attachVideoTrack(pc)

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        pc.createOffer(
            object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null || isDisposed.get()) return
                    pc.setLocalDescription(
                        object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                signalingClient?.sendMediaOffer(
                                    dstViewerId = viewerPeerId,
                                    connectionId = connId,
                                    sdp = desc.description,
                                    width = resolution.width,
                                    height = resolution.height,
                                    fps = resolution.targetFps
                                )
                            }
                        },
                        desc
                    )
                }
            },
            constraints
        )
    }

    private fun acceptIncomingMediaOffer(viewerPeerId: String, connectionId: String, remoteSdp: String) {
        closeActivePeerConnection()

        activeViewerId = viewerPeerId
        activeConnectionId = connectionId
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()

        onStateChanged(PeerSignalingState.NEGOTIATING, null)

        val pc = createPeerConnection(viewerPeerId, connectionId) ?: return
        peerConnection = pc
        attachVideoTrack(pc)

        val offerDesc = SessionDescription(SessionDescription.Type.OFFER, remoteSdp)
        pc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    remoteDescriptionSet = true
                    flushPendingCandidates(pc)

                    val constraints = MediaConstraints().apply {
                        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
                        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
                    }
                    pc.createAnswer(
                        object : SimpleSdpObserver() {
                            override fun onCreateSuccess(desc: SessionDescription?) {
                                if (desc == null || isDisposed.get()) return
                                pc.setLocalDescription(
                                    object : SimpleSdpObserver() {
                                        override fun onSetSuccess() {
                                            signalingClient?.sendMediaAnswer(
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
                        constraints
                    )
                }
            },
            offerDesc
        )
    }

    private fun createPeerConnection(viewerPeerId: String, connectionId: String): PeerConnection? {
        val pcFactory = factory ?: return null
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }

        return pcFactory.createPeerConnection(
            config,
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate != null && !isDisposed.get()) {
                        signalingClient?.sendIceCandidate(viewerPeerId, connectionId, candidate)
                    }
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    if (isDisposed.get()) return
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            onStateChanged(PeerSignalingState.CONNECTED, null)
                            startStatsPolling()
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED,
                        PeerConnection.IceConnectionState.FAILED,
                        PeerConnection.IceConnectionState.CLOSED -> {
                            if (activeViewerId == viewerPeerId) {
                                closeActivePeerConnection()
                                onStateChanged(PeerSignalingState.WAITING_TESLA, null)
                            }
                        }
                        else -> Unit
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

    private fun flushPendingCandidates(pc: PeerConnection) {
        for (ice in pendingRemoteCandidates) {
            pc.addIceCandidate(ice)
        }
        pendingRemoteCandidates.clear()
    }

    private fun startStatsPolling() {
        statsJob?.cancel()
        lastBytesSent = 0L
        lastStatsTimestampMs = System.currentTimeMillis()

        statsJob = scope.launch {
            while (isActive && !isDisposed.get()) {
                delay(1000L)
                val pc = peerConnection ?: break
                pc.getStats { report ->
                    var currentFps = 0
                    var bytesSent = 0L
                    var selectedLocalCandidateId: String? = null
                    val candidateTypes = mutableMapOf<String, String>()

                    for (stat in report.statsMap.values) {
                        when (stat.type) {
                            "outbound-rtp" -> {
                                val kind = stat.members["kind"] as? String
                                    ?: stat.members["mediaType"] as? String
                                if (kind == "video") {
                                    val fpsNum = stat.members["framesPerSecond"] as? Number
                                    if (fpsNum != null) {
                                        currentFps = fpsNum.toInt()
                                    }
                                    val bytesNum = stat.members["bytesSent"] as? Number
                                    if (bytesNum != null) {
                                        bytesSent = bytesNum.toLong()
                                    }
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
                        "relay" -> "TURN"
                        else -> "P2P"
                    }

                    onStatsUpdated(
                        WebRtcStatsSnapshot(
                            fps = currentFps,
                            bitrateMbps = mbps,
                            iceRouteLabel = routeLabel
                        )
                    )
                }
            }
        }
    }

    private fun closeActivePeerConnection() {
        statsJob?.cancel()
        statsJob = null
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()
        activeViewerId = null
        activeConnectionId = null
        try {
            peerConnection?.close()
            peerConnection?.dispose()
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            peerConnection = null
        }
        onStatsUpdated(WebRtcStatsSnapshot(fps = 0, bitrateMbps = 0f, iceRouteLabel = "--"))
    }

    fun stop() {
        if (!isDisposed.compareAndSet(false, true)) return
        closeActivePeerConnection()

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
