package com.example.webrtc

import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Native MQTT 3.1.1 over Secure WebSocket (`wss://broker.emqx.io:8084/mqtt`) signaling client.
 *
 * Topic layout isolated by the 4-digit room PIN (`tesladex/<PIN>/...`):
 * - `tesladex/<PIN>/status`       (published by Android: "online" / "offline", retain=true + LWT)
 * - `tesladex/<PIN>/viewer-ready` (subscribed by Android: Tesla viewer requests WebRTC offer)
 * - `tesladex/<PIN>/offer`        (published by Android: SDP Offer JSON)
 * - `tesladex/<PIN>/answer`       (subscribed by Android: SDP Answer JSON from Tesla)
 * - `tesladex/<PIN>/ice-sender`   (published by Android: ICE Candidate JSON)
 * - `tesladex/<PIN>/ice-viewer`   (subscribed by Android: ICE Candidate JSON from Tesla)
 *
 * Runs strictly inside `ScreenCaptureService` with 10-second MQTT PINGREQ keep-alive and
 * automatic reconnection on the exact same PIN whenever the network oscillates.
 */
class MqttSignalingClient(
    private val roomPin: String,
    private val listener: Listener
) {
    interface Listener {
        fun onMqttConnected(topicPrefix: String)
        fun onViewerReady(payload: String)
        fun onRemoteAnswer(payload: String)
        fun onRemoteIceCandidate(payload: String)
        fun onMqttDisconnected(reason: String?)
    }

    companion object {
        const val BROKER_WSS_URL = "wss://broker.emqx.io:8084/mqtt"
        private const val PING_INTERVAL_MS = 10_000L
        private const val MQTT_KEEP_ALIVE_SECONDS = 20
        private const val STALE_SOCKET_TIMEOUT_MS = 28_000L
        private const val INITIAL_RECONNECT_DELAY_MS = 2_000L
        private const val MAX_RECONNECT_DELAY_MS = 6_000L

        fun topicPrefixForPin(pin: String): String = "tesladex/${pin.ifBlank { "1234" }}"
    }

    val topicPrefix: String = topicPrefixForPin(roomPin)
    val topicStatus: String = "$topicPrefix/status"
    val topicViewerReady: String = "$topicPrefix/viewer-ready"
    val topicOffer: String = "$topicPrefix/offer"
    val topicAnswer: String = "$topicPrefix/answer"
    val topicIceSender: String = "$topicPrefix/ice-sender"
    val topicIceViewer: String = "$topicPrefix/ice-viewer"

    private val clientId = "dexlink-s26-$roomPin-${UUID.randomUUID().toString().take(8)}"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isClosed = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private val packetIdGenerator = AtomicInteger(1)
    private val reconnectAttempts = AtomicInteger(0)
    private val lastInboundTimestampMs = AtomicLong(0L)

    private val frameDecoder = MqttFrameDecoder()
    private val decoderLock = Any()

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null

    fun isConnected(): Boolean = isConnected.get() && webSocket != null

    fun connect() {
        if (isClosed.get()) return
        reconnectJob?.cancel()
        openWebSocket()
    }

    fun forceReconnect() {
        if (isClosed.get()) return
        isConnected.set(false)
        stopPingLoop()
        reconnectJob?.cancel()
        val oldSocket = webSocket
        webSocket = null
        try {
            oldSocket?.cancel()
        } catch (_: Throwable) {
            // Ignore
        }
        openWebSocket()
    }

    fun publishOffer(jsonPayload: String) {
        publish(topicOffer, jsonPayload, retain = false)
    }

    fun publishIceCandidate(jsonPayload: String) {
        publish(topicIceSender, jsonPayload, retain = false)
    }

    fun publishStatus(online: Boolean) {
        publish(topicStatus, if (online) "online" else "offline", retain = true)
    }

    fun disconnect() {
        if (!isClosed.compareAndSet(false, true)) return
        stopPingLoop()
        reconnectJob?.cancel()

        val ws = webSocket
        if (ws != null && isConnected.getAndSet(false)) {
            try {
                ws.send(MqttPacketCodec.encodePublish(topicStatus, "offline", retain = true).toByteString())
                ws.send(MqttPacketCodec.encodeDisconnect().toByteString())
            } catch (_: Throwable) {
                // Best-effort offline status & MQTT DISCONNECT
            }
        }
        webSocket = null
        try {
            ws?.close(1000, "DeXLink stopped")
        } catch (_: Throwable) {
            // Ignore
        }
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
        scope.cancel()
    }

    private fun openWebSocket() {
        if (isClosed.get()) return
        synchronized(decoderLock) {
            frameDecoder.reset()
        }

        val request = Request.Builder()
            .url(BROKER_WSS_URL)
            .header("Sec-WebSocket-Protocol", "mqtt")
            .build()

        webSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (isClosed.get() || webSocket !== ws) return
                    lastInboundTimestampMs.set(System.currentTimeMillis())
                    val connectPacket = MqttPacketCodec.encodeConnect(
                        clientId = clientId,
                        keepAliveSeconds = MQTT_KEEP_ALIVE_SECONDS,
                        willTopic = topicStatus,
                        willMessage = "offline",
                        willRetain = true
                    )
                    ws.send(connectPacket.toByteString())
                }

                override fun onMessage(ws: WebSocket, bytes: ByteString) {
                    if (isClosed.get() || webSocket !== ws) return
                    lastInboundTimestampMs.set(System.currentTimeMillis())
                    val packets = synchronized(decoderLock) {
                        frameDecoder.feed(bytes.toByteArray())
                    }
                    for (packet in packets) {
                        handleIncomingPacket(ws, packet)
                    }
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    if (webSocket !== ws) return
                    handleSocketDropped("MQTT encerrado ($code)")
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== ws) return
                    handleSocketDropped(t.localizedMessage ?: "Falha na ligação MQTT WSS")
                }
            }
        )
    }

    private fun handleIncomingPacket(ws: WebSocket, packet: MqttIncomingPacket) {
        when (packet) {
            is MqttIncomingPacket.ConnAck -> {
                if (packet.returnCode == 0) {
                    reconnectAttempts.set(0)
                    isConnected.set(true)
                    val subscribeId = nextPacketId()
                    val subPacket = MqttPacketCodec.encodeSubscribe(
                        packetId = subscribeId,
                        topics = listOf(topicViewerReady, topicAnswer, topicIceViewer),
                        qos = 0
                    )
                    ws.send(subPacket.toByteString())
                    ws.send(
                        MqttPacketCodec.encodePublish(
                            topic = topicStatus,
                            payload = "online",
                            retain = true
                        ).toByteString()
                    )
                    startPingLoop(ws)
                    listener.onMqttConnected(topicPrefix)
                } else {
                    handleSocketDropped("MQTT CONNACK recusado (código ${packet.returnCode})")
                }
            }
            is MqttIncomingPacket.Publish -> {
                if (packet.qos == 1 && packet.packetId != null) {
                    ws.send(MqttPacketCodec.encodePubAck(packet.packetId).toByteString())
                }
                when (packet.topic) {
                    topicViewerReady -> listener.onViewerReady(packet.payload)
                    topicAnswer -> listener.onRemoteAnswer(packet.payload)
                    topicIceViewer -> listener.onRemoteIceCandidate(packet.payload)
                }
            }
            is MqttIncomingPacket.SubAck,
            is MqttIncomingPacket.PingResp,
            is MqttIncomingPacket.Other -> Unit
        }
    }

    private fun publish(topic: String, payload: String, retain: Boolean) {
        if (isClosed.get()) return
        val ws = webSocket
        if (ws == null || !isConnected.get()) {
            scheduleReconnect()
            return
        }
        val packet = MqttPacketCodec.encodePublish(topic, payload, retain)
        val sent = try {
            ws.send(packet.toByteString())
        } catch (_: Throwable) {
            false
        }
        if (!sent) {
            handleSocketDropped("Socket MQTT indisponível")
        }
    }

    private fun startPingLoop(activeWs: WebSocket) {
        stopPingLoop()
        pingJob = scope.launch {
            while (isActive && !isClosed.get() && webSocket === activeWs) {
                delay(PING_INTERVAL_MS)
                if (!isConnected.get() || webSocket !== activeWs) break

                val idleMs = System.currentTimeMillis() - lastInboundTimestampMs.get()
                if (idleMs > STALE_SOCKET_TIMEOUT_MS) {
                    handleSocketDropped("Timeout MQTT PINGRESP")
                    break
                }

                val sent = try {
                    activeWs.send(MqttPacketCodec.encodePingReq().toByteString())
                } catch (_: Throwable) {
                    false
                }
                if (!sent) {
                    handleSocketDropped("Falha ao enviar MQTT PINGREQ")
                    break
                }
            }
        }
    }

    private fun stopPingLoop() {
        pingJob?.cancel()
        pingJob = null
    }

    private fun handleSocketDropped(reason: String?) {
        val wasConnected = isConnected.getAndSet(false)
        stopPingLoop()
        val oldSocket = webSocket
        webSocket = null
        try {
            oldSocket?.cancel()
        } catch (_: Throwable) {
            // Ignore
        }
        if (!isClosed.get()) {
            if (wasConnected) {
                listener.onMqttDisconnected(reason)
            }
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (isClosed.get()) return
        if (reconnectJob?.isActive == true) return
        val attempt = reconnectAttempts.incrementAndGet()
        val delayMs = (INITIAL_RECONNECT_DELAY_MS * attempt).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!isClosed.get()) {
                openWebSocket()
            }
        }
    }

    private fun nextPacketId(): Int {
        val next = packetIdGenerator.getAndIncrement()
        return if (next in 1..65535) {
            next
        } else {
            packetIdGenerator.set(2)
            1
        }
    }
}
