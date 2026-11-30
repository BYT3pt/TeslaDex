package com.example.ui

import android.app.Application
import android.view.Display
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.DisplayMonitor
import com.example.data.StreamSettingsRepository
import com.example.model.DisplayOption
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
    val displays: List<DisplayOption> = emptyList(),
    val effectiveSelectedDisplayId: Int? = null,
    val hasSecondaryDexDisplay: Boolean = false,
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val validationError: String? = null
) {
    val isWssUrlValid: Boolean
        get() {
            val trimmed = settings.wssUrl.trim()
            return trimmed.startsWith("wss://", ignoreCase = true) && trimmed.length > 9
        }

    val isPinValid: Boolean
        get() = settings.roomPin.matches(Regex("^[0-9]{4,8}$"))

    val isSelectedDisplayAllowed: Boolean
        get() {
            val id = effectiveSelectedDisplayId ?: return false
            val option = displays.firstOrNull { it.displayId == id } ?: return false
            return option.isDexCandidate || settings.allowPrimaryForTest
        }

    val canStartStreaming: Boolean
        get() = !telemetry.isActive && isWssUrlValid && isPinValid && isSelectedDisplayAllowed
}

class DexStreamViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = StreamSettingsRepository(application)
    private val displayMonitor = DisplayMonitor(application)
    private val transientError = MutableStateFlow<String?>(null)

    init {
        displayMonitor.start()
    }

    val uiState: StateFlow<DexStreamUiState> = combine(
        settingsRepository.settingsFlow,
        displayMonitor.displays,
        ScreenCaptureService.telemetry,
        transientError
    ) { settings, displays, telemetry, error ->
        val secondaryDisplays = displays.filter { it.isDexCandidate }
        val hasSecondary = secondaryDisplays.isNotEmpty()

        // Never auto-target Display.DEFAULT_DISPLAY when a Samsung DeX secondary display exists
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
            validationError = error ?: telemetry.errorMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = DexStreamUiState()
    )

    fun updateWssUrl(url: String) {
        transientError.value = null
        viewModelScope.launch {
            settingsRepository.saveWssUrl(url)
        }
    }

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

    fun reportValidationError(message: String?) {
        transientError.value = message
    }

    override fun onCleared() {
        displayMonitor.stop()
        super.onCleared()
    }
}
