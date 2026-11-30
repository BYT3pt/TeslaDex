package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.view.Display
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.model.ResolutionPreset
import com.example.model.SignalingState
import com.example.model.StreamSettings
import com.example.model.StreamTelemetry
import com.example.shizuku.ShizukuDisplayManager
import com.example.shizuku.ShizukuTouchpadInjector
import com.example.touchpad.DexCursorOverlayManager
import com.example.webrtc.DexWebRtcPublisher
import com.example.webrtc.MqttSignalingClient
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Foreground Service (`mediaProjection`) managing the hardware-accelerated WebRTC P2P (STUN-only)
 * publisher (`DexWebRtcPublisher`) and MQTT WSS signaling (`wss://broker.emqx.io:8084/mqtt`)
 * completely decoupled from `MainActivity` so Touchpad mode and rotations never interrupt streaming.
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.action.START_WEBRTC_STREAM"
        const val ACTION_STOP = "com.example.action.STOP_WEBRTC_STREAM"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_ROOM_PIN = "extra_room_pin"
        const val EXTRA_RESOLUTION = "extra_resolution"
        const val EXTRA_DISPLAY_ID = "extra_display_id"

        private const val NOTIFICATION_CHANNEL_ID = "dexlink_webrtc_channel"
        private const val NOTIFICATION_ID = 4201

        private val _telemetry = MutableStateFlow(StreamTelemetry())
        val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            settings: StreamSettings,
            displayId: Int
        ): Intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_ROOM_PIN, settings.roomPin.trim())
            putExtra(EXTRA_RESOLUTION, settings.resolution.name)
            putExtra(EXTRA_DISPLAY_ID, displayId)
        }

        fun createStopIntent(context: Context): Intent =
            Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
    }

    private var publisher: DexWebRtcPublisher? = null
    private var activeResolution: ResolutionPreset = ResolutionPreset.QHD_2K
    private var activeRoomTopic: String = "tesladex/1234"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStartStream(intent)
            ACTION_STOP -> stopStreamingAndSelf()
        }
        return START_NOT_STICKY
    }

    private fun handleStartStream(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        val roomPin = intent.getStringExtra(EXTRA_ROOM_PIN).orEmpty().trim().ifBlank { "1234" }
        val resolution = ResolutionPreset.fromName(intent.getStringExtra(EXTRA_RESOLUTION))
        val displayId = intent.getIntExtra(EXTRA_DISPLAY_ID, Display.DEFAULT_DISPLAY)
        val streamSettings = StreamSettings(
            roomPin = roomPin,
            resolution = resolution,
            selectedDisplayId = displayId
        )

        if (resultData == null) {
            _telemetry.value = StreamTelemetry(
                state = SignalingState.ERROR,
                errorMessage = "Permissão MediaProjection inválida."
            )
            stopSelf()
            return
        }

        publisher?.stop()
        publisher = null

        activeResolution = resolution
        activeRoomTopic = MqttSignalingClient.topicPrefixForPin(roomPin)

        createNotificationChannel()
        val initialNotification = buildNotification("A ligar ao broker MQTT ($activeRoomTopic)…")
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
            state = SignalingState.REGISTERING,
            roomTopic = activeRoomTopic,
            activeDisplayId = displayId,
            activeResolution = resolution
        )

        try {
            val newPublisher = DexWebRtcPublisher(
                context = applicationContext,
                settings = streamSettings,
                displayId = displayId,
                projectionResultCode = resultCode,
                projectionResultData = resultData,
                onStateChanged = { newState, iceState, error ->
                    _telemetry.update { current ->
                        current.copy(
                            state = newState,
                            iceState = iceState ?: current.iceState,
                            errorMessage = error
                        )
                    }
                    val statusMsg = when (newState) {
                        SignalingState.REGISTERING -> "A ligar ao MQTT WSS ($activeRoomTopic)…"
                        SignalingState.WAITING_TESLA -> "Online · A aguardar Tesla (PIN $roomPin)"
                        SignalingState.NEGOTIATING -> "A negociar WebRTC P2P (ICE: ${iceState ?: "checking"})…"
                        SignalingState.CONNECTED -> "Tesla Conectado · ${resolution.shortLabel} WebRTC P2P"
                        SignalingState.ERROR -> error ?: "Erro WebRTC"
                        SignalingState.IDLE -> "Parado"
                    }
                    updateNotification(statusMsg)
                },
                onIceStateChanged = { ice ->
                    _telemetry.update { it.copy(iceState = ice) }
                },
                onIceCandidatesChanged = { counts ->
                    _telemetry.update { it.copy(iceCandidates = counts) }
                },
                onStatsUpdated = { stats ->
                    _telemetry.update { current ->
                        current.copy(
                            fps = stats.fps,
                            bitrateMbps = stats.bitrateMbps,
                            iceRouteLabel = stats.iceRouteLabel,
                            activeCodec = stats.activeCodec
                        )
                    }
                    if (_telemetry.value.state == SignalingState.CONNECTED) {
                        val mbpsText = String.format(Locale.US, "%.1f", stats.bitrateMbps)
                        updateNotification(
                            "Tesla Conectado · ${stats.activeCodec} · ${stats.fps} FPS · $mbpsText Mbps (${stats.iceRouteLabel})"
                        )
                    }
                },
                onProjectionStopped = {
                    stopStreamingAndSelf()
                }
            )
            publisher = newPublisher
            newPublisher.start()
        } catch (t: Throwable) {
            _telemetry.value = StreamTelemetry(
                state = SignalingState.ERROR,
                roomTopic = activeRoomTopic,
                errorMessage = t.localizedMessage ?: "Falha ao iniciar captura WebRTC."
            )
            stopStreamingAndSelf()
        }
    }

    private fun stopStreamingAndSelf() {
        publisher?.stop()
        publisher = null

        DexCursorOverlayManager.hide()
        ShizukuTouchpadInjector.closeSession()

        // Automatically remove simulated overlay display via Shizuku to shut down DeX cleanly
        ShizukuDisplayManager.disableVirtualDisplayAsync()

        _telemetry.update { prev ->
            StreamTelemetry(
                state = if (prev.state == SignalingState.ERROR) SignalingState.ERROR else SignalingState.IDLE,
                roomTopic = activeRoomTopic,
                activeResolution = activeResolution,
                errorMessage = if (prev.state == SignalingState.ERROR) prev.errorMessage else null
            )
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
        publisher?.stop()
        publisher = null
        DexCursorOverlayManager.hide()
        ShizukuTouchpadInjector.closeSession()
        ShizukuDisplayManager.disableVirtualDisplayAsync()
        super.onDestroy()
    }
}
