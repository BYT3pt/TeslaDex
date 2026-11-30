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
 * Native PeerJS 1.5.x WebSocket signaling client running inside ScreenCaptureService (ForegroundService).
 * Maintains a 10-second WebSocket ping + PeerJS JSON HEARTBEAT keep-alive and auto-reconnects
 * seamlessly on the exact same peerId/PIN whenever the mobile network oscillates.
 */
class PeerJsSignalingClient(
    private val peerId: String,
    private val listener: Listener
) {

    companion object {
        const val DEXLINK_SIGNAL_TYPE = "dexlink-signal"
        const val DEXLINK_SIGNAL_CONN_ID = "dexlink-sig"
        private const val HEARTBEAT_INTERVAL_MS = 10_000L
        private const val RECONNECT_BASE_DELAY_MS = 1_500L
        private const val RECONNECT_MAX_DELAY_MS = 3_000L
    }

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
        fun onDexLinkSignal(viewerPeerId: String, signal: JSONObject)
        fun onRemotePeerLeft(viewerPeerId: String)
        fun onSignalingDisconnected(reason: String?)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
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

    fun isConnected(): Boolean = isActiveClient.get() && isSocketOpen.get()

    fun connect() {
        isActiveClient.set(true)
        openSocket()
    }

    /**
     * Re-establishes the PeerJS WebSocket immediately on the exact same peerId/PIN
     * without requiring the user to restart the service or change the PIN.
     */
    fun forceReconnect() {
        if (!isActiveClient.get()) return
        reconnectAttempt = 0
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

    fun sendDexLinkSignal(
        dstViewerId: String,
        signal: JSONObject
    ) {
        val msg = JSONObject()
            .put("type", "CANDIDATE")
            .put("dst", dstViewerId)
            .put(
                "payload",
                JSONObject()
                    .put("type", DEXLINK_SIGNAL_TYPE)
                    .put("connectionId", DEXLINK_SIGNAL_CONN_ID)
                    .put("signal", signal)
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
                    if (!isActiveClient.get() || webSocket !== ws) {
                        ws.close(1000, "Superseded")
                        return
                    }
                    isSocketOpen.set(true)
                    reconnectAttempt = 0
                    startHeartbeatLoop()
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (webSocket !== ws) return
                    handlePeerJsMessage(text)
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    if (webSocket !== ws) return
                    isSocketOpen.set(false)
                    ws.close(1000, null)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    if (webSocket !== ws) return
                    isSocketOpen.set(false)
                    if (isActiveClient.get()) {
                        listener.onSignalingDisconnected(reason.ifBlank { null })
                        scheduleReconnect()
                    }
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== ws) return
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
                    isSocketOpen.set(false)
                    webSocket?.close(1000, "Retry ID")
                    scheduleReconnect(2000L)
                }
                "ERROR" -> {
                    val errMsg = payload?.optString("msg") ?: "Erro PeerJS"
                    listener.onSignalingDisconnected(errMsg)
                    scheduleReconnect(2500L)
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
                    if (payloadType == DEXLINK_SIGNAL_TYPE) {
                        val signal = payload.optJSONObject("signal")
                        if (signal != null) {
                            listener.onDexLinkSignal(src, signal)
                        }
                        return
                    }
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
                delay(HEARTBEAT_INTERVAL_MS)
                if (isActiveClient.get() && isSocketOpen.get()) {
                    sendJson(JSONObject().put("type", "HEARTBEAT"))
                }
            }
        }
    }

    private fun scheduleReconnect(overrideDelayMs: Long? = null) {
        if (!isActiveClient.get()) return
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        val delayMs = overrideDelayMs ?: (RECONNECT_BASE_DELAY_MS + reconnectAttempt * 500L)
            .coerceAtMost(RECONNECT_MAX_DELAY_MS)
        reconnectAttempt += 1
        reconnectJob = scope.launch {
            delay(delayMs)
            if (isActiveClient.get()) {
                openSocket()
            }
        }
    }

    private fun sendJson(json: JSONObject) {
        if (!isSocketOpen.get()) {
            if (isActiveClient.get() && reconnectJob?.isActive != true) {
                scheduleReconnect(1000L)
            }
            return
        }
        val sent = webSocket?.send(json.toString()) ?: false
        if (!sent && isActiveClient.get()) {
            isSocketOpen.set(false)
            scheduleReconnect(1000L)
        }
    }
}
