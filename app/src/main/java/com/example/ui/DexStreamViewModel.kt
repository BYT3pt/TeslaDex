package com.example.ui

import android.app.Application
import android.content.Context
import android.view.Display
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.DisplayMonitor
import com.example.data.StreamSettingsRepository
import com.example.model.DisplayOption
import com.example.model.ResolutionPreset
import com.example.model.StreamSettings
import com.example.model.StreamTelemetry
import com.example.service.ScreenCaptureService
import com.example.shizuku.ShizukuDisplayManager
import com.example.shizuku.ShizukuStatus
import com.example.webrtc.TurnIceConfigResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class TurnTestState(
    val isTesting: Boolean = false,
    val feedback: String? = null,
    val isError: Boolean = false
)

data class DexStreamUiState(
    val settings: StreamSettings = StreamSettings(),
    val displays: List<DisplayOption> = emptyList(),
    val effectiveSelectedDisplayId: Int? = null,
    val hasSecondaryDexDisplay: Boolean = false,
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val isPreparingVirtualDisplay: Boolean = false,
    val turnTest: TurnTestState = TurnTestState(),
    val validationError: String? = null
) {
    val isPinValid: Boolean
        get() = settings.roomPin.matches(Regex("^[0-9]{4}$"))

    val isSelectedDisplayAllowed: Boolean
        get() {
            val id = effectiveSelectedDisplayId ?: return false
            val option = displays.firstOrNull { it.displayId == id } ?: return false
            return option.isDexCandidate || settings.allowPrimaryForTest
        }

    val canStartStreaming: Boolean
        get() = !telemetry.isActive &&
            !isPreparingVirtualDisplay &&
            isPinValid &&
            (isSelectedDisplayAllowed || shizukuStatus == ShizukuStatus.ACTIVE)
}

class DexStreamViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = StreamSettingsRepository(application)
    private val displayMonitor = DisplayMonitor(application)
    private val transientError = MutableStateFlow<String?>(null)
    private val preparingVirtualDisplay = MutableStateFlow(false)
    private val turnTestState = MutableStateFlow(TurnTestState())

    init {
        displayMonitor.start()
        ShizukuDisplayManager.startObserving()
    }

    val uiState: StateFlow<DexStreamUiState> = combine(
        combine(
            settingsRepository.settingsFlow,
            displayMonitor.displays,
            ScreenCaptureService.telemetry
        ) { settings, displays, telemetry ->
            Triple(settings, displays, telemetry)
        },
        combine(
            ShizukuDisplayManager.status,
            preparingVirtualDisplay,
            transientError,
            turnTestState
        ) { shizukuStatus, isPreparing, error, turnTest ->
            AuxUiData(shizukuStatus, isPreparing, error, turnTest)
        }
    ) { (settings, displays, telemetry), aux ->
        val secondaryDisplays = displays.filter { it.isDexCandidate }
        val hasSecondary = secondaryDisplays.isNotEmpty()

        val resolvedDisplayId = when {
            displays.any { it.displayId == settings.selectedDisplayId && (it.isDexCandidate || settings.allowPrimaryForTest) } ->
                settings.selectedDisplayId
            hasSecondary -> secondaryDisplays.first().displayId
            settings.allowPrimaryForTest -> displays.firstOrNull { it.isPrimary }?.displayId
            else -> null
        }

        DexStreamUiState(
            settings = settings,
            displays = displays,
            effectiveSelectedDisplayId = resolvedDisplayId,
            hasSecondaryDexDisplay = hasSecondary,
            telemetry = telemetry,
            shizukuStatus = aux.shizukuStatus,
            isPreparingVirtualDisplay = aux.isPreparing,
            turnTest = aux.turnTest,
            validationError = aux.error ?: telemetry.errorMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = DexStreamUiState()
    )

    private data class AuxUiData(
        val shizukuStatus: ShizukuStatus,
        val isPreparing: Boolean,
        val error: String?,
        val turnTest: TurnTestState
    )

    fun updateRoomPin(pin: String) {
        transientError.value = null
        viewModelScope.launch {
            settingsRepository.saveRoomPin(pin)
        }
    }

    fun selectResolution(preset: ResolutionPreset) {
        viewModelScope.launch {
            settingsRepository.saveResolution(preset)
        }
    }

    fun selectDisplay(display: DisplayOption) {
        transientError.value = null
        if (display.isPrimary && !uiState.value.settings.allowPrimaryForTest) {
            transientError.value = "Ecrã principal bloqueado para evitar captura acidental do telemóvel."
            return
        }
        viewModelScope.launch {
            settingsRepository.saveSelectedDisplayId(display.displayId)
        }
    }

    fun setAllowPrimaryForTest(allowed: Boolean) {
        transientError.value = null
        viewModelScope.launch {
            settingsRepository.saveAllowPrimaryForTest(allowed)
            if (!allowed && uiState.value.settings.selectedDisplayId == Display.DEFAULT_DISPLAY) {
                settingsRepository.saveSelectedDisplayId(-1)
            }
        }
    }

    fun updateMeteredApiUrl(url: String) {
        turnTestState.value = TurnTestState()
        viewModelScope.launch {
            settingsRepository.saveMeteredApiUrl(url)
        }
    }

    fun updateManualTurnUrl(url: String) {
        turnTestState.value = TurnTestState()
        viewModelScope.launch {
            settingsRepository.saveManualTurnUrl(url)
        }
    }

    fun updateManualTurnUsername(username: String) {
        turnTestState.value = TurnTestState()
        viewModelScope.launch {
            settingsRepository.saveManualTurnUsername(username)
        }
    }

    fun updateManualTurnPassword(password: String) {
        turnTestState.value = TurnTestState()
        viewModelScope.launch {
            settingsRepository.saveManualTurnPassword(password)
        }
    }

    fun testTurnCredentials() {
        if (turnTestState.value.isTesting) return
        val currentSettings = uiState.value.settings
        turnTestState.value = TurnTestState(isTesting = true)

        viewModelScope.launch {
            val resolved = TurnIceConfigResolver.resolve(currentSettings)
            turnTestState.value = when {
                !resolved.warningMessage.isNullOrBlank() -> TurnTestState(
                    isTesting = false,
                    feedback = resolved.warningMessage,
                    isError = true
                )
                resolved.turnCount > 0 -> TurnTestState(
                    isTesting = false,
                    feedback = "OK: ${resolved.turnCount} servidor(es) TURN + 3 STUN prontos para sincronizar com o Tesla.",
                    isError = false
                )
                else -> TurnTestState(
                    isTesting = false,
                    feedback = "Apenas 3 servidores STUN ativos (sem TURN). Para Hotspot CGNAT, cole a URL API da Metered.ca ou configure TURN manual.",
                    isError = true
                )
            }
        }
    }

    fun refreshDisplays() {
        displayMonitor.refresh()
    }

    fun refreshShizukuStatus() {
        ShizukuDisplayManager.refreshStatus()
    }

    fun handleShizukuBadgeClick(context: Context) {
        transientError.value = null
        when (ShizukuDisplayManager.refreshStatus()) {
            ShizukuStatus.ACTIVE -> Unit
            ShizukuStatus.UNAUTHORIZED -> {
                ShizukuDisplayManager.requestPermission()
            }
            ShizukuStatus.NOT_RUNNING -> {
                val opened = ShizukuDisplayManager.openShizukuAppIfInstalled(context)
                if (!opened) {
                    transientError.value = context.getString(R.string.error_shizuku_not_running)
                }
            }
        }
    }

    fun prepareOneClickStart(
        onDisplayReady: (displayId: Int, createdVirtualDisplay: Boolean) -> Unit
    ) {
        if (preparingVirtualDisplay.value) return
        transientError.value = null

        val current = uiState.value
        val appContext = getApplication<Application>()

        if (!current.isPinValid) {
            transientError.value = appContext.getString(R.string.error_invalid_pin)
            return
        }

        viewModelScope.launch {
            val freshDisplays = displayMonitor.refresh()
            val secondaryDisplays = freshDisplays.filter { it.isDexCandidate }

            if (secondaryDisplays.isNotEmpty()) {
                val preferredId = secondaryDisplays
                    .firstOrNull { it.displayId == current.settings.selectedDisplayId }
                    ?.displayId
                    ?: secondaryDisplays.first().displayId

                settingsRepository.saveSelectedDisplayId(preferredId)
                onDisplayReady(preferredId, false)
                return@launch
            }

            if (current.settings.allowPrimaryForTest) {
                onDisplayReady(Display.DEFAULT_DISPLAY, false)
                return@launch
            }

            when (ShizukuDisplayManager.refreshStatus()) {
                ShizukuStatus.ACTIVE -> {
                    preparingVirtualDisplay.value = true
                    var commandSucceeded = false
                    try {
                        val createdDisplay = displayMonitor.awaitSecondaryDisplay(
                            triggerAction = {
                                val ok = ShizukuDisplayManager.enableVirtualDisplay(current.settings.resolution)
                                commandSucceeded = ok
                                ok
                            },
                            settleDelayMs = 1000L,
                            timeoutMs = 6000L
                        )

                        if (createdDisplay != null && createdDisplay.displayId > Display.DEFAULT_DISPLAY) {
                            settingsRepository.saveSelectedDisplayId(createdDisplay.displayId)
                            onDisplayReady(createdDisplay.displayId, true)
                        } else {
                            if (commandSucceeded) {
                                ShizukuDisplayManager.disableVirtualDisplayAsync()
                                transientError.value = appContext.getString(R.string.error_virtual_display_timeout)
                            } else {
                                transientError.value = appContext.getString(R.string.error_shizuku_command_failed)
                            }
                        }
                    } finally {
                        preparingVirtualDisplay.value = false
                    }
                }
                ShizukuStatus.UNAUTHORIZED -> {
                    ShizukuDisplayManager.requestPermission()
                }
                ShizukuStatus.NOT_RUNNING -> {
                    transientError.value = appContext.getString(R.string.error_primary_blocked)
                }
            }
        }
    }

    fun cleanupVirtualDisplayIfNeeded() {
        ShizukuDisplayManager.disableVirtualDisplayAsync()
    }

    fun reportValidationError(message: String?) {
        transientError.value = message
    }

    override fun onCleared() {
        displayMonitor.stop()
        super.onCleared()
    }
}
