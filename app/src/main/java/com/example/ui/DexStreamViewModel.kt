package com.example.ui

import android.app.Application
import android.view.Display
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.DisplayMonitor
import com.example.data.HotspotNetworkMonitor
import com.example.data.StreamSettingsRepository
import com.example.model.DisplayOption
import com.example.model.HotspotNetworkInfo
import com.example.model.ResolutionPreset
import com.example.model.StreamSettings
import com.example.model.StreamTelemetry
import com.example.service.ScreenCaptureService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DexStreamUiState(
    val settings: StreamSettings = StreamSettings(),
    val networkInfo: HotspotNetworkInfo = HotspotNetworkInfo(),
    val displays: List<DisplayOption> = emptyList(),
    val effectiveSelectedDisplayId: Int? = null,
    val hasSecondaryDexDisplay: Boolean = false,
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val validationError: String? = null
) {
    // PIN is optional: empty means direct immediate connection; otherwise 4 to 8 digits
    val isPinValid: Boolean
        get() = settings.roomPin.isEmpty() || settings.roomPin.matches(Regex("^[0-9]{4,8}$"))

    val isSelectedDisplayAllowed: Boolean
        get() {
            val id = effectiveSelectedDisplayId ?: return false
            val option = displays.firstOrNull { it.displayId == id } ?: return false
            return option.isDexCandidate || settings.allowPrimaryForTest
        }

    val canStartServer: Boolean
        get() = !telemetry.isActive && isPinValid && isSelectedDisplayAllowed
}

class DexStreamViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = StreamSettingsRepository(application)
    private val displayMonitor = DisplayMonitor(application)
    private val networkMonitor = HotspotNetworkMonitor(application)
    private val transientError = MutableStateFlow<String?>(null)

    init {
        displayMonitor.start()
        networkMonitor.start()
    }

    val uiState: StateFlow<DexStreamUiState> = combine(
        settingsRepository.settingsFlow,
        networkMonitor.networkInfo,
        displayMonitor.displays,
        ScreenCaptureService.telemetry,
        transientError
    ) { settings, networkInfo, displays, telemetry, error ->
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
            networkInfo = networkInfo,
            displays = displays,
            effectiveSelectedDisplayId = resolvedDisplayId,
            hasSecondaryDexDisplay = hasSecondary,
            telemetry = telemetry,
            validationError = error ?: telemetry.errorMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = DexStreamUiState()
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

    fun updateJpegQuality(quality: Int) {
        val clamped = quality.coerceIn(60, 90)
        viewModelScope.launch {
            settingsRepository.saveJpegQuality(clamped)
        }
        if (uiState.value.telemetry.isActive) {
            val ctx = getApplication<Application>()
            ctx.startService(ScreenCaptureService.createUpdateQualityIntent(ctx, clamped))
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

    fun refreshDisplays() {
        displayMonitor.refresh()
    }

    fun refreshNetwork() {
        networkMonitor.refresh()
    }

    fun reportValidationError(message: String?) {
        transientError.value = message
    }

    override fun onCleared() {
        displayMonitor.stop()
        networkMonitor.stop()
        super.onCleared()
    }
}
