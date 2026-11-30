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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.HotspotNetworkMonitor
import com.example.model.ResolutionPreset
import com.example.model.ServerState
import com.example.model.StreamTelemetry
import com.example.server.LocalStreamServer
import java.io.ByteArrayOutputStream
import java.util.Locale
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

/**
 * Foreground Service (mediaProjection) hosting both:
 * 1) Embedded Ktor Netty HTTP/HTTPS + WebSocket Server (0.0.0.0:8080 / 8443) serving assets/web/
 * 2) Zero-queue 2K 60 FPS Samsung DeX MediaProjection + ImageReader -> JPEG broadcast pipeline
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.action.START_LOCAL_STREAM"
        const val ACTION_STOP = "com.example.action.STOP_LOCAL_STREAM"
        const val ACTION_UPDATE_QUALITY = "com.example.action.UPDATE_JPEG_QUALITY"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_ROOM_PIN = "extra_room_pin"
        const val EXTRA_RESOLUTION = "extra_resolution"
        const val EXTRA_JPEG_QUALITY = "extra_jpeg_quality"
        const val EXTRA_DISPLAY_ID = "extra_display_id"

        private const val NOTIFICATION_CHANNEL_ID = "dexlink_local_server_channel"
        private const val NOTIFICATION_ID = 4201

        private val _telemetry = MutableStateFlow(StreamTelemetry())
        val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            roomPin: String,
            resolution: ResolutionPreset,
            jpegQuality: Int,
            displayId: Int
        ): Intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_ROOM_PIN, roomPin.trim())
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

    private var localServer: LocalStreamServer? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val isRunning = AtomicBoolean(false)
    private val isSending = AtomicBoolean(false)
    private val jpegQuality = AtomicInteger(75)

    // Real-time counters
    private val sentFramesTotal = AtomicLong(0L)
    private val droppedFramesTotal = AtomicLong(0L)
    private val sentFramesWindow = AtomicInteger(0)
    private val sentBytesWindow = AtomicLong(0L)

    // Reusable buffers to minimize GC pressure at 60 FPS
    private var paddedBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private var cropCanvas: Canvas? = null
    private val jpegOutStream = ByteArrayOutputStream(320 * 1024)

    private var activeResolution: ResolutionPreset = ResolutionPreset.QHD_2K
    private var activeDisplayId: Int = Display.DEFAULT_DISPLAY
    private var telemetryJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStartCapture(intent)
            ACTION_UPDATE_QUALITY -> {
                val updated = intent.getIntExtra(EXTRA_JPEG_QUALITY, 75).coerceIn(60, 90)
                jpegQuality.set(updated)
                localServer?.updateQualityMeta(updated)
                _telemetry.update { it.copy(activeQuality = updated) }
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

        val roomPin = intent.getStringExtra(EXTRA_ROOM_PIN).orEmpty().trim()
        val resolution = ResolutionPreset.fromName(intent.getStringExtra(EXTRA_RESOLUTION))
        val quality = intent.getIntExtra(EXTRA_JPEG_QUALITY, 75).coerceIn(60, 90)
        val displayId = intent.getIntExtra(EXTRA_DISPLAY_ID, Display.DEFAULT_DISPLAY)

        if (resultData == null) {
            _telemetry.value = StreamTelemetry(
                state = ServerState.ERROR,
                errorMessage = "Permissão MediaProjection inválida."
            )
            stopSelf()
            return
        }

        releaseCaptureResources()
        localServer?.stop()
        localServer = null

        activeResolution = resolution
        activeDisplayId = displayId
        jpegQuality.set(quality)
        sentFramesTotal.set(0L)
        droppedFramesTotal.set(0L)
        sentFramesWindow.set(0)
        sentBytesWindow.set(0L)
        isSending.set(false)
        isRunning.set(true)

        createNotificationChannel()
        val initialNotification = buildNotification("A iniciar servidor local (${resolution.shortLabel})…")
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
            state = ServerState.STARTING,
            activeDisplayId = displayId,
            activeResolution = resolution,
            activeQuality = quality
        )

        // Start embedded Ktor Server on IO dispatcher, then attach MediaProjection pipeline
        serviceScope.launch(Dispatchers.IO) {
            try {
                val hotspotIp = HotspotNetworkMonitor.detectBestLocalIpv4().ipv4Address
                val server = LocalStreamServer(
                    context = applicationContext,
                    requiredPin = roomPin,
                    initialWidth = resolution.width,
                    initialHeight = resolution.height,
                    initialQuality = quality,
                    onViewerCountChanged = { count ->
                        _telemetry.update { it.copy(viewerCount = count) }
                    }
                )
                server.start(hotspotIp)
                localServer = server

                startMediaProjectionPipeline(resultCode, resultData, displayId, resolution)

                _telemetry.update {
                    it.copy(
                        state = ServerState.RUNNING,
                        httpPort = LocalStreamServer.HTTP_PORT,
                        httpsPort = if (server.isHttpsEnabled) LocalStreamServer.HTTPS_PORT else null,
                        errorMessage = null
                    )
                }

                startTelemetryLoop()
            } catch (t: Throwable) {
                _telemetry.value = StreamTelemetry(
                    state = ServerState.ERROR,
                    errorMessage = t.localizedMessage ?: "Falha ao iniciar servidor local ou MediaProjection."
                )
                stopStreamingAndSelf()
            }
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

        // Mandatory on Android 14/15/16 (API 34+) BEFORE createVirtualDisplay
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

        // PixelFormat.RGBA_8888 with maxImages = 2 for minimal frame latency
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            onFrameAvailable(r, width, height)
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "DeXLink_Local_Display_$displayId",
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

        val server = localServer
        // Skip JPEG encoding completely when no Tesla browser is connected to save S26 Ultra CPU/battery
        if (server == null || !server.hasActiveViewers()) {
            image.close()
            return
        }

        // ZERO-QUEUE DROP-FRAME GATE:
        // If previous encode/WebSocket push is still in flight, discard immediately for true 60 FPS latency
        if (!isSending.compareAndSet(false, true)) {
            image.close()
            droppedFramesTotal.incrementAndGet()
            return
        }

        val frameBitmap: Bitmap? = try {
            extractBitmapFromImage(image, targetWidth, targetHeight)
        } catch (_: Throwable) {
            null
        } finally {
            image.close()
        }

        if (frameBitmap == null) {
            isSending.set(false)
            droppedFramesTotal.incrementAndGet()
            return
        }

        serviceScope.launch(Dispatchers.Default) {
            try {
                if (!isRunning.get() || !server.hasActiveViewers()) {
                    return@launch
                }

                jpegOutStream.reset()
                val quality = jpegQuality.get().coerceIn(60, 90)
                val ok = frameBitmap.compress(Bitmap.CompressFormat.JPEG, quality, jpegOutStream)
                if (!ok) {
                    droppedFramesTotal.incrementAndGet()
                    return@launch
                }

                val jpegBytes = jpegOutStream.toByteArray()
                val result = server.broadcastFrame(jpegBytes)
                if (result.sentCount > 0) {
                    sentFramesTotal.incrementAndGet()
                    sentFramesWindow.incrementAndGet()
                    sentBytesWindow.addAndGet(result.bytesDispatched)
                }
                if (result.droppedCount > 0) {
                    droppedFramesTotal.addAndGet(result.droppedCount.toLong())
                }
            } catch (_: Throwable) {
                droppedFramesTotal.incrementAndGet()
            } finally {
                isSending.set(false)
            }
        }
    }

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

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            while (isActive && isRunning.get()) {
                delay(1000L)
                val fps = sentFramesWindow.getAndSet(0)
                val bytesPerSec = sentBytesWindow.getAndSet(0L)
                val mbPerSec = bytesPerSec / (1024f * 1024f)
                val sent = sentFramesTotal.get()
                val dropped = droppedFramesTotal.get()

                _telemetry.update { current ->
                    current.copy(
                        fps = fps,
                        throughputMBps = mbPerSec,
                        sentFrames = sent,
                        droppedFrames = dropped
                    )
                }

                val viewers = _telemetry.value.viewerCount
                val mbFormatted = String.format(Locale.US, "%.1f", mbPerSec)
                val statusText = if (viewers > 0) {
                    "${activeResolution.shortLabel} · $fps FPS · $mbFormatted MB/s · $viewers Tesla"
                } else {
                    "Servidor ativo (:8080) · A aguardar browser do Tesla"
                }
                updateNotification(statusText)
            }
        }
    }

    private fun stopStreamingAndSelf() {
        isRunning.set(false)
        telemetryJob?.cancel()

        releaseCaptureResources()
        localServer?.stop()
        localServer = null

        _telemetry.update { prev ->
            StreamTelemetry(
                state = if (prev.state == ServerState.ERROR) ServerState.ERROR else ServerState.IDLE,
                errorMessage = if (prev.state == ServerState.ERROR) prev.errorMessage else null,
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
        releaseCaptureResources()
        localServer?.stop()
        localServer = null
        serviceScope.cancel()
        super.onDestroy()
    }
}
