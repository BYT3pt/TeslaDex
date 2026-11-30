package com.example.shizuku

import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rikka.shizuku.Shizuku

/**
 * Low-latency Shizuku persistent shell injector for targeting touch taps, long presses,
 * two-finger scrolls, back/navigation keyevents, and text input directly to the Samsung DeX
 * secondary Display ID (`input -d <displayId> ...`).
 */
object ShizukuTouchpadInjector {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val shellMutex = Mutex()

    @Volatile
    private var shellProcess: Process? = null
    @Volatile
    private var shellWriter: BufferedWriter? = null

    fun grantOverlayPermissionAsync(packageName: String, onCompleted: (() -> Unit)? = null) {
        if (!ShizukuDisplayManager.isReady()) return
        scope.launch {
            val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
            if (safePkg.isNotBlank()) {
                ShizukuDisplayManager.executeShellCommand(
                    "appops set $safePkg SYSTEM_ALERT_WINDOW allow"
                )
            }
            onCompleted?.invoke()
        }
    }

    fun injectTap(displayId: Int, x: Float, y: Float) {
        val ix = x.roundToInt().coerceAtLeast(0)
        val iy = y.roundToInt().coerceAtLeast(0)
        dispatchCommand("input -d $displayId tap $ix $iy")
    }

    fun injectLongPress(displayId: Int, x: Float, y: Float) {
        val ix = x.roundToInt().coerceAtLeast(0)
        val iy = y.roundToInt().coerceAtLeast(0)
        dispatchCommand("input -d $displayId swipe $ix $iy $ix $iy 550")
    }

    fun injectScroll(
        displayId: Int,
        anchorX: Float,
        anchorY: Float,
        deltaX: Float,
        deltaY: Float,
        maxWidth: Int,
        maxHeight: Int
    ) {
        val startX = anchorX.roundToInt().coerceIn(20, (maxWidth - 20).coerceAtLeast(20))
        val startY = anchorY.roundToInt().coerceIn(20, (maxHeight - 20).coerceAtLeast(20))
        val endX = (startX + deltaX.roundToInt()).coerceIn(8, (maxWidth - 8).coerceAtLeast(8))
        val endY = (startY + deltaY.roundToInt()).coerceIn(8, (maxHeight - 8).coerceAtLeast(8))
        if (startX == endX && startY == endY) return
        dispatchCommand("input -d $displayId swipe $startX $startY $endX $endY 140")
    }

    fun injectBack(displayId: Int) {
        dispatchCommand("input -d $displayId keyevent 4")
    }

    fun injectEnter(displayId: Int) {
        dispatchCommand("input -d $displayId keyevent 66")
    }

    fun injectBackspace(displayId: Int) {
        dispatchCommand("input -d $displayId keyevent 67")
    }

    fun injectText(displayId: Int, rawText: String) {
        val encoded = encodeTextForAndroidInput(rawText)
        if (encoded.isEmpty()) return
        val shellSafe = escapeForSingleQuotes(encoded)
        dispatchCommand("input -d $displayId text '$shellSafe'")
    }

    /**
     * Converts Unicode text to reliable ASCII tokens for Android's `input text` CLI:
     * - Strips diacritics (e.g., "navegação" -> "navegacao") so `input text` never silently drops chars
     * - Replaces spaces with `%s` (Android `input text` space escape)
     * - Filters out control characters
     */
    internal fun encodeTextForAndroidInput(rawText: String): String {
        if (rawText.isEmpty()) return ""
        val normalized = Normalizer.normalize(rawText, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        val sb = StringBuilder(normalized.length)
        for (ch in normalized) {
            when {
                ch == ' ' -> sb.append("%s")
                ch == '\n' || ch == '\r' -> Unit
                ch.code in 33..126 -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    internal fun escapeForSingleQuotes(value: String): String {
        return value.replace("'", "'\\''")
    }

    fun closeSession() {
        scope.launch {
            shellMutex.withLock {
                destroySessionLocked()
            }
        }
    }

    private fun dispatchCommand(command: String) {
        if (!ShizukuDisplayManager.isReady()) return
        scope.launch {
            shellMutex.withLock {
                val sent = writeToPersistentShellLocked(command)
                if (!sent) {
                    destroySessionLocked()
                    val retried = writeToPersistentShellLocked(command)
                    if (!retried) {
                        ShizukuDisplayManager.executeShellCommand(command)
                    }
                }
            }
        }
    }

    private fun ensureShellLocked(): BufferedWriter? {
        val currentProc = shellProcess
        val currentWriter = shellWriter
        if (currentProc != null && currentWriter != null) {
            val alive = try {
                currentProc.exitValue()
                false
            } catch (_: IllegalThreadStateException) {
                true
            }
            if (alive) return currentWriter
            destroySessionLocked()
        }

        return try {
            val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply {
                isAccessible = true
            }

            val proc = newProcessMethod.invoke(
                null,
                arrayOf("/system/bin/sh"),
                null,
                null
            ) as? Process ?: return null

            val writer = BufferedWriter(
                OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8)
            )
            shellProcess = proc
            shellWriter = writer
            writer
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeToPersistentShellLocked(command: String): Boolean {
        val writer = ensureShellLocked() ?: return false
        return try {
            writer.write(command)
            writer.newLine()
            writer.flush()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun destroySessionLocked() {
        try {
            shellWriter?.close()
        } catch (_: Throwable) {
            // Safe teardown
        }
        try {
            shellProcess?.destroy()
        } catch (_: Throwable) {
            // Safe teardown
        }
        shellWriter = null
        shellProcess = null
    }
}
