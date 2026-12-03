package com.fiepi.media.app.cast

import com.fiepi.media.cast.protocol.CastPlaybackState

enum class CastDeviceType {
    ISEKAI_CAST,
    DLNA
}

data class CastDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val type: CastDeviceType,
    val avTransportControlUrl: String? = null,
    val renderingControlUrl: String? = null,
    val avTransportServiceType: String = "urn:schemas-upnp-org:service:AVTransport:1",
    val renderingServiceType: String = "urn:schemas-upnp-org:service:RenderingControl:1"
)

data class CastUiState(
    val isScanning: Boolean = false,
    val devices: List<CastDevice> = emptyList(),
    val selectedDevice: CastDevice? = null,
    val activeDevice: CastDevice? = null,
    val playbackState: CastPlaybackState = CastPlaybackState(),
    val isConnecting: Boolean = false,
    val pendingDirectCast: Boolean = false,
    val errorMessage: String? = null,
    val lastManualHost: String = ""
) {
    val targetDevice: CastDevice?
        get() = activeDevice ?: selectedDevice
}
