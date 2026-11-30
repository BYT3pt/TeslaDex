package com.example.webrtc

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * GPU zero-copy WebRTC VideoCapturer for Samsung DeX secondary display.
 * Registers MediaProjection.Callback BEFORE createVirtualDisplay (mandatory on Android 14/15/16)
 * and renders the VirtualDisplay directly into WebRTC's OpenGL SurfaceTexture for hardware encoding.
 */
class DexScreenCapturer(
    private val mediaProjectionResultCode: Int,
    private val mediaProjectionResultData: Intent,
    private val targetDisplayId: Int,
    private val onProjectionStopped: () -> Unit,
    private val onVisibilityWarning: (String?) -> Unit
) : VideoCapturer, VideoSink {

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var appContext: Context? = null

    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var captureSurface: Surface? = null

    private var captureWidth: Int = 2560
    private var captureHeight: Int = 1440
    private val isDisposed = AtomicBoolean(false)
    private val isCapturing = AtomicBoolean(false)

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        applicationContext: Context?,
        capturerObserver: CapturerObserver?
    ) {
        this.surfaceTextureHelper = surfaceTextureHelper
        this.appContext = applicationContext?.applicationContext
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (isDisposed.get()) return
        val helper = surfaceTextureHelper ?: throw IllegalStateException("SurfaceTextureHelper não inicializado.")
        val context = appContext ?: throw IllegalStateException("Context não inicializado.")

        captureWidth = width
        captureHeight = height

        val projectionManager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(
            mediaProjectionResultCode,
            mediaProjectionResultData
        ) ?: throw IllegalStateException("MediaProjection não autorizado.")
        mediaProjection = projection

        // Mandatory on Android 14/15/16 (API 34+) BEFORE calling createVirtualDisplay
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (isCapturing.getAndSet(false)) {
                    onProjectionStopped()
                }
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                if (!isVisible && isCapturing.get()) {
                    onVisibilityWarning(
                        "Janela oculta ou modo 'Uma única aplicação' detetado. Selecione 'Ecrã inteiro' no diálogo do Android para o Samsung DeX."
                    )
                } else if (isVisible) {
                    onVisibilityWarning(null)
                }
            }
        }
        mediaProjectionCallback = callback
        projection.registerCallback(callback, helper.handler)

        val densityDpi = resolveDisplayDensityDpi(context, targetDisplayId)

        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
            helper.setTextureSize(width, height)
            val surface = Surface(helper.surfaceTexture)
            captureSurface = surface

            virtualDisplay = projection.createVirtualDisplay(
                "DeXLink_WebRTC_Display_$targetDisplayId",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                helper.handler
            )
            helper.startListening(this)
        }

        isCapturing.set(true)
        capturerObserver?.onCapturerStarted(true)
    }

    override fun stopCapture() {
        isCapturing.set(false)
        val helper = surfaceTextureHelper
        if (helper != null) {
            ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
                helper.stopListening()
                capturerObserver?.onCapturerStopped()
                releaseProjectionResources()
            }
        } else {
            releaseProjectionResources()
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        if (isDisposed.get() || !isCapturing.get()) return
        val helper = surfaceTextureHelper ?: return
        val context = appContext ?: return
        captureWidth = width
        captureHeight = height
        val densityDpi = resolveDisplayDensityDpi(context, targetDisplayId)

        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
            virtualDisplay?.release()
            captureSurface?.release()
            helper.setTextureSize(width, height)
            val newSurface = Surface(helper.surfaceTexture)
            captureSurface = newSurface
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "DeXLink_WebRTC_Display_$targetDisplayId",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newSurface,
                null,
                helper.handler
            )
        }
    }

    override fun dispose() {
        if (isDisposed.compareAndSet(false, true)) {
            stopCapture()
        }
    }

    override fun isScreencast(): Boolean = true

    override fun onFrame(frame: VideoFrame) {
        if (isCapturing.get()) {
            capturerObserver?.onFrameCaptured(frame)
        }
    }

    private fun releaseProjectionResources() {
        try {
            virtualDisplay?.release()
            captureSurface?.release()
            mediaProjectionCallback?.let { cb ->
                mediaProjection?.unregisterCallback(cb)
            }
            mediaProjection?.stop()
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            virtualDisplay = null
            captureSurface = null
            mediaProjectionCallback = null
            mediaProjection = null
        }
    }

    private fun resolveDisplayDensityDpi(context: Context, displayId: Int): Int {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val targetDisplay = displayManager.getDisplay(displayId)
            ?: displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        if (targetDisplay != null) {
            @Suppress("DEPRECATION")
            targetDisplay.getRealMetrics(metrics)
            if (metrics.densityDpi > 0) return metrics.densityDpi
        }
        return context.resources.displayMetrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_XHIGH)
    }
}
