package com.example.server

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

data class BroadcastResult(
    val sentCount: Int,
    val droppedCount: Int,
    val bytesDispatched: Long
)

/**
 * Embedded Ktor Netty HTTP/HTTPS + WebSocket server running directly inside ScreenCaptureService.
 * Serves /assets/web static files on 0.0.0.0:8080 (and optionally 0.0.0.0:8443 via PKCS12)
 * and streams zero-queue JPEG binary frames to connected Tesla Model 3 browser clients.
 */
class LocalStreamServer(
    private val context: Context,
    private val requiredPin: String,
    private val initialWidth: Int,
    private val initialHeight: Int,
    private val initialQuality: Int,
    private val onViewerCountChanged: (Int) -> Unit
) {

    companion object {
        const val HTTP_PORT = 8080
        const val HTTPS_PORT = 8443
    }

    private class ViewerClient(
        val session: DefaultWebSocketServerSession,
        val isSending: AtomicBoolean = AtomicBoolean(false)
    )

    private val clients = CopyOnWriteArrayList<ViewerClient>()
    private val currentQuality = AtomicInteger(initialQuality)

    private var engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null
    var isHttpsEnabled: Boolean = false
        private set

    fun start(hotspotIp: String?) {
        stop()

        val tlsMaterial = LocalKeyStoreManager.loadOrCreate(context, hotspotIp)
        isHttpsEnabled = tlsMaterial != null

        val server = createEmbeddedServer(tlsMaterial)
        try {
            server.start(wait = false)
            engine = server
        } catch (_: Throwable) {
            // If optional SSL connector fails on a specific device, fall back cleanly to HTTP 8080
            isHttpsEnabled = false
            val httpOnly = createEmbeddedServer(null)
            httpOnly.start(wait = false)
            engine = httpOnly
        }
    }

    private fun createEmbeddedServer(
        tlsMaterial: LocalTlsMaterial?
    ): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
        return embeddedServer(
            factory = Netty,
            configure = {
                connector {
                    host = "0.0.0.0"
                    port = HTTP_PORT
                }
                if (tlsMaterial != null) {
                    sslConnector(
                        keyStore = tlsMaterial.keyStore,
                        keyAlias = tlsMaterial.keyAlias,
                        keyStorePassword = { tlsMaterial.password },
                        privateKeyPassword = { tlsMaterial.password }
                    ) {
                        host = "0.0.0.0"
                        port = HTTPS_PORT
                    }
                }
            }
        ) {
            install(WebSockets) {
                // Keep Tesla Chromium WebSocket alive with 15s protocol ping/pong
                pingPeriod = 15.seconds
                timeout = 30.seconds
                maxFrameSize = 8L * 1024L * 1024L
                masking = false
            }

            routing {
                get("/") {
                    serveAsset(call, "web/index.html", ContentType.Text.Html)
                }
                get("/index.html") {
                    serveAsset(call, "web/index.html", ContentType.Text.Html)
                }
                get("/app.js") {
                    serveAsset(call, "web/app.js", ContentType.Application.JavaScript)
                }
                get("/styles.css") {
                    serveAsset(call, "web/styles.css", ContentType.Text.CSS)
                }
                get("/api/info") {
                    val info = JSONObject()
                        .put("pinRequired", requiredPin.isNotBlank())
                        .put("width", initialWidth)
                        .put("height", initialHeight)
                        .put("quality", currentQuality.get())
                        .put("viewers", clients.size)
                        .toString()
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondText(info, ContentType.Application.Json)
                }

                webSocket("/ws") {
                    handleWebSocketSession(this)
                }
                webSocket("/") {
                    handleWebSocketSession(this)
                }
            }
        }
    }

    private suspend fun serveAsset(
        call: io.ktor.server.application.ApplicationCall,
        assetPath: String,
        contentType: ContentType
    ) {
        try {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondBytes(bytes, contentType)
        } catch (_: Throwable) {
            call.respondText("Asset not found", status = HttpStatusCode.NotFound)
        }
    }

    private suspend fun handleWebSocketSession(session: DefaultWebSocketServerSession) {
        val providedPin = session.call.request.queryParameters["pin"].orEmpty().trim()
        if (requiredPin.isNotBlank() && providedPin != requiredPin) {
            session.close(CloseReason(4001.toShort(), "Invalid PIN"))
            return
        }

        val client = ViewerClient(session)
        clients.add(client)
        onViewerCountChanged(clients.size)

        try {
            val metaMsg = JSONObject()
                .put("type", "server_meta")
                .put("width", initialWidth)
                .put("height", initialHeight)
                .put("quality", currentQuality.get())
                .toString()
            session.send(Frame.Text(metaMsg))

            for (frame in session.incoming) {
                if (frame is Frame.Text) {
                    handleClientControlJson(session, frame.readText())
                }
            }
        } catch (_: Throwable) {
            // Client disconnected or network changed
        } finally {
            clients.remove(client)
            onViewerCountChanged(clients.size)
        }
    }

    private suspend fun handleClientControlJson(
        session: DefaultWebSocketServerSession,
        rawText: String
    ) {
        try {
            val json = JSONObject(rawText)
            if (json.optString("type") == "ping") {
                val pong = JSONObject()
                    .put("type", "pong")
                    .put("ts", json.optDouble("ts", 0.0))
                    .toString()
                session.send(Frame.Text(pong))
            }
        } catch (_: Throwable) {
            // Ignore malformed control payload
        }
    }

    fun hasActiveViewers(): Boolean = clients.isNotEmpty()

    fun updateQualityMeta(quality: Int) {
        currentQuality.set(quality)
    }

    /**
     * Zero-queue binary JPEG frame broadcast:
     * If a viewer still has an in-flight frame send, drops immediately rather than buffering.
     */
    suspend fun broadcastFrame(jpegBytes: ByteArray): BroadcastResult {
        if (clients.isEmpty()) {
            return BroadcastResult(0, 0, 0L)
        }

        var sent = 0
        var dropped = 0
        var totalBytes = 0L

        for (client in clients) {
            if (!client.isSending.compareAndSet(false, true)) {
                dropped += 1
                continue
            }
            try {
                val ok = withTimeoutOrNull(180L) {
                    client.session.send(Frame.Binary(fin = true, data = jpegBytes))
                    true
                } ?: false

                if (ok) {
                    sent += 1
                    totalBytes += jpegBytes.size.toLong()
                } else {
                    dropped += 1
                }
            } catch (_: Throwable) {
                dropped += 1
                clients.remove(client)
                onViewerCountChanged(clients.size)
            } finally {
                client.isSending.set(false)
            }
        }

        return BroadcastResult(sent, dropped, totalBytes)
    }

    fun stop() {
        clients.clear()
        onViewerCountChanged(0)
        try {
            engine?.stop(gracePeriodMillis = 250L, timeoutMillis = 1000L)
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            engine = null
            isHttpsEnabled = false
        }
    }
}
