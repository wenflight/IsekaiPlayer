package com.fiepi.media.tvreceiver

import android.content.Context
import android.view.Surface
import com.fiepi.media.cast.protocol.CastCommandRequest
import com.fiepi.media.cast.protocol.CastLoadRequest
import com.fiepi.media.cast.protocol.CastPlaybackState
import com.fiepi.media.cast.protocol.CastTrackInfo
import com.fiepi.mpv.MpvLib
import com.fiepi.mpv.constants.MpvEvent
import com.fiepi.mpv.constants.MpvLogLevel
import com.fiepi.mpv.controller.MpvConfigProvider
import com.fiepi.mpv.controller.MpvController
import com.fiepi.mpv.model.MpvAudioConfig
import com.fiepi.mpv.model.MpvCacheConfig
import com.fiepi.mpv.model.MpvConfig
import com.fiepi.mpv.model.MpvDecoderConfig
import com.fiepi.mpv.model.MpvEventData
import com.fiepi.mpv.model.MpvRuntimeConfig
import com.fiepi.mpv.model.MpvStaticConfig
import com.fiepi.mpv.model.MpvSubtitleConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

class TvMpvPlayer(
    context: Context,
    private val onPlaybackStoppedOrEnded: () -> Unit = {}
) {
    companion object {
        const val MODE_AUTO = "auto"
        const val MODE_COPY = "copy"
        const val MODE_SW = "sw"
        const val MODE_VULKAN = "vulkan"

        private const val PREFS_NAME = "tv_receiver_prefs"
        private const val KEY_DECODER_MODE = "decoder_mode"
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mpvController = MpvController(appContext, MpvConfigProvider(appContext))

    private var currentDecoderMode: String = normalizeMode(prefs.getString(KEY_DECODER_MODE, MODE_AUTO))
    private val _state = MutableStateFlow(CastPlaybackState(decoderMode = currentDecoderMode))
    val state: StateFlow<CastPlaybackState> = _state.asStateFlow()

    @Volatile
    private var pendingLoadRequest: CastLoadRequest? = null

    @Volatile
    private var lastLoadRequest: CastLoadRequest? = null

    private val logObserver = object : MpvLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (level <= MpvLogLevel.MPV_LOG_LEVEL_ERROR && _state.value.state != "idle") {
                val lower = text.lowercase()
                if (lower.contains("vo") || lower.contains("hwdec") || lower.contains("ffmpeg") || lower.contains("opengl") || lower.contains("mediacodec")) {
                    _state.update { it.copy(errorMessage = "[$prefix] ${text.trim()}") }
                }
            }
        }
    }

    init {
        mpvController.addLogObserver(logObserver)
        scope.launch {
            mpvController.initialize(buildConfig(currentDecoderMode))
            observeMpvEvents()
        }
    }

    private fun normalizeMode(mode: String?): String {
        return when (mode) {
            MODE_COPY, MODE_SW, MODE_VULKAN, MODE_AUTO -> mode
            else -> MODE_AUTO
        }
    }

    private fun buildConfig(mode: String): MpvConfig {
        val (vo, gpuApi, hwdec) = when (mode) {
            MODE_COPY -> Triple("gpu", "opengl", "mediacodec-copy,no")
            MODE_SW -> Triple("gpu", "opengl", "no")
            MODE_VULKAN -> Triple("gpu-next", "vulkan", "mediacodec,mediacodec-copy,no")
            else -> Triple("gpu", "opengl", "mediacodec,mediacodec-copy,no")
        }

        return MpvConfig(
            static = MpvStaticConfig(
                vo = vo,
                gpuApi = gpuApi,
                profile = "fast",
                videoSync = "audio",
                audioOutput = "audiotrack,aaudio,opensles",
                tlsVerify = false,
                overrideProfile = false,
                androidDolbyVisionOutput = "",
                androidKeepVideoFrame = false
            ),
            runtime = MpvRuntimeConfig(
                decoder = MpvDecoderConfig(
                    hwdec = hwdec,
                    hwdecCodecs = "all",
                    framedrop = "vo",
                    deband = false,
                    hdrPassthrough = false
                ),
                audio = MpvAudioConfig(
                    volume = 100.0,
                    volumeMax = 100.0
                ),
                subtitle = MpvSubtitleConfig(
                    subAuto = "no",
                    subAssOverride = "scale",
                    blendSubtitles = "yes"
                ),
                cache = MpvCacheConfig(
                    demuxerMaxBytes = 32L * 1024 * 1024,
                    demuxerMaxBackBytes = 16L * 1024 * 1024,
                    cacheSecs = 20,
                    cacheBackSecs = 10
                )
            )
        )
    }

    private fun observeMpvEvents() {
        scope.launch {
            mpvController.getEvents().collect { event ->
                when (event) {
                    is MpvEventData.PropertyLong -> {
                        when (event.name) {
                            "time-pos" -> _state.update { it.copy(positionMs = event.value.coerceAtLeast(0L)) }
                            "duration" -> _state.update { it.copy(durationMs = event.value.coerceAtLeast(0L)) }
                        }
                    }

                    is MpvEventData.PropertyDouble -> {
                        when (event.name) {
                            "speed" -> _state.update { it.copy(playbackSpeed = event.value.toFloat()) }
                            "volume" -> _state.update { it.copy(volume = event.value.toInt().coerceIn(0, 100)) }
                            "sub-delay" -> _state.update { it.copy(subtitleDelayMs = (event.value * 1000.0).roundToLong()) }
                        }
                    }

                    is MpvEventData.PropertyBoolean -> {
                        when (event.name) {
                            "pause" -> _state.update { current ->
                                val isPaused = event.value
                                val nextState = if (current.state == "idle") "idle" else if (isPaused) "paused" else "playing"
                                current.copy(isPlaying = !isPaused, state = nextState)
                            }
                            "paused-for-cache" -> _state.update { it.copy(isBuffering = event.value) }
                            "eof-reached" -> if (event.value) {
                                _state.update { it.copy(isPlaying = false, state = "paused") }
                            }
                        }
                    }

                    is MpvEventData.PropertyString -> {
                        if (event.name == "hwdec-current") {
                            _state.update { it.copy(hwdecCurrent = event.value) }
                        }
                    }

                    is MpvEventData.PropertyNone -> {
                        if (event.name == "track-list") {
                            refreshTracks()
                        }
                    }

                    is MpvEventData.Event -> {
                        when (event.eventId) {
                            MpvEvent.MPV_EVENT_FILE_LOADED -> onFileLoaded()
                            MpvEvent.MPV_EVENT_END_FILE -> {
                                if (_state.value.state != "loading") {
                                    _state.update { it.copy(isPlaying = false) }
                                }
                            }
                        }
                    }

                    else -> {}
                }
            }
        }
    }

    private suspend fun onFileLoaded() {
        val req = pendingLoadRequest
        pendingLoadRequest = null

        _state.update {
            it.copy(
                state = "playing",
                isPlaying = true,
                isBuffering = false,
                errorMessage = null
            )
        }
        mpvController.pause(false)

        if (req != null) {
            mpvController.setSpeed(req.playbackSpeed.toDouble())
            mpvController.setPropertyString("sub-delay", (req.subtitleDelayMs / 1000.0).toString())
            applyScaleMode(req.videoScaleMode)

            req.selectedAudioId?.let { aid ->
                mpvController.selectTrack("aid", aid.toString())
            }

            val selectedSubUrl = req.selectedSubtitleUrl
            if (selectedSubUrl != null) {
                mpvController.selectTrack("sid", "no")
                val preferred = req.subtitles.firstOrNull { it.url == selectedSubUrl }
                if (preferred != null) {
                    mpvController.addSubtitle(preferred.url, preferred.language)
                } else {
                    mpvController.addSubtitle(selectedSubUrl, null)
                }
                req.subtitles.filter { it.url != selectedSubUrl }.forEach { sub ->
                    mpvController.addSubtitle(sub.url, sub.language)
                }
            } else {
                req.subtitles.forEach { sub ->
                    mpvController.addSubtitle(sub.url, sub.language)
                }
                req.selectedEmbeddedSubId?.let { sid ->
                    mpvController.selectTrack("sid", sid.toString())
                }
            }
        }

        refreshTracks()
    }

    private suspend fun refreshTracks() {
        val rawTracks = mpvController.getTrackList()
        val audio = mutableListOf<CastTrackInfo>()
        val sub = mutableListOf<CastTrackInfo>()

        for (item in rawTracks) {
            val isAlbumArt = item["albumart"] as? Boolean ?: false
            if (isAlbumArt) continue
            val type = item["type"] as? String ?: continue
            val info = CastTrackInfo(
                id = item["id"] as? Int ?: continue,
                type = type,
                title = item["title"] as? String ?: "",
                language = (item["lang"] as? String)?.takeIf { it.isNotBlank() },
                selected = item["selected"] as? Boolean ?: false,
                external = item["external"] as? Boolean ?: false,
                codec = item["codec"] as? String ?: ""
            )
            when (type) {
                "audio" -> audio.add(info)
                "sub" -> sub.add(info)
            }
        }
        _state.update { it.copy(audioTracks = audio, subtitleTracks = sub) }
    }

    suspend fun load(request: CastLoadRequest): CastPlaybackState {
        lastLoadRequest = request
        pendingLoadRequest = request
        _state.update {
            it.copy(
                state = "loading",
                title = request.title,
                positionMs = request.positionMs,
                isPlaying = false,
                isBuffering = true,
                playbackSpeed = request.playbackSpeed,
                subtitleDelayMs = request.subtitleDelayMs,
                videoScaleMode = request.videoScaleMode,
                decoderMode = currentDecoderMode,
                errorMessage = null
            )
        }
        mpvController.isReady.first { it }
        mpvController.playFile(request.videoUrl, request.positionMs)
        return _state.value
    }

    suspend fun setDecoderMode(mode: String): CastPlaybackState {
        val normalized = normalizeMode(mode)
        if (normalized == currentDecoderMode && _state.value.hwdecCurrent.isNotBlank()) {
            return _state.value
        }
        currentDecoderMode = normalized
        prefs.edit().putString(KEY_DECODER_MODE, normalized).apply()

        val activeReq = lastLoadRequest
        val resumePos = _state.value.positionMs.coerceAtLeast(0L)
        val isIdle = _state.value.state == "idle" || activeReq == null

        _state.update {
            it.copy(
                decoderMode = normalized,
                hwdecCurrent = "",
                errorMessage = null,
                isBuffering = !isIdle
            )
        }

        mpvController.restart(buildConfig(normalized))
        mpvController.isReady.first { it }

        if (!isIdle && activeReq != null) {
            val reloaded = activeReq.copy(
                positionMs = resumePos,
                playbackSpeed = _state.value.playbackSpeed,
                subtitleDelayMs = _state.value.subtitleDelayMs,
                videoScaleMode = _state.value.videoScaleMode
            )
            lastLoadRequest = reloaded
            pendingLoadRequest = reloaded
            mpvController.playFile(reloaded.videoUrl, resumePos)
        }
        return _state.value
    }

    suspend fun executeCommand(cmd: CastCommandRequest): CastPlaybackState {
        mpvController.isReady.first { it }
        when (cmd.action) {
            "play" -> mpvController.pause(false)
            "pause" -> mpvController.pause(true)
            "toggle_play" -> {
                val paused = mpvController.getPropertyInt("pause") == 1
                mpvController.pause(!paused)
            }
            "seek" -> cmd.positionMs?.let { mpvController.seekTo(it, exact = false) }
            "seek_by" -> cmd.offsetMs?.let { offset ->
                val target = (_state.value.positionMs + offset).coerceAtLeast(0L)
                mpvController.seekTo(target, exact = false)
            }
            "set_speed" -> cmd.speed?.let { sp ->
                mpvController.setSpeed(sp.toDouble())
                _state.update { it.copy(playbackSpeed = sp) }
            }
            "set_volume" -> cmd.volume?.let { vol ->
                val clamped = vol.coerceIn(0, 100)
                mpvController.setVolume(clamped.toDouble())
                _state.update { it.copy(volume = clamped) }
            }
            "select_track" -> {
                val mpvType = when (cmd.trackType) {
                    "audio" -> "aid"
                    "sub" -> "sid"
                    "video" -> "vid"
                    else -> null
                }
                val id = cmd.trackId
                if (mpvType != null && id != null) {
                    val value = when (id) {
                        -1 -> "no"
                        -2 -> "auto"
                        else -> id.toString()
                    }
                    mpvController.selectTrack(mpvType, value)
                    refreshTracks()
                }
            }
            "set_sub_delay" -> cmd.delayMs?.let { delayMs ->
                mpvController.setPropertyString("sub-delay", (delayMs / 1000.0).toString())
                _state.update { it.copy(subtitleDelayMs = delayMs) }
            }
            "set_scale_mode" -> cmd.scaleMode?.let { mode ->
                applyScaleMode(mode)
                _state.update { it.copy(videoScaleMode = mode) }
            }
            "set_decoder_mode" -> cmd.decoderMode?.let { mode ->
                setDecoderMode(mode)
            }
            "add_subtitle" -> cmd.subtitleUrl?.let { url ->
                mpvController.selectTrack("sid", "no")
                mpvController.addSubtitle(url, cmd.subtitleLang)
                refreshTracks()
            }
            "stop" -> stop()
        }
        return _state.value
    }

    suspend fun stop() {
        pendingLoadRequest = null
        lastLoadRequest = null
        mpvController.command("stop")
        _state.value = CastPlaybackState(decoderMode = currentDecoderMode)
        onPlaybackStoppedOrEnded()
    }

    private suspend fun applyScaleMode(mode: String) {
        when (mode) {
            "fill" -> {
                mpvController.setPropertyString("video-unscaled", "no")
                mpvController.setPropertyString("panscan", "1.0")
            }
            "original" -> {
                mpvController.setPropertyString("video-unscaled", "yes")
                mpvController.setPropertyString("panscan", "0.0")
            }
            else -> {
                mpvController.setPropertyString("video-unscaled", "no")
                mpvController.setPropertyString("panscan", "0.0")
            }
        }
    }

    fun attachSurface(surface: Surface) {
        scope.launch { mpvController.attachSurface(surface) }
    }

    fun setSurfaceSize(width: Int, height: Int) {
        scope.launch { mpvController.setSurfaceSize(width, height) }
    }

    fun detachSurface() {
        scope.launch { mpvController.detachSurface() }
    }

    fun destroy() {
        mpvController.removeLogObserver(logObserver)
        scope.launch { mpvController.destroy() }
    }
}
