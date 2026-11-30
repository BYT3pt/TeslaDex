package com.example.webrtc

import android.content.Context
import android.content.Intent
import com.example.model.IceCandidateCounts
import com.example.model.IceServerEntry
import com.example.model.PeerSignalingState
import com.example.model.ResolutionPreset
import com.example.model.StreamSettings
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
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
 * Hardware-accelerated Android WebRTC P2P + Dynamic TURN publisher.
 *
 * Bulletproof Signaling & Trickle ICE Flow:
 * 1) Resolves STUN (Google x2 + Cloudflare) + dynamic Metered.ca API / Manual TURN servers.
 * 2) Listens for Tesla `viewer-ready` over BOTH PeerJS DataConnection AND PeerJS WSS TCP 443.
 * 3) Syncs the exact resolved `iceServers` to Tesla via `sender-config` so Tesla needs zero code edits.
 * 4) Upon `viewer-config-ack`, creates `mediaPeerConnection` (H.264/VP8 2K 60fps SEND_ONLY) and sends `sdp-offer`.
 * 5) Exchanges Trickle ICE candidates (`candidate`, `sdpMid`, `sdpMLineIndex`) immediately and strictly
 *    buffers remote candidates in `pendingIceCandidates` until `setRemoteDescription` completes.
 * 6) Tracks live generated ICE candidate types (`host`, `srflx`, `relay`) for real-time TURN diagnostics.
 */
