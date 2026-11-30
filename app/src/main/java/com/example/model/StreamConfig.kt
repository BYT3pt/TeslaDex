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

data class HotspotNetworkInfo(
    val ipv4Address: String? = null,
    val interfaceName: String? = null,
    val isHotspotInterface: Boolean = false
) {
    val httpUrl: String?
        get() = ipv4Address?.let { "http://$it:8080" }

    val httpsNipIoUrl: String?
        get() = ipv4Address?.let { ip ->
            val dashed = ip.replace('.', '-')
            "https://$dashed.nip.io:8443"
        }
}

enum class ServerState {
    IDLE,
    STARTING,
    RUNNING,
    ERROR
}

data class StreamTelemetry(
    val state: ServerState = ServerState.IDLE,
    val fps: Int = 0,
    val droppedFrames: Long = 0L,
    val sentFrames: Long = 0L,
    val throughputMBps: Float = 0f,
    val viewerCount: Int = 0,
    val httpPort: Int = 8080,
    val httpsPort: Int? = null,
    val activeDisplayId: Int? = null,
    val activeResolution: ResolutionPreset = ResolutionPreset.QHD_2K,
    val activeQuality: Int = 75,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = state == ServerState.STARTING || state == ServerState.RUNNING
}

data class StreamSettings(
    val roomPin: String = "",
    val resolution: ResolutionPreset = ResolutionPreset.QHD_2K,
    val jpegQuality: Int = 75,
    val selectedDisplayId: Int = -1,
    val allowPrimaryForTest: Boolean = false
)
