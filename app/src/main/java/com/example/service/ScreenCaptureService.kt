package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.model.ConnectionState
import com.example.model.ResolutionPreset
import com.example.model.StreamTelemetry
import java.io.ByteArrayOutputStream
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.action.START_CAPTURE"
        const val ACTION_STOP = "com.example.action.STOP_CAPTURE"
        const val ACTION_UPDATE_QUALITY = "com.example.action.UPDATE_QUALITY"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_WSS_URL = "extra_wss_url"
        const val EXTRA_ROOM_PIN = "extra_room_pin"
        const val EXTRA_RESOLUTION = "extra_resolution"
        const val EXTRA_JPEG_QUALITY = "extra_jpeg_quality"
        const val EXTRA_DISPLAY_ID = "extra_display_id"

        private const val NOTIFICATION_CHANNEL_ID = "dexlink_capture_channel"
        private const val NOTIFICATION_ID = 4201
        private const val MAX_OKHTTP_QUEUE_BYTES = 128L * 1024L

        private val _telemetry = MutableStateFlow(StreamTelemetry())
        val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            wssUrl: String,
            roomPin: String,
            resolution: ResolutionPreset,
            jpegQuality: Int,
            displayId: Int
        ): Intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_WSS_URL, wssUrl)
            putExtra(EXTRA_ROOM_PIN, roomPin)
            putExtra(EXTRA_RESOLUTION, resolution.name)
            putExtra(EXTRA_JPEG_QUALITY, jpegQuality.coerceIn(60, 90))
            putExtra(EXTRA_DISPLAY_ID, displayId)
        }

        fun createStopIntent(context: Context): Intent =
            Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }

        fun createUpdateQualityIntent(context: Context, quality: Int): Intent =
            Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_UPDATE_QUALITY
                putExtra(EXTRA_JPEG_QUALITY, quality.coerceIn(60, 90))
            }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    @Volatile
    private var webSocket: WebSocket? = null

    private val isRunning = AtomicBoolean(false)
    private val isSocketOpen = AtomicBoolean(false)
    private val isSending = AtomicBoolean(false)
    private val jpegQuality = AtomicInteger(80)

    // Live frame counters
    private val sentFramesTotal = AtomicLong(0L)
    private val droppedFramesTotal = AtomicLong(0L)
    private val sentFramesWindow = AtomicInteger(0)
    private val sentBytesWindow = AtomicLong(0L)

    // Reusable encode buffers (touched exclusively inside the guarded encode section)
    private var paddedBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private var cropCanvas: Canvas? = null
    private val jpegOutStream = ByteArrayOutputStream(256 * 1024)

    // Active session config
    private var activeWssUrl: String = ""
    private var activeRoomPin: String = ""
    private var activeResolution: ResolutionPreset = ResolutionPreset.QHD_2K
    private var activeDisplayId: Int = Display.DEFAULT_DISPLAY

    private var telemetryJob: Job? = null
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStartCapture(intent)
            ACTION_UPDATE_QUALITY -> {
                val updated = intent.getIntExtra(EXTRA_JPEG_QUALITY, 80).coerceIn(60, 90)
                jpegQuality.set(updated)
                _telemetry.update { it.copy(activeQuality = updated) }
                sendSenderMetadata()
            }
            ACTION_STOP -> stopStreamingAndSelf()
        }
        return START_NOT_STICKY
    }

    private fun handleStartCapture(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        val wssUrl = intent.getStringExtra(EXTRA_WSS_URL).orEmpty().trim()
        val roomPin = intent.getStringExtra(EXTRA_ROOM_PIN).orEmpty().trim()
        val resolution = ResolutionPreset.fromName(intent.getStringExtra(EXTRA_RESOLUTION))
        val quality = intent.getIntExtra(EXTRA_JPEG_QUALITY, 80).coerceIn(60, 90)
        val displayId = intent.getIntExtra(EXTRA_DISPLAY_ID, Display.DEFAULT_DISPLAY)

        if (resultData == null || wssUrl.isBlank() || roomPin.isBlank()) {
            _telemetry.value = StreamTelemetry(
                state = ConnectionState.ERROR,
                errorMessage = "Configuração de captura inválida."
            )
            stopSelf()
            return
        }

        // Clean any prior capture session before starting a new one
        releaseCaptureResources()

        activeWssUrl = wssUrl
        activeRoomPin = roomPin
        activeResolution = resolution
        activeDisplayId = displayId
        jpegQuality.set(quality)
        sentFramesTotal.set(0L)
        droppedFramesTotal.set(0L)
        sentFramesWindow.set(0)
        sentBytesWindow.set(0L)
        isSending.set(false)
        isRunning.set(true)
        reconnectAttempt = 0

        createNotificationChannel()
        val initialNotification = buildNotification("A ligar ao Relay (${resolution.shortLabel})…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        _telemetry.value = StreamTelemetry(
            state = ConnectionState.CONNECTING,
            activeDisplayId = displayId,
            activeResolution = resolution,
            activeQuality = quality
        )

        try {
            startMediaProjectionPipeline(resultCode, resultData, displayId, resolution)
            connectWebSocket()
            startTelemetryLoop()
        } catch (t: Throwable) {
            _telemetry.value = StreamTelemetry(
                state = ConnectionState.ERROR,
                errorMessage = t.localizedMessage ?: "Falha ao iniciar MediaProjection."
            )
            stopStreamingAndSelf()
        }
    }

    private fun startMediaProjectionPipeline(
        resultCode: Int,
        resultData: Intent,
        displayId: Int,
        resolution: ResolutionPreset
    ) {
        val thread = HandlerThread("DeXCaptureThread").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("MediaProjection não autorizado.")
        mediaProjection = projection

        // Mandatory on Android 14+ (API 34+) BEFORE calling createVirtualDisplay
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (isRunning.get()) {
                    stopStreamingAndSelf()
                }
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                if (!isVisible && isRunning.get()) {
                    _telemetry.update {
                        it.copy(
                            errorMessage = "Janela oculta ou modo 'Uma única aplicação' detetado. Escolha 'Ecrã inteiro' no diálogo do Android para o Samsung DeX."
                        )
                    }
                } else if (isVisible && isRunning.get()) {
                    _telemetry.update { it.copy(errorMessage = null) }
                }
            }
        }
        mediaProjectionCallback = callback
        projection.registerCallback(callback, handler)

        val targetDpi = resolveDisplayDensityDpi(displayId)
        val width = resolution.width
        val height = resolution.height

        // PixelFormat.RGBA_8888 with maxImages = 2 for minimal buffer latency
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            onFrameAvailable(r, width, height)
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "DeXLink_Display_$displayId",
            width,
            height,
            targetDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun resolveDisplayDensityDpi(displayId: Int): Int {
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val targetDisplay = displayManager.getDisplay(displayId)
            ?: displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        if (targetDisplay != null) {
            @Suppress("DEPRECATION")
            targetDisplay.getRealMetrics(metrics)
            if (metrics.densityDpi > 0) return metrics.densityDpi
        }
        return resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_XHIGH)
    }

    private fun onFrameAvailable(reader: ImageReader, targetWidth: Int, targetHeight: Int) {
        val image: Image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return

        val socket = webSocket
        val queueBusy = socket == null || !isSocketOpen.get() || socket.queueSize() > MAX_OKHTTP_QUEUE_BYTES

        // DROP-FRAME GATE: If previous encode/WebSocket dispatch is still running or socket queue has backlog,
        // drop immediately to keep 60 FPS fluid and prevent thermal throttling on S26 Ultra.
        if (queueBusy || !isSending.compareAndSet(false, true)) {
            image.close()
            droppedFramesTotal.incrementAndGet()
            return
        }

        val frameBitmap: Bitmap? = try {
            extractBitmapFromImage(image, targetWidth, targetHeight)
        } catch (_: Throwable) {
            null
        } finally {
            // Release ImageReader buffer immediately so compositor never stalls
            image.close()
        }

        if (frameBitmap == null) {
            isSending.set(false)
            droppedFramesTotal.incrementAndGet()
            return
        }

        // Compress to JPEG and dispatch binary frame on Dispatchers.Default
        serviceScope.launch(Dispatchers.Default) {
            try {
                val activeSocket = webSocket
                if (!isRunning.get() || activeSocket == null || !isSocketOpen.get()) {
                    droppedFramesTotal.incrementAndGet()
                    return@launch
                }

                jpegOutStream.reset()
                val quality = jpegQuality.get().coerceIn(60, 90)
                val compressed = frameBitmap.compress(
                    Bitmap.CompressFormat.JPEG,
                    quality,
                    jpegOutStream
                )

                if (!compressed) {
                    droppedFramesTotal.incrementAndGet()
                    return@launch
                }

                val jpegBytes = jpegOutStream.toByteArray()
                val payload = jpegBytes.toByteString(0, jpegBytes.size)
                val accepted = activeSocket.send(payload)
                if (accepted) {
                    sentFramesTotal.incrementAndGet()
                    sentFramesWindow.incrementAndGet()
                    sentBytesWindow.addAndGet(jpegBytes.size.toLong())
                } else {
                    droppedFramesTotal.incrementAndGet()
                }
            } catch (_: Throwable) {
                droppedFramesTotal.incrementAndGet()
            } finally {
                isSending.set(false)
            }
        }
    }

    /**
     * Converts RGBA_8888 ImageReader plane into an exact-dimension Bitmap,
     * properly stripping GPU rowStride padding and reusing buffers to avoid GC pauses.
     */
    private fun extractBitmapFromImage(image: Image, width: Int, height: Int): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + if (pixelStride > 0) rowPadding / pixelStride else 0

        var rawBmp = paddedBitmap
        if (rawBmp == null || rawBmp.width != paddedWidth || rawBmp.height != height || rawBmp.isRecycled) {
            rawBmp?.recycle()
            rawBmp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            paddedBitmap = rawBmp
        }

        buffer.rewind()
        rawBmp.copyPixelsFromBuffer(buffer)

        if (paddedWidth == width) {
            return rawBmp
        }

        var exactBmp = croppedBitmap
        if (exactBmp == null || exactBmp.width != width || exactBmp.height != height || exactBmp.isRecycled) {
            exactBmp?.recycle()
            exactBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            croppedBitmap = exactBmp
            cropCanvas = Canvas(exactBmp)
        }

        val srcRect = Rect(0, 0, width, height)
        val dstRect = Rect(0, 0, width, height)
        cropCanvas?.drawBitmap(rawBmp, srcRect, dstRect, null)
        return exactBmp
    }

    private fun buildSenderSocketUrl(): String {
        val sanitized = activeWssUrl.trim().trimEnd('/')
        val baseUri = Uri.parse(sanitized)
        return baseUri.buildUpon()
            .appendQueryParameter("role", "sender")
            .appendQueryParameter("room", activeRoomPin)
            .build()
            .toString()
    }

    private fun connectWebSocket() {
        if (!isRunning.get()) return

        reconnectJob?.cancel()
        pingJob?.cancel()
        webSocket?.cancel()
        webSocket = null
        isSocketOpen.set(false)

        val wsUrl = buildSenderSocketUrl()
        val request = Request.Builder().url(wsUrl).build()

        webSocket = okHttpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (!isRunning.get()) {
                        ws.close(1000, "Stopped")
                        return
                    }
                    reconnectAttempt = 0
                    isSocketOpen.set(true)
                    _telemetry.update {
                        it.copy(
                            state = ConnectionState.STREAMING,
                            errorMessage = null
                        )
                    }
                    sendSenderMetadata()
                    startPingLoop()
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    handleControlMessage(text)
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    isSocketOpen.set(false)
                    ws.close(1000, null)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    isSocketOpen.set(false)
                    if (isRunning.get()) {
                        if (code == 4001) {
                            _telemetry.update {
                                it.copy(
                                    state = ConnectionState.ERROR,
                                    errorMessage = "PIN rejeitado pelo servidor Relay."
                                )
                            }
                            stopStreamingAndSelf()
                        } else {
                            scheduleReconnect()
                        }
                    }
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    isSocketOpen.set(false)
                    if (isRunning.get()) {
                        _telemetry.update {
                            it.copy(
                                state = ConnectionState.RECONNECTING,
                                errorMessage = t.localizedMessage
                            )
                        }
                        scheduleReconnect()
                    }
                }
            }
        )
    }

    private fun handleControlMessage(rawJson: String) {
        try {
            val json = JSONObject(rawJson)
            when (json.optString("type")) {
                "pong" -> {
                    val sentTs = json.optLong("ts", -1L)
                    if (sentTs > 0L) {
                        val rtt = (SystemClock.elapsedRealtime() - sentTs).coerceAtLeast(1L).toInt()
                        _telemetry.update { it.copy(latencyMs = rtt) }
                    }
                }
                "room_status" -> {
                    val viewers = json.optInt("viewerCount", 0)
                    _telemetry.update { it.copy(viewerCount = viewers) }
                }
            }
        } catch (_: Throwable) {
            // Ignore malformed control payload
        }
    }

    private fun sendSenderMetadata() {
        val socket = webSocket ?: return
        if (!isSocketOpen.get()) return
        val payload = JSONObject()
            .put("type", "sender_meta")
            .put("width", activeResolution.width)
            .put("height", activeResolution.height)
            .put("quality", jpegQuality.get())
            .toString()
        socket.send(payload)
    }

    private fun startPingLoop() {
        pingJob?.cancel()
        pingJob = serviceScope.launch {
            while (isActive && isRunning.get() && isSocketOpen.get()) {
                val pingMsg = JSONObject()
                    .put("type", "ping")
                    .put("ts", SystemClock.elapsedRealtime())
                    .toString()
                webSocket?.send(pingMsg)
                delay(2000L)
            }
        }
    }

    private fun scheduleReconnect() {
        if (!isRunning.get()) return
        pingJob?.cancel()
        reconnectJob?.cancel()
        _telemetry.update { it.copy(state = ConnectionState.RECONNECTING) }
        val delayMs = (1000L * (1 shl reconnectAttempt.coerceAtMost(3))).coerceAtMost(5000L)
        reconnectAttempt += 1
        reconnectJob = serviceScope.launch {
            delay(delayMs)
            if (isRunning.get()) {
                connectWebSocket()
            }
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            while (isActive && isRunning.get()) {
                delay(1000L)
                val fps = sentFramesWindow.getAndSet(0)
                val bytesPerSec = sentBytesWindow.getAndSet(0L)
                val kbps = (bytesPerSec / 1024L).toInt()
                val sent = sentFramesTotal.get()
                val dropped = droppedFramesTotal.get()

                _telemetry.update { current ->
                    current.copy(
                        fps = fps,
                        bitrateKbps = kbps,
                        sentFrames = sent,
                        droppedFrames = dropped
                    )
                }

                val currentState = _telemetry.value
                val statusText = when (currentState.state) {
                    ConnectionState.STREAMING ->
                        "${activeResolution.shortLabel} · $fps FPS · ${currentState.viewerCount} Tesla · ${kbps} KB/s"
                    ConnectionState.RECONNECTING -> "A reconectar ao servidor Relay…"
                    else -> "A aguardar ligação…"
                }
                updateNotification(statusText)
            }
        }
    }

    private fun stopStreamingAndSelf() {
        isRunning.set(false)
        isSocketOpen.set(false)
        telemetryJob?.cancel()
        pingJob?.cancel()
        reconnectJob?.cancel()

        webSocket?.close(1000, "User stopped streaming")
        webSocket = null

        releaseCaptureResources()

        _telemetry.update { prev ->
            StreamTelemetry(
                state = if (prev.state == ConnectionState.ERROR) ConnectionState.ERROR else ConnectionState.IDLE,
                errorMessage = if (prev.state == ConnectionState.ERROR) prev.errorMessage else null,
                activeResolution = activeResolution,
                activeQuality = jpegQuality.get()
            )
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCaptureResources() {
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            virtualDisplay?.release()
            imageReader?.close()
            mediaProjectionCallback?.let { cb ->
                mediaProjection?.unregisterCallback(cb)
            }
            mediaProjection?.stop()
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            virtualDisplay = null
            imageReader = null
            mediaProjectionCallback = null
            mediaProjection = null
        }

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        paddedBitmap?.recycle()
        paddedBitmap = null
        croppedBitmap?.recycle()
        croppedBitmap = null
        cropCanvas = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            createStopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(getString(R.string.notification_title_active))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notification_action_stop),
                stopPendingIntent
            )
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    override fun onDestroy() {
        isRunning.set(false)
        telemetryJob?.cancel()
        pingJob?.cancel()
        reconnectJob?.cancel()
        webSocket?.cancel()
        webSocket = null
        releaseCaptureResources()
        serviceScope.cancel()
        super.onDestroy()
    }
}