class DexWebRtcPublisher(
    private val context: Context,
    private val peerId: String,
    private val settings: StreamSettings,
    private val displayId: Int,
    private val projectionResultCode: Int,
    private val projectionResultData: Intent,
    private val onStateChanged: (PeerSignalingState, String?, String?) -> Unit,
    private val onIceStateChanged: (String) -> Unit,
    private val onIceCandidatesChanged: (IceCandidateCounts) -> Unit,
    private val onTurnCountResolved: (Int) -> Unit,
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isDisposed = AtomicBoolean(false)

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var screenCapturer: DexScreenCapturer? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null

    private var signalingClient: PeerJsSignalingClient? = null

    // Resolved ICE servers (STUN + dynamic Metered/Manual TURN) shared with Tesla via sender-config
    @Volatile
    private var resolvedIceEntries: List<IceServerEntry> = TurnIceConfigResolver.DEFAULT_STUN_ENTRIES
    @Volatile
    private var resolvedTurnCount: Int = 0

    // Control DataConnection state (PeerJS peer.connect)
    private val dataIceLock = Any()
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

    // Media PeerConnection state (with strict pendingIceCandidates queue until setRemoteDescription)
    private val mediaIceLock = Any()
    @Volatile
    private var mediaPeerConnection: PeerConnection? = null
    @Volatile
    private var activeMediaViewerId: String? = null
    @Volatile
    private var activeMediaSessionId: String? = null
    @Volatile
    private var mediaRemoteDescSet: Boolean = false
    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private val seenRemoteCandidateKeys = Collections.synchronizedSet(HashSet<String>())
    private val offeredSessionIds = Collections.synchronizedSet(HashSet<String>())
    private val answeredSessionIds = Collections.synchronizedSet(HashSet<String>())

    // Live generated ICE candidate counters for diagnostics
    private val hostCount = AtomicInteger(0)
    private val srflxCount = AtomicInteger(0)
    private val relayCount = AtomicInteger(0)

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

        scope.launch {
            val resolved = TurnIceConfigResolver.resolve(settings)
            if (isDisposed.get()) return@launch
            resolvedIceEntries = resolved.entries
            resolvedTurnCount = resolved.turnCount
            onTurnCountResolved(resolved.turnCount)
            if (!resolved.warningMessage.isNullOrBlank()) {
                onStateChanged(PeerSignalingState.REGISTERING, "new", resolved.warningMessage)
            }

            val signaling = PeerJsSignalingClient(peerId = peerId, listener = this@DexWebRtcPublisher)
            signalingClient = signaling
            signaling.connect()
        }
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
        // Reversed protocol: Android initiates media Offer after syncing TURN config via sender-config
        if (isDisposed.get()) return
        scope.launch {
            handleViewerReady(viewerPeerId, sessionId = connectionId.ifBlank { "legacy-$viewerPeerId" })
        }
    }

    override fun onRemoteAnswer(
        viewerPeerId: String,
        connectionId: String,
        payloadType: String,
        sdp: String
    ) {
        if (isDisposed.get()) return
        if (viewerPeerId == activeMediaViewerId) {
            handleRemoteSdpAnswer(activeMediaSessionId.orEmpty(), sdp)
        }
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

        if (isDataCand && viewerPeerId == activeDataViewerId) {
            synchronized(dataIceLock) {
                val dpc = dataPeerConnection
                if (dpc != null && dataRemoteDescSet) {
                    dpc.addIceCandidate(ice)
                } else {
                    pendingDataCandidates.add(ice)
                }
            }
        }
    }

    override fun onDexLinkSignal(viewerPeerId: String, signal: JSONObject) {
        if (isDisposed.get()) return
        handleIncomingSignal(viewerPeerId, signal)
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

    private fun handleIncomingSignal(viewerPeerId: String, json: JSONObject) {
        val type = json.optString("type")
        val sessionId = json.optString("sessionId").ifBlank { "default" }
        val resolvedViewerId = json.optString("viewerId").ifBlank { viewerPeerId }

        when (type) {
            "viewer-ready" -> {
                scope.launch {
                    handleViewerReady(resolvedViewerId, sessionId)
                }
            }
            "viewer-config-ack" -> {
                scope.launch {
                    initiateMediaOffer(resolvedViewerId, sessionId)
                }
            }
            "sdp-answer" -> {
                val sdp = json.optString("sdp")
                if (sdp.isNotBlank()) {
                    handleRemoteSdpAnswer(sessionId, sdp)
                }
            }
            "ice-candidate" -> {
                val candObj = json.optJSONObject("candidate") ?: return
                val candStr = candObj.optString("candidate")
                if (candStr.isBlank()) return
                val sdpMid = candObj.optString("sdpMid", "0")
                val sdpMLineIndex = candObj.optInt("sdpMLineIndex", 0)
                handleRemoteMediaIceCandidate(sessionId, candStr, sdpMid, sdpMLineIndex)
            }
        }
    }

    /**
     * Step 1: When Tesla announces `viewer-ready`, refresh TURN credentials if needed and sync
     * the exact `iceServers` array to Tesla in `sender-config`.
     */
    private suspend fun handleViewerReady(viewerPeerId: String, sessionId: String) {
        if (isDisposed.get()) return

        // Refresh dynamic Metered.ca credentials if configured so short-lived TURN tokens are always fresh
        if (settings.meteredApiUrl.isNotBlank()) {
            val refreshed = TurnIceConfigResolver.resolve(settings)
            if (!isDisposed.get() && refreshed.entries.isNotEmpty()) {
                resolvedIceEntries = refreshed.entries
                resolvedTurnCount = refreshed.turnCount
                onTurnCountResolved(refreshed.turnCount)
            }
        }

        val configMsg = JSONObject()
            .put("type", "sender-config")
            .put("sessionId", sessionId)
            .put("turnCount", resolvedTurnCount)
            .put("width", resolution.width)
            .put("height", resolution.height)
            .put("fps", resolution.targetFps)
            .put("iceServers", TurnIceConfigResolver.toBrowserJsonArray(resolvedIceEntries))

        sendSignalToViewer(viewerPeerId, configMsg)
    }

    private fun sendSignalToViewer(viewerPeerId: String, signal: JSONObject) {
        if (isDisposed.get()) return
        // Path 1: Send directly via PeerJS DataChannel when open (lowest latency)
        val dc = activeDataChannel
        if (dc != null && viewerPeerId == activeDataViewerId && dc.state() == DataChannel.State.OPEN) {
            try {
                val bytes = signal.toString().toByteArray(StandardCharsets.UTF_8)
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            } catch (_: Throwable) {
                // Fall back to WSS signaling below
            }
        }
        // Path 2: Mirror via PeerJS WSS TCP 443 so signaling survives CGNAT even if DataChannel is blocked
        signalingClient?.sendDexLinkSignal(viewerPeerId, signal)
    }

    private fun buildRtcConfig(): PeerConnection.RTCConfiguration {
        val iceServers = TurnIceConfigResolver.toWebRtcIceServers(resolvedIceEntries)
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
            "relay" -> relayCount.incrementAndGet()
            else -> return
        }
        onIceCandidatesChanged(
            IceCandidateCounts(
                host = hostCount.get(),
                srflx = srflxCount.get(),
                relay = relayCount.get()
            )
        )
    }

    private fun resetCandidateCounters() {
        hostCount.set(0)
        srflxCount.set(0)
        relayCount.set(0)
        onIceCandidatesChanged(IceCandidateCounts())
    }

    /**
     * Answers Tesla's PeerJS DataConnection (`peer.connect`) and routes incoming JSON messages
     * (viewer-ready, viewer-config-ack, sdp-answer, ice-candidate) into the unified handler.
     */
    private fun answerControlDataOffer(viewerPeerId: String, connectionId: String, remoteSdp: String) {
        closeDataPeerConnection()

        synchronized(dataIceLock) {
            activeDataViewerId = viewerPeerId
            activeDataConnectionId = connectionId
            dataRemoteDescSet = false
            pendingDataCandidates.clear()
        }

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
                    if (mediaPeerConnection == null) {
                        onIceStateChanged(newState.name.lowercase())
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
                                    handleIncomingSignal(viewerPeerId, json)
                                } catch (_: Throwable) {
                                    // Ignore non-JSON messages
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
                    synchronized(dataIceLock) {
                        dataRemoteDescSet = true
                        for (ice in pendingDataCandidates) {
                            dpc.addIceCandidate(ice)
                        }
                        pendingDataCandidates.clear()
                    }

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
     * Step 2: Android creates the video SDP Offer (H.264 / VP8 prioritized, 2K 60fps VideoTrack,
     * no audio) and trickles every IceCandidate immediately to Tesla.
     */
    private fun initiateMediaOffer(viewerPeerId: String, sessionId: String) {
        if (isDisposed.get()) return
        if (!offeredSessionIds.add(sessionId)) return

        closeMediaPeerConnection()
        resetCandidateCounters()

        synchronized(mediaIceLock) {
            activeMediaViewerId = viewerPeerId
            activeMediaSessionId = sessionId
            mediaRemoteDescSet = false
            pendingIceCandidates.clear()
            seenRemoteCandidateKeys.clear()
        }

        onStateChanged(PeerSignalingState.NEGOTIATING, "checking", null)

        val pcFactory = factory ?: return
        val mpc = pcFactory.createPeerConnection(
            buildRtcConfig(),
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate == null || isDisposed.get()) return
                    recordLocalCandidateType(candidate)

                    val candSignal = JSONObject()
                        .put("type", "ice-candidate")
                        .put("sessionId", sessionId)
                        .put(
                            "candidate",
                            JSONObject()
                                .put("candidate", candidate.sdp)
                                .put("sdpMid", candidate.sdpMid ?: "0")
                                .put("sdpMLineIndex", candidate.sdpMLineIndex)
                        )
                    sendSignalToViewer(viewerPeerId, candSignal)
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
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            if (activeMediaSessionId == sessionId) {
                                onStateChanged(PeerSignalingState.NEGOTIATING, stateName, null)
                            }
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            if (activeMediaSessionId == sessionId) {
                                closeMediaPeerConnection()
                                val relayTip = if (relayCount.get() == 0) {
                                    "Sem candidatos relay (TURN). Verifique a API Key Metered ou credenciais TURN."
                                } else {
                                    "Ligação ICE falhou (failed). A aguardar reconexão automática do Tesla…"
                                }
                                onStateChanged(PeerSignalingState.WAITING_TESLA, "failed", relayTip)
                            }
                        }
                        PeerConnection.IceConnectionState.CLOSED -> {
                            if (activeMediaSessionId == sessionId) {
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
                    val prioritizedSdp = SdpCodecHelper.preferH264AndVp8(desc.description)
                    val tunedOffer = SessionDescription(desc.type, prioritizedSdp)

                    mpc.setLocalDescription(
                        object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                val offerSignal = JSONObject()
                                    .put("type", "sdp-offer")
                                    .put("sessionId", sessionId)
                                    .put("sdp", tunedOffer.description)
                                sendSignalToViewer(viewerPeerId, offerSignal)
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

    /**
     * Step 3: Sets Tesla's SDP Answer and ONLY AFTER `onSetSuccess` flushes queued `pendingIceCandidates`.
     */
    private fun handleRemoteSdpAnswer(sessionId: String, sdp: String) {
        if (isDisposed.get()) return
        if (sessionId != activeMediaSessionId) return
        if (!answeredSessionIds.add(sessionId)) return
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
                        PeerSignalingState.WAITING_TESLA,
                        "failed",
                        "Falha SDP Answer: ${error ?: "desconhecido"}"
                    )
                }
            },
            answerDesc
        )
    }

    /**
     * Strictly queues incoming Trickle ICE candidates while `remoteDescription == null`
     * (i.e. `!mediaRemoteDescSet`) and adds them immediately only once `setRemoteDescription` succeeded.
     */
    private fun handleRemoteMediaIceCandidate(
        sessionId: String,
        candidateStr: String,
        sdpMid: String,
        sdpMLineIndex: Int
    ) {
        if (isDisposed.get()) return
        if (sessionId != activeMediaSessionId) return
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
                        "relay" -> "TURN Relay"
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
        synchronized(dataIceLock) {
            dataRemoteDescSet = false
            pendingDataCandidates.clear()
            activeDataViewerId = null
            activeDataConnectionId = null
        }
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
        synchronized(mediaIceLock) {
            mediaRemoteDescSet = false
            pendingIceCandidates.clear()
            seenRemoteCandidateKeys.clear()
            activeMediaViewerId = null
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
        closeDataPeerConnection()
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
