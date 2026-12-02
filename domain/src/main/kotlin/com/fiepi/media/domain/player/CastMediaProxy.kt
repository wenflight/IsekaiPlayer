package com.fiepi.media.domain.player

import com.fiepi.media.domain.model.media.MediaFile
import com.fiepi.media.domain.model.source.MediaSource

interface CastMediaProxy {
    data class ProxiedSubtitle(
        val url: String,
        val title: String,
        val language: String?,
        val extension: String,
        val originalPath: String
    )

    data class ProxiedCastMedia(
        val videoUrl: String,
        val videoMimeType: String,
        val subtitles: List<ProxiedSubtitle>
    )

    fun start(): Int
    fun stop()
    fun isRunning(): Boolean
    fun getLanHost(): String?

    fun registerVideoAndSubtitles(
        video: MediaFile.Video,
        source: MediaSource
    ): ProxiedCastMedia?

    fun registerExtraSubtitle(
        uriString: String,
        title: String,
        extension: String,
        language: String? = null
    ): ProxiedSubtitle?
}
