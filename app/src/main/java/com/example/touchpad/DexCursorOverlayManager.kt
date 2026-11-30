package com.example.touchpad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * Renders a lightweight, non-touchable visual mouse cursor directly onto the Samsung DeX
 * secondary Display's WindowManager so it appears in real time inside the DeX desktop and
 * inside the 60fps WebRTC video stream sent to the Tesla Model 3.
 */
object DexCursorOverlayManager {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var cursorView: DexPointerView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attachedDisplayId: Int = -1
    private var hotspotOffsetPx: Int = 8

    fun canDrawOverlay(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    fun show(
        context: Context,
        displayId: Int,
        initialX: Float,
        initialY: Float
    ): Boolean {
        if (!canDrawOverlay(context)) return false
        val appContext = context.applicationContext

        val attachTask = Runnable {
            if (attachedDisplayId == displayId && cursorView != null) {
                updatePositionOnMain(initialX, initialY)
                return@Runnable
            }
            hideOnMain()

            try {
                val displayManager =
                    appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val targetDisplay = displayManager.getDisplay(displayId) ?: return@Runnable
                val displayContext = appContext.createDisplayContext(targetDisplay)
                val windowContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    displayContext.createWindowContext(
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        null
                    )
                } else {
                    displayContext
                }

                val wm = windowContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = windowContext.resources.displayMetrics.density.coerceAtLeast(1f)
                val sizePx = (44f * density).roundToInt()
                hotspotOffsetPx = (6f * density).roundToInt()

                val view = DexPointerView(windowContext, density)
                val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val params = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    overlayType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = initialX.roundToInt() - hotspotOffsetPx
                    y = initialY.roundToInt() - hotspotOffsetPx
                    title = "DeXLinkCursor"
                }

                wm.addView(view, params)
                windowManager = wm
                cursorView = view
                layoutParams = params
                attachedDisplayId = displayId
            } catch (_: Throwable) {
                hideOnMain()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            attachTask.run()
        } else {
            mainHandler.post(attachTask)
        }
        return true
    }

    fun moveTo(x: Float, y: Float) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updatePositionOnMain(x, y)
        } else {
            mainHandler.post { updatePositionOnMain(x, y) }
        }
    }

    fun pulseClick() {
        mainHandler.post {
            cursorView?.triggerClickPulse()
        }
    }

    fun hide() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideOnMain()
        } else {
            mainHandler.post { hideOnMain() }
        }
    }

    private fun updatePositionOnMain(x: Float, y: Float) {
        val wm = windowManager ?: return
        val view = cursorView ?: return
        val params = layoutParams ?: return
        params.x = x.roundToInt() - hotspotOffsetPx
        params.y = y.roundToInt() - hotspotOffsetPx
        try {
            wm.updateViewLayout(view, params)
        } catch (_: Throwable) {
            hideOnMain()
        }
    }

    private fun hideOnMain() {
        try {
            val view = cursorView
            if (view != null) {
                windowManager?.removeViewImmediate(view)
            }
        } catch (_: Throwable) {
            // Safe teardown if display was already removed
        } finally {
            cursorView = null
            layoutParams = null
            windowManager = null
            attachedDisplayId = -1
        }
    }

    /**
     * Crisp vector pointer arrow (white fill, dark halo, electric cyan click pulse ring)
     * highly legible on a 2K Tesla Model 3 screen.
     */
    private class DexPointerView(
        context: Context,
        private val density: Float
    ) : View(context) {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0B0F17")
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }

        private val accentStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
            strokeJoin = Paint.Join.ROUND
        }

        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }

        private val arrowPath = Path()
        private var pulseActive = false
        private val clearPulseRunnable = Runnable {
            pulseActive = false
            invalidate()
        }

        init {
            val ox = 6f * density
            val oy = 6f * density
            arrowPath.apply {
                moveTo(ox, oy)
                lineTo(ox, oy + 24f * density)
                lineTo(ox + 6.5f * density, oy + 18.5f * density)
                lineTo(ox + 11.5f * density, oy + 28f * density)
                lineTo(ox + 15.5f * density, oy + 26f * density)
                lineTo(ox + 10.5f * density, oy + 16.5f * density)
                lineTo(ox + 18.5f * density, oy + 16.5f * density)
                close()
            }
        }

        fun triggerClickPulse() {
            removeCallbacks(clearPulseRunnable)
            pulseActive = true
            invalidate()
            postDelayed(clearPulseRunnable, 160L)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (pulseActive) {
                canvas.drawCircle(6f * density, 6f * density, 12f * density, pulsePaint)
            }
            canvas.drawPath(arrowPath, strokePaint)
            canvas.drawPath(arrowPath, fillPaint)
            canvas.drawPath(arrowPath, accentStrokePaint)
        }
    }
}
