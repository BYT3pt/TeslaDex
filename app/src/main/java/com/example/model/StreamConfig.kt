package com.example.model

enum class ResolutionPreset(
    val width: Int,
    val height: Int,
    val shortLabel: String
) {
    FHD_1080P(width = 1920, height = 1080, shortLabel = "1080p"),
    QHD_2K(width = 2560, height = 1440, shortLabel = "2K");

    companion object {
        fun fromName(value: String?): ResolutionPreset {
            return entries.firstOrNull { it.name == value } ?: QHD_2K
        }
    }
}

data class DisplayOption(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshRateHz: Int,
    val densityDpi: Int,
    val isPrimary: Boolean,
    val isDexCandidate: Boolean
)

enum class ConnectionState {
    IDLE,
    CONNECTING,
    STREAMING,
    RECONNECTING,
    ERROR
}

data class StreamTelemetry(
    val state: ConnectionState = ConnectionState.IDLE,
    val fps: Int = 0,
    val droppedFrames: Long = 0L,
    val sentFrames: Long = 0L,
    val bitrateKbps: Int = 0,
    val latencyMs: Int? = null,
    val viewerCount: Int = 0,
    val activeDisplayId: Int? = null,
    val activeResolution: ResolutionPreset = ResolutionPreset.QHD_2K,
    val activeQuality: Int = 80,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = state == ConnectionState.CONNECTING ||
            state == ConnectionState.STREAMING ||
            state == ConnectionState.RECONNECTING
}

data class StreamSettings(
    val wssUrl: String = "wss://meu-dex.onrender.com",
    val roomPin: String = "1234",
    val resolution: ResolutionPreset = ResolutionPreset.QHD_2K,
    val jpegQuality: Int = 80,
    val selectedDisplayId: Int = -1,
    val allowPrimaryForTest: Boolean = false
)
