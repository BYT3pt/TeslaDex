package com.example.data

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import com.example.model.DisplayOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * Monitors active Android displays via DisplayManager to detect Samsung DeX
 * external or simulated secondary displays without accidentally targeting Display.DEFAULT_DISPLAY.
 */
class DisplayMonitor(context: Context) {

    private val displayManager =
        context.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private val _displays = MutableStateFlow<List<DisplayOption>>(emptyList())
    val displays: StateFlow<List<DisplayOption>> = _displays.asStateFlow()

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { refresh() }
        override fun onDisplayRemoved(displayId: Int) { refresh() }
        override fun onDisplayChanged(displayId: Int) { refresh() }
    }

    private var registered = false

    fun start() {
        if (!registered) {
            displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            registered = true
        }
        refresh()
    }

    fun stop() {
        if (registered) {
            displayManager.unregisterDisplayListener(displayListener)
            registered = false
        }
    }

    fun refresh(): List<DisplayOption> {
        val activeDisplays = displayManager.displays
            .map { display -> toDisplayOption(display) }
            // Prioritize Samsung DeX / secondary displays above the phone's primary display
            .sortedWith(
                compareByDescending<DisplayOption> { it.isDexCandidate }
                    .thenBy { it.displayId }
            )
        _displays.value = activeDisplays
        return activeDisplays
    }

    /**
     * Listens for DisplayManager.DisplayListener.onDisplayAdded (plus a 1000ms settle window)
     * until Samsung DeX registers a secondary Display (displayId > 0).
     */
    suspend fun awaitSecondaryDisplay(
        triggerAction: suspend () -> Boolean,
        settleDelayMs: Long = 1000L,
        timeoutMs: Long = 6000L
    ): DisplayOption? {
        val addedDisplayId = CompletableDeferred<Int>()
        val tempListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                if (displayId > Display.DEFAULT_DISPLAY && !addedDisplayId.isCompleted) {
                    addedDisplayId.complete(displayId)
                }
            }

            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) = Unit
        }

        displayManager.registerDisplayListener(tempListener, Handler(Looper.getMainLooper()))
        return try {
            val commandOk = triggerAction()
            if (!commandOk) return null

            // Wait for onDisplayAdded or timeout, then ensure Samsung DeX finishes attaching
            val detectedId = withTimeoutOrNull(timeoutMs) {
                addedDisplayId.await()
            }

            // Allow Samsung DeX virtual display surface to stabilize (~1000ms)
            delay(settleDelayMs)
            val refreshed = refresh()

            if (detectedId != null) {
                refreshed.firstOrNull { it.displayId == detectedId }
                    ?: refreshed.firstOrNull { it.isDexCandidate }
            } else {
                refreshed.firstOrNull { it.isDexCandidate }
            }
        } finally {
            displayManager.unregisterDisplayListener(tempListener)
        }
    }

    private fun toDisplayOption(display: Display): DisplayOption {
        val isPrimary = display.displayId == Display.DEFAULT_DISPLAY
        val mode = display.mode
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)

        val width = mode?.physicalWidth?.takeIf { it > 0 } ?: metrics.widthPixels
        val height = mode?.physicalHeight?.takeIf { it > 0 } ?: metrics.heightPixels
        val refreshRate = (mode?.refreshRate ?: display.refreshRate).roundToInt().coerceAtLeast(30)
        val dpi = metrics.densityDpi.takeIf { it > 0 } ?: DisplayMetrics.DENSITY_XHIGH

        val rawName = display.name?.takeIf { it.isNotBlank() } ?: "Ecrã ${display.displayId}"
        val formattedName = if (isPrimary) {
            "Telemóvel ($rawName)"
        } else {
            rawName
        }

        return DisplayOption(
            displayId = display.displayId,
            name = formattedName,
            width = width,
            height = height,
            refreshRateHz = refreshRate,
            densityDpi = dpi,
            isPrimary = isPrimary,
            isDexCandidate = !isPrimary
        )
    }
}
