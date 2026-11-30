package com.example.webrtc

import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.IceCandidate

/**
 * Native PeerJS 1.5.x WebSocket signaling client connecting directly to 0.peerjs.com:443 (WSS).
 * Supports BOTH PeerJS DataConnection ("data") and MediaConnection ("media") signaling so:
 * 1) Tesla opens a PeerJS DataConnection and sends `{ type: 'viewer-ready', viewerId }`
 * 2) Android immediately initiates the WebRTC Media Offer carrying the 2K 60fps Samsung DeX VideoTrack
 * 3) Trickle ICE candidates are routed independently by connectionId and payload type ("data" / "media").
 */
class PeerJsSignalingClient(
    private val peerId: String,
    private val listener: Listener
) {

    interface Listener {
        fun onRegistered(peerId: String)
        fun onIncomingDataOffer(viewerPeerId: String, connectionId: String, sdp: String)
        fun onIncomingMediaOffer(viewerPeerId: String, connectionId: String, sdp: String)
        fun onRemoteAnswer(viewerPeerId: String, connectionId: String, payloadType: String, sdp: String)
        fun onRemoteCandidate(
            viewerPeerId: String,
            connectionId: String,
            payloadType: String,
            candidate: String,
            sdpMid: String,
            sdpMLineIndex: Int
        )
        fun onRemotePeerLeft(viewerPeerId: String)
        fun onSignalingDisconnected(reason: String?)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val isActiveClient = AtomicBoolean(false)
    private val isSocketOpen = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private val token: String = UUID.randomUUID().toString().replace("-", "").take(16)

    fun connect() {
        isActiveClient.set(true)
        openSocket()
    }

    fun disconnect() {
        isActiveClient.set(false)
        isSocketOpen.set(false)
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        webSocket?.close(1000, "Sender stopped")
        webSocket = null
        scope.cancel()
        client.dispatcher.executorService.shutdown()
    }

    fun sendDataAnswer(
        dstViewerId: String,
        connectionId: String,
        sdp: String
    ) {
        val msg = JSONObject()
            .put("type", "ANSWER")
            .put("dst", dstViewerId)
            .put(
                "payload",
                JSONObject()
                    .put("type", "data")
                    .put("connectionId", connectionId)
                    .put("browser", "Android-WebRTC")
                    .put(
                        "sdp",
                        JSONObject()
                            .put("type", "answer")
                            .put("sdp", sdp)
                    )
            )
        sendJson(msg)
    }

    fun sendMediaOffer(
        dstViewerId: String,
        connectionId: String,
        sdp: String,
        width: Int,
        height: Int,
        fps: Int
    ) {
        val msg = JSONObject()
            .put("type", "OFFER")
            .put("dst", dstViewerId)
            .put(
                "payload",
                JSONObject()
                    .put("type", "media")
                    .put("connectionId", connectionId)
                    .put("browser", "Android-WebRTC")
                    .put(
                        "metadata",
                        JSONObject()
                            .put("width", width)
                            .put("height", height)
                            .put("fps", fps)
                    )
                    .put(
                        "sdp",
                        JSONObject()
                            .put("type", "offer")
                            .put("sdp", sdp)
                    )
            )
        sendJson(msg)
    }

    fun sendMediaAnswer(
        dstViewerId: String,
        connectionId: String,
        sdp: String
    ) {
        val msg = JSONObject()
            .put("type", "ANSWER")
            .put("dst", dstViewerId)
            .put(
                "payload",
                JSONObject()
                    .put("type", "media")
                    .put("connectionId", connectionId)
                    .put("browser", "Android-WebRTC")
                    .put(
                        "sdp",
                        JSONObject()
                            .put("type", "answer")
                            .put("sdp", sdp)
                    )
            )
        sendJson(msg)
    }

    fun sendIceCandidate(
        dstViewerId: String,
        connectionId: String,
        payloadType: String,
        candidate: IceCandidate
    ) {
        val msg = JSONObject()
            .put("type", "CANDIDATE")
            .put("dst", dstViewerId)
            .put(
                "payload",
                JSONObject()
                    .put("type", payloadType)
                    .put("connectionId", connectionId)
                    .put(
                        "candidate",
                        JSONObject()
                            .put("candidate", candidate.sdp)
                            .put("sdpMid", candidate.sdpMid ?: "0")
                            .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    )
            )
        sendJson(msg)
    }

    private fun openSocket() {
        if (!isActiveClient.get()) return
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        webSocket?.cancel()
        webSocket = null
        isSocketOpen.set(false)

        val url = "wss://0.peerjs.com:443/peerjs?key=peerjs&id=$peerId&token=$token"
        val request = Request.Builder().url(url).build()

        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (!isActiveClient.get()) {
                        ws.close(1000, "Stopped")
                        return
                    }
                    isSocketOpen.set(true)
                    reconnectAttempt = 0
                    startHeartbeatLoop()
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    handlePeerJsMessage(text)
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    isSocketOpen.set(false)
                    ws.close(1000, null)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    isSocketOpen.set(false)
                    if (isActiveClient.get()) {
                        listener.onSignalingDisconnected(reason.ifBlank { null })
                        scheduleReconnect()
                    }
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    isSocketOpen.set(false)
                    if (isActiveClient.get()) {
                        listener.onSignalingDisconnected(t.localizedMessage)
                        scheduleReconnect()
                    }
                }
            }
        )
    }

    private fun handlePeerJsMessage(rawJson: String) {
        try {
            val json = JSONObject(rawJson)
            val type = json.optString("type")
            val src = json.optString("src")
            val payload = json.optJSONObject("payload")

            when (type) {
                "OPEN" -> listener.onRegistered(peerId)
                "ID-TAKEN" -> {
                    listener.onSignalingDisconnected("ID $peerId em uso, a reconectar…")
                    webSocket?.close(1000, "Retry ID")
                    scheduleReconnect(2000L)
                }
                "ERROR" -> {
                    val errMsg = payload?.optString("msg") ?: "Erro PeerJS"
                    listener.onSignalingDisconnected(errMsg)
                }
                "OFFER" -> {
                    if (src.isBlank() || payload == null) return
                    val offerType = payload.optString("type")
                    val connectionId = payload.optString("connectionId")
                    val sdp = payload.optJSONObject("sdp")?.optString("sdp").orEmpty()
                    if (sdp.isBlank()) return

                    if (offerType == "data") {
                        listener.onIncomingDataOffer(src, connectionId, sdp)
                    } else if (offerType == "media") {
                        listener.onIncomingMediaOffer(src, connectionId, sdp)
                    }
                }
                "ANSWER" -> {
                    if (src.isBlank() || payload == null) return
                    val payloadType = payload.optString("type", "media")
                    val connectionId = payload.optString("connectionId")
                    val sdp = payload.optJSONObject("sdp")?.optString("sdp").orEmpty()
                    if (sdp.isNotBlank()) {
                        listener.onRemoteAnswer(src, connectionId, payloadType, sdp)
                    }
                }
                "CANDIDATE" -> {
                    if (src.isBlank() || payload == null) return
                    val payloadType = payload.optString("type", "")
                    val connectionId = payload.optString("connectionId")
                    val candObj = payload.optJSONObject("candidate") ?: return
                    val candStr = candObj.optString("candidate")
                    if (candStr.isNotBlank()) {
                        listener.onRemoteCandidate(
                            viewerPeerId = src,
                            connectionId = connectionId,
                            payloadType = payloadType,
                            candidate = candStr,
                            sdpMid = candObj.optString("sdpMid", "0"),
                            sdpMLineIndex = candObj.optInt("sdpMLineIndex", 0)
                        )
                    }
                }
                "LEAVE", "EXPIRE" -> {
                    if (src.isNotBlank()) {
                        listener.onRemotePeerLeft(src)
                    }
                }
            }
        } catch (_: Throwable) {
            // Ignore malformed PeerJS control message
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && isActiveClient.get() && isSocketOpen.get()) {
                delay(20_000L)
                sendJson(JSONObject().put("type", "HEARTBEAT"))
            }
        }
    }

    private fun scheduleReconnect(overrideDelayMs: Long? = null) {
        if (!isActiveClient.get()) return
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        val delayMs = overrideDelayMs ?: (1000L * (1 shl reconnectAttempt.coerceAtMost(3))).coerceAtMost(5000L)
        reconnectAttempt += 1
        reconnectJob = scope.launch {
            delay(delayMs)
            if (isActiveClient.get()) {
                openSocket()
            }
        }
    }

    private fun sendJson(json: JSONObject) {
        if (isSocketOpen.get()) {
            webSocket?.send(json.toString())
        }
    }
}
