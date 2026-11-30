package com.example.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.example.model.ResolutionPreset
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

enum class ShizukuStatus {
    NOT_RUNNING,
    UNAUTHORIZED,
    ACTIVE
}

/**
 * Manages Shizuku binder lifecycle, runtime authorization, and privileged shell execution
 * for One-Click Samsung DeX virtual display creation and automatic cleanup.
 */
object ShizukuDisplayManager {

    private const val REQUEST_CODE_PERMISSION = 4207
    private const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"

    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listenersRegistered = AtomicBoolean(false)

    private val _status = MutableStateFlow(ShizukuStatus.NOT_RUNNING)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        _status.value = ShizukuStatus.NOT_RUNNING
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE_PERMISSION) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    _status.value = ShizukuStatus.ACTIVE
                } else {
                    refreshStatus()
                }
            }
        }

    fun startObserving() {
        if (listenersRegistered.compareAndSet(false, true)) {
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            } catch (_: Throwable) {
                listenersRegistered.set(false)
            }
        }
        refreshStatus()
    }

    fun refreshStatus(): ShizukuStatus {
        val resolved = try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                ShizukuStatus.NOT_RUNNING
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                ShizukuStatus.ACTIVE
            } else {
                ShizukuStatus.UNAUTHORIZED
            }
        } catch (_: Throwable) {
            ShizukuStatus.NOT_RUNNING
        }
        _status.value = resolved
        return resolved
    }

    fun isReady(): Boolean = refreshStatus() == ShizukuStatus.ACTIVE

    /**
     * Triggers the Shizuku authorization dialog when Shizuku is running.
     * Returns true if the dialog was requested or already granted.
     */
    fun requestPermission(): Boolean {
        return try {
            when (refreshStatus()) {
                ShizukuStatus.ACTIVE -> true
                ShizukuStatus.UNAUTHORIZED -> {
                    Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
                    true
                }
                ShizukuStatus.NOT_RUNNING -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Launches the Shizuku manager app if installed so the user can start the service quickly.
     */
    fun openShizukuAppIfInstalled(context: Context): Boolean {
        return try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_MANAGER_PACKAGE)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun buildOverlaySettingValue(resolution: ResolutionPreset): String {
        return when (resolution) {
            ResolutionPreset.FHD_1080P -> "1920x1080/320"
            ResolutionPreset.QHD_2K -> "2560x1440/320"
        }
    }

    /**
     * Step A (One-Click): Enables simulated secondary display via Shizuku privileged shell so
     * Samsung DeX automatically attaches a secondary Display ID (> 0).
     */
    suspend fun enableVirtualDisplay(resolution: ResolutionPreset): Boolean {
        val overlaySpec = buildOverlaySettingValue(resolution)
        return executeShellCommand("settings put global overlay_display_devices $overlaySpec")
    }

    /**
     * Automatic cleanup: Removes simulated secondary display and shuts down the DeX overlay window.
     */
    suspend fun disableVirtualDisplay(): Boolean {
        return executeShellCommand("settings delete global overlay_display_devices")
    }

    /**
     * Fire-and-forget cleanup safe to call from Service teardown or notification "Stop" action.
     */
    fun disableVirtualDisplayAsync() {
        if (!isReady()) return
        cleanupScope.launch {
            disableVirtualDisplay()
        }
    }

    suspend fun executeShellCommand(command: String): Boolean = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext false
        var process: Process? = null
        try {
            val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply {
                isAccessible = true
            }

            process = newProcessMethod.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null
            ) as? Process ?: return@withContext false

            val exitCode = process.waitFor()
            exitCode == 0
        } catch (_: Throwable) {
            false
        } finally {
            try {
                process?.destroy()
            } catch (_: Throwable) {
                // Safe teardown
            }
        }
    }
}
