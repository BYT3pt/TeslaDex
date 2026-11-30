package com.example.model

enum class ResolutionPreset(
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val maxBitrateBps: Int,
    val shortLabel: String
) {
    FHD_1080P(
        width = 1920,
        height = 1080,
        targetFps = 60,
        maxBitrateBps = 12_000_000,
        shortLabel = "1080p"
    ),
    QHD_2K(
        width = 2560,
        height = 1440,
        targetFps = 60,
        maxBitrateBps = 20_000_000,
        shortLabel = "2K"
    );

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

data class IceCandidateCounts(
    val host: Int = 0,
    val srflx: Int = 0
) {
    val total: Int
        get() = host + srflx
}

enum class PeerSignalingState {
    IDLE,
    REGISTERING,
    WAITING_TESLA,
    NEGOTIATING,
    CONNECTED,
    ERROR
}

data class StreamTelemetry(
    val state: PeerSignalingState = PeerSignalingState.IDLE,
    val peerId: String = "dexlink-sender-1234",
    val fps: Int = 0,
    val bitrateMbps: Float = 0f,
    val iceState: String = "idle",
    val iceRouteLabel: String = "--",
    val activeCodec: String = "--",
    val iceCandidates: IceCandidateCounts = IceCandidateCounts(),
    val activeDisplayId: Int? = null,
    val activeResolution: ResolutionPreset = ResolutionPreset.QHD_2K,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = state == PeerSignalingState.REGISTERING ||
            state == PeerSignalingState.WAITING_TESLA ||
            state == PeerSignalingState.NEGOTIATING ||
            state == PeerSignalingState.CONNECTED
}

data class StreamSettings(
    val roomPin: String = "1234",
    val resolution: ResolutionPreset = ResolutionPreset.QHD_2K,
    val selectedDisplayId: Int = -1,
    val allowPrimaryForTest: Boolean = false
) {
    val senderPeerId: String
        get() = "dexlink-sender-${roomPin.ifBlank { "1234" }}"
}
