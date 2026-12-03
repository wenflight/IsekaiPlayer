package com.fiepi.media.cast.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val ISEKAI_CAST_SERVICE_TYPE = "_isekaicast._tcp."
const val ISEKAI_CAST_DEFAULT_PORT = 8921
const val ISEKAI_CAST_PROTOCOL_VERSION = 1

val CastJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

@Serializable
data class CastDeviceInfo(
    val id: String,
    val name: String,
    val port: Int = ISEKAI_CAST_DEFAULT_PORT,
    val protocolVersion: Int = ISEKAI_CAST_PROTOCOL_VERSION,
    val appVersion: String = "1.0.7"
)

@Serializable
data class CastSubtitlePayload(
    val id: String,
    val url: String,
    val title: String,
    val language: String? = null,
    val extension: String = ""
)

@Serializable
data class CastLoadRequest(
    val title: String,
    val videoUrl: String,
    val positionMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val subtitles: List<CastSubtitlePayload> = emptyList(),
    val selectedSubtitleUrl: String? = null,
    val selectedEmbeddedSubId: Int? = null,
    val selectedAudioId: Int? = null,
    val subtitleDelayMs: Long = 0L,
    val videoScaleMode: String = "fit"
)

@Serializable
data class CastCommandRequest(
    val action: String,
    val positionMs: Long? = null,
    val offsetMs: Long? = null,
    val speed: Float? = null,
    val volume: Int? = null,
    val trackType: String? = null,
    val trackId: Int? = null,
    val delayMs: Long? = null,
    val scaleMode: String? = null,
    val subtitleUrl: String? = null,
    val subtitleTitle: String? = null,
    val subtitleLang: String? = null,
    val decoderMode: String? = null
)

@Serializable
data class CastTrackInfo(
    val id: Int,
    val type: String,
    val title: String = "",
    val language: String? = null,
    val selected: Boolean = false,
    val external: Boolean = false,
    val codec: String = ""
)

@Serializable
data class CastPlaybackState(
    val state: String = "idle",
    val title: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val volume: Int = 100,
    val subtitleDelayMs: Long = 0L,
    val videoScaleMode: String = "fit",
    val audioTracks: List<CastTrackInfo> = emptyList(),
    val subtitleTracks: List<CastTrackInfo> = emptyList(),
    val decoderMode: String = "auto",
    val hwdecCurrent: String = "",
    val errorMessage: String? = null
)
