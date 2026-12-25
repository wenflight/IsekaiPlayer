package com.fiepi.media.tvreceiver

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.view.Surface
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.fiepi.media.cast.protocol.CastCommandRequest
import com.fiepi.media.cast.protocol.CastLoadRequest
import com.fiepi.media.cast.protocol.CastPlaybackState
import com.fiepi.media.cast.protocol.CastSubtitlePayload
import com.fiepi.media.cast.protocol.CastTrackInfo
import com.fiepi.media.ffmpeg.decoder.FFmpegAudioRenderer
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToLong

@OptIn(UnstableApi::class)
class TvMpvPlayer(
    context: Context,
    private val onPlaybackStoppedOrEnded: () -> Unit = {},
    private val onCuesChanged: (List<Cue>) -> Unit = {},
    private val onVideoSizeChanged: (width: Int, height: Int, pixelRatio: Float) -> Unit = { _, _, _ -> },
    private val onScaleModeChanged: (String) -> Unit = {}
) {
    companion object {
        const val MODE_EXO = "exo"
        const val MODE_EMBED = "embed"
        const val MODE_AUTO = "auto"
        const val MODE_COPY = "copy"
        const val MODE_SW = "sw"
        const val MODE_VULKAN = "vulkan"

        private const val PREFS_NAME = "tv_receiver_prefs"
        private const val KEY_DECODER_MODE = "decoder_mode_v2"
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var currentDecoderMode: String = normalizeMode(prefs.getString(KEY_DECODER_MODE, MODE_EXO))
    private val _state = MutableStateFlow(CastPlaybackState(decoderMode = currentDecoderMode))
    val state: StateFlow<CastPlaybackState> = _state.asStateFlow()

    // Shared surface state
    private var attachedSurfaceView: SurfaceView? = null
    private var attachedSurface: Surface? = null
    private var surfaceSize: Pair<Int, Int>? = null

    @Volatile
    private var pendingLoadRequest: CastLoadRequest? = null

    @Volatile
    private var lastLoadRequest: CastLoadRequest? = null

    // ExoPlayer engine state
    private var exoPlayer: ExoPlayer? = null
    private var exoProgressJob: Job? = null
    private val exoSubtitleConfigs = mutableListOf<MediaItem.SubtitleConfiguration>()
    private val exoAudioTracks = mutableMapOf<Int, Pair<TrackGroup, Int>>()
    private val exoSubTracks = mutableMapOf<Int, Pair<TrackGroup, Int>>()
    private var pendingExoAudioId: Int? = null
    private var pendingExoSubId: Int? = null

    // mpv engine state (lazily created only when non-ExoPlayer mode is selected)
    private var mpvController: MpvController? = null
    private var mpvEventsJob: Job? = null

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

    private val exoListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            syncExoPlaybackState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncExoPlaybackState()
        }

        override fun onTracksChanged(tracks: Tracks) {
            updateExoTracks(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            onCuesChanged(cueGroup.cues)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            onVideoSizeChanged(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
        }

        override fun onPlayerError(error: PlaybackException) {
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    errorMessage = "ExoPlayer: ${error.errorCodeName} - ${error.localizedMessage ?: error.message ?: "播放失败"}"
                )
            }
        }
    }

    init {
        if (currentDecoderMode != MODE_EXO) {
            scope.launch {
                ensureMpvController()
            }
        }
    }

    private fun normalizeMode(mode: String?): String {
        return when (mode) {
            MODE_EXO, MODE_EMBED, MODE_AUTO, MODE_COPY, MODE_SW, MODE_VULKAN -> mode
            else -> MODE_EXO
        }
    }

    private fun isExoMode(): Boolean = currentDecoderMode == MODE_EXO

    // --- Engine lifecycle ---

    private fun ensureExoPlayer(): ExoPlayer {
        exoPlayer?.let { existing ->
            attachedSurfaceView?.let { existing.setVideoSurfaceView(it) }
            return existing
        }

        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>
            ) {
                super.buildAudioRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out
                )
                if (extensionRendererMode != EXTENSION_RENDERER_MODE_OFF) {
                    val idx = if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) 0 else out.size
                    out.add(idx, FFmpegAudioRenderer(eventHandler, eventListener, audioSink))
                }
            }
        }.apply {
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            setEnableDecoderFallback(true)
        }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)

        val player = ExoPlayer.Builder(appContext, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
        player.addListener(exoListener)
        attachedSurfaceView?.let { player.setVideoSurfaceView(it) }
        exoPlayer = player
        return player
    }

    private fun releaseExoPlayer() {
        exoProgressJob?.cancel()
        exoProgressJob = null
        exoAudioTracks.clear()
        exoSubTracks.clear()
        exoSubtitleConfigs.clear()
        pendingExoAudioId = null
        pendingExoSubId = null
        onCuesChanged(emptyList())
        onVideoSizeChanged(0, 0, 1f)
        val player = exoPlayer ?: return
        exoPlayer = null
        attachedSurfaceView?.let {
            runCatching { player.clearVideoSurfaceView(it) }
        }
        player.removeListener(exoListener)
        player.release()
    }

    private suspend fun ensureMpvController(): MpvController {
        mpvController?.let { return it }
        val controller = MpvController(appContext, MpvConfigProvider(appContext))
        controller.addLogObserver(logObserver)
        mpvController = controller
        controller.initialize(buildMpvConfig(currentDecoderMode))
        attachedSurface?.let { controller.attachSurface(it) }
        surfaceSize?.let { (w, h) -> controller.setSurfaceSize(w, h) }
        observeMpvEvents(controller)
        return controller
    }

    private suspend fun releaseMpvController() {
        mpvEventsJob?.cancel()
        mpvEventsJob = null
        val controller = mpvController ?: return
        mpvController = null
        controller.removeLogObserver(logObserver)
        controller.destroy()
    }

    // --- ExoPlayer helpers ---

    private fun syncExoPlaybackState() {
        val player = exoPlayer ?: return
        val currentState = _state.value
        if (currentState.state == "idle") return

        val pState = player.playbackState
        val isBuffering = pState == Player.STATE_BUFFERING
        val isEnded = pState == Player.STATE_ENDED
        val isPlaying = player.isPlaying
        val nextState = when {
            pState == Player.STATE_IDLE -> "idle"
            isBuffering && currentState.state == "loading" -> "loading"
            isEnded -> "paused"
            isPlaying || (isBuffering && player.playWhenReady) -> "playing"
            else -> "paused"
        }

        val durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: currentState.durationMs
        val posMs = player.currentPosition.coerceAtLeast(0L)
        val videoCodec = player.videoFormat?.sampleMimeType?.substringAfter('/') ?: "MediaCodec"
        val hwInfo = if (player.videoFormat != null) "ExoPlayer ($videoCodec)" else currentState.hwdecCurrent

        _state.update {
            it.copy(
                state = nextState,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                positionMs = posMs,
                durationMs = durationMs,
                hwdecCurrent = hwInfo,
                errorMessage = if (nextState == "playing") null else it.errorMessage
            )
        }

        if (nextState != "idle" && !isEnded) {
            ensureExoProgressTicker()
        } else if (isEnded) {
            exoProgressJob?.cancel()
            exoProgressJob = null
        }
    }

    private fun ensureExoProgressTicker() {
        if (exoProgressJob?.isActive == true) return
        exoProgressJob = scope.launch {
            while (isActive) {
                val player = exoPlayer ?: break
                if (_state.value.state == "idle") break
                val posMs = player.currentPosition.coerceAtLeast(0L)
                val durMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: _state.value.durationMs
                val videoCodec = player.videoFormat?.sampleMimeType?.substringAfter('/')
                _state.update { cur ->
                    cur.copy(
                        positionMs = posMs,
                        durationMs = durMs,
                        hwdecCurrent = if (videoCodec != null) "ExoPlayer ($videoCodec)" else cur.hwdecCurrent
                    )
                }
                delay(500L)
            }
        }
    }

    private fun updateExoTracks(tracks: Tracks) {
        exoAudioTracks.clear()
        exoSubTracks.clear()
        val audioList = mutableListOf<CastTrackInfo>()
        val subList = mutableListOf<CastTrackInfo>()
        var audioCounter = 1
        var subCounter = 1

        for (group in tracks.groups) {
            when (group.type) {
                C.TRACK_TYPE_AUDIO -> {
                    for (i in 0 until group.length) {
                        val format = group.getTrackFormat(i)
                        val id = audioCounter++
                        exoAudioTracks[id] = group.mediaTrackGroup to i
                        audioList.add(
                            CastTrackInfo(
                                id = id,
                                type = "audio",
                                title = format.label?.takeIf { it.isNotBlank() } ?: "音轨 $id",
                                language = format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED },
                                selected = group.isTrackSelected(i),
                                external = false,
                                codec = format.sampleMimeType ?: ""
                            )
                        )
                    }
                }

                C.TRACK_TYPE_TEXT -> {
                    for (i in 0 until group.length) {
                        val format = group.getTrackFormat(i)
                        val id = subCounter++
                        exoSubTracks[id] = group.mediaTrackGroup to i
                        val isExt = format.id?.startsWith("ext:") == true
                        subList.add(
                            CastTrackInfo(
                                id = id,
                                type = "sub",
                                title = format.label?.takeIf { it.isNotBlank() } ?: "字幕 $id",
                                language = format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED },
                                selected = group.isTrackSelected(i),
                                external = isExt,
                                codec = format.sampleMimeType ?: ""
                            )
                        )
                    }
                }
            }
        }

        _state.update { it.copy(audioTracks = audioList, subtitleTracks = subList) }

        val player = exoPlayer ?: return
        val wantedAudioId = pendingExoAudioId
        if (wantedAudioId != null && audioList.isNotEmpty()) {
            pendingExoAudioId = null
            exoAudioTracks[wantedAudioId]?.let { (tg, idx) ->
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(tg, listOf(idx)))
                    .build()
            }
        }

        val wantedSubId = pendingExoSubId
        if (wantedSubId != null && subList.isNotEmpty()) {
            pendingExoSubId = null
            exoSubTracks[wantedSubId]?.let { (tg, idx) ->
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(tg, listOf(idx)))
                    .build()
            }
        }
    }

    private fun subtitleMimeType(extension: String, url: String): String {
        val ext = extension.ifBlank { url.substringAfterLast('.', "").substringBefore('?') }.lowercase()
        return when (ext) {
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "vtt", "webvtt" -> MimeTypes.TEXT_VTT
            "ttml", "dfxp", "xml" -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    private fun buildExoSubtitleConfig(sub: CastSubtitlePayload, isSelected: Boolean): MediaItem.SubtitleConfiguration {
        val builder = MediaItem.SubtitleConfiguration.Builder(sub.url.toUri())
            .setId("ext:${sub.id}")
            .setMimeType(subtitleMimeType(sub.extension, sub.url))
            .setLabel(sub.title.ifBlank { "外挂字幕" })
            .setLanguage(sub.language?.takeIf { it.isNotBlank() })
        if (isSelected) {
            builder.setSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED)
        }
        return builder.build()
    }

    private fun buildExoMediaItem(url: String, subs: List<MediaItem.SubtitleConfiguration>): MediaItem {
        val uri = if (url.startsWith("/")) Uri.fromFile(java.io.File(url)) else url.toUri()
        val builder = MediaItem.Builder().setUri(uri)
        if (url.contains(".m3u8", ignoreCase = true)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        if (subs.isNotEmpty()) {
            builder.setSubtitleConfigurations(subs)
        }
        return builder.build()
    }

    private fun applyExoScaleMode(mode: String, player: ExoPlayer) {
        onScaleModeChanged(mode)
        player.videoScalingMode = when (mode) {
            "fill" -> C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            else -> C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
    }

    private fun loadExo(request: CastLoadRequest): CastPlaybackState {
        val player = ensureExoPlayer()
        exoProgressJob?.cancel()
        onCuesChanged(emptyList())

        exoSubtitleConfigs.clear()
        request.subtitles.forEach { sub ->
            val selected = request.selectedSubtitleUrl != null && sub.url == request.selectedSubtitleUrl
            exoSubtitleConfigs.add(buildExoSubtitleConfig(sub, selected))
        }
        if (request.selectedSubtitleUrl != null && request.subtitles.none { it.url == request.selectedSubtitleUrl }) {
            exoSubtitleConfigs.add(
                buildExoSubtitleConfig(
                    CastSubtitlePayload(
                        id = "selected",
                        url = request.selectedSubtitleUrl!!,
                        title = "外挂字幕"
                    ),
                    isSelected = true
                )
            )
        }

        pendingExoAudioId = request.selectedAudioId
        pendingExoSubId = if (request.selectedSubtitleUrl == null) request.selectedEmbeddedSubId else null

        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .clearOverrides()
            .build()

        applyExoScaleMode(request.videoScaleMode, player)
        val speed = request.playbackSpeed.takeIf { it > 0f } ?: 1f
        player.playbackParameters = PlaybackParameters(speed, 1f)
        player.volume = (_state.value.volume.coerceIn(0, 100) / 100f)

        val item = buildExoMediaItem(request.videoUrl, exoSubtitleConfigs)
        if (request.positionMs > 0L) {
            player.setMediaItem(item, request.positionMs)
        } else {
            player.setMediaItem(item)
        }
        player.playWhenReady = true
        player.prepare()
        ensureExoProgressTicker()
        return _state.value
    }

    // --- mpv engine helpers ---

    private fun buildMpvConfig(mode: String): MpvConfig {
        val (vo, gpuApi, hwdec) = when (mode) {
            MODE_EMBED -> Triple("mediacodec_embed", "opengl", "mediacodec,no")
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
                    volume = _state.value.volume.toDouble(),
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

    private fun observeMpvEvents(controller: MpvController) {
        mpvEventsJob?.cancel()
        mpvEventsJob = scope.launch {
            controller.getEvents().collect { event ->
                if (isExoMode()) return@collect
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
                            refreshMpvTracks()
                        }
                    }

                    is MpvEventData.Event -> {
                        when (event.eventId) {
                            MpvEvent.MPV_EVENT_FILE_LOADED -> onMpvFileLoaded()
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

    private suspend fun onMpvFileLoaded() {
        val controller = mpvController ?: return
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
        controller.pause(false)

        if (req != null) {
            controller.setSpeed(req.playbackSpeed.toDouble())
            controller.setPropertyString("sub-delay", (req.subtitleDelayMs / 1000.0).toString())
            applyMpvScaleMode(controller, req.videoScaleMode)

            req.selectedAudioId?.let { aid ->
                controller.selectTrack("aid", aid.toString())
            }

            val selectedSubUrl = req.selectedSubtitleUrl
            if (selectedSubUrl != null) {
                controller.selectTrack("sid", "no")
                val preferred = req.subtitles.firstOrNull { it.url == selectedSubUrl }
                if (preferred != null) {
                    controller.addSubtitle(preferred.url, preferred.language)
                } else {
                    controller.addSubtitle(selectedSubUrl, null)
                }
                req.subtitles.filter { it.url != selectedSubUrl }.forEach { sub ->
                    controller.addSubtitle(sub.url, sub.language)
                }
            } else {
                req.subtitles.forEach { sub ->
                    controller.addSubtitle(sub.url, sub.language)
                }
                req.selectedEmbeddedSubId?.let { sid ->
                    controller.selectTrack("sid", sid.toString())
                }
            }
        }

        refreshMpvTracks()
    }

    private suspend fun refreshMpvTracks() {
        val controller = mpvController ?: return
        val rawTracks = controller.getTrackList()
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

    private suspend fun applyMpvScaleMode(controller: MpvController, mode: String) {
        onScaleModeChanged("fit")
        when (mode) {
            "fill" -> {
                controller.setPropertyString("video-unscaled", "no")
                controller.setPropertyString("panscan", "1.0")
            }
            "original" -> {
                controller.setPropertyString("video-unscaled", "yes")
                controller.setPropertyString("panscan", "0.0")
            }
            else -> {
                controller.setPropertyString("video-unscaled", "no")
                controller.setPropertyString("panscan", "0.0")
            }
        }
    }

    // --- Unified public control API ---

    suspend fun load(request: CastLoadRequest): CastPlaybackState = withContext(Dispatchers.Main.immediate) {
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
                hwdecCurrent = "",
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                errorMessage = null
            )
        }

        if (isExoMode()) {
            loadExo(request)
        } else {
            val controller = ensureMpvController()
            controller.isReady.first { it }
            controller.playFile(request.videoUrl, request.positionMs)
            _state.value
        }
    }

    suspend fun setDecoderMode(mode: String): CastPlaybackState = withContext(Dispatchers.Main.immediate) {
        val normalized = normalizeMode(mode)
        if (normalized == currentDecoderMode && (isExoMode() || _state.value.hwdecCurrent.isNotBlank())) {
            return@withContext _state.value
        }

        val previousMode = currentDecoderMode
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
                isBuffering = !isIdle,
                audioTracks = emptyList(),
                subtitleTracks = emptyList()
            )
        }

        if (previousMode == MODE_EXO && normalized != MODE_EXO) {
            releaseExoPlayer()
            val controller = ensureMpvController()
            controller.isReady.first { it }
        } else if (previousMode != MODE_EXO && normalized == MODE_EXO) {
            releaseMpvController()
            ensureExoPlayer()
        } else if (normalized != MODE_EXO) {
            val controller = ensureMpvController()
            controller.restart(buildMpvConfig(normalized))
            controller.isReady.first { it }
        }

        if (!isIdle && activeReq != null) {
            val reloaded = activeReq.copy(
                positionMs = resumePos,
                playbackSpeed = _state.value.playbackSpeed,
                subtitleDelayMs = _state.value.subtitleDelayMs,
                videoScaleMode = _state.value.videoScaleMode
            )
            load(reloaded)
        } else {
            _state.value
        }
    }

    suspend fun executeCommand(cmd: CastCommandRequest): CastPlaybackState = withContext(Dispatchers.Main.immediate) {
        if (cmd.action == "set_decoder_mode") {
            return@withContext cmd.decoderMode?.let { setDecoderMode(it) } ?: _state.value
        }
        if (cmd.action == "stop") {
            return@withContext stop()
        }

        if (isExoMode()) {
            executeExoCommand(cmd)
        } else {
            executeMpvCommand(cmd)
        }
    }

    private fun executeExoCommand(cmd: CastCommandRequest): CastPlaybackState {
        val player = exoPlayer ?: return _state.value
        when (cmd.action) {
            "play" -> {
                player.playWhenReady = true
                player.play()
            }
            "pause" -> {
                player.playWhenReady = false
                player.pause()
            }
            "toggle_play" -> {
                if (player.isPlaying) {
                    player.playWhenReady = false
                    player.pause()
                } else {
                    player.playWhenReady = true
                    player.play()
                }
            }
            "seek" -> cmd.positionMs?.let { target ->
                val clamped = target.coerceAtLeast(0L)
                player.seekTo(clamped)
                _state.update { it.copy(positionMs = clamped) }
            }
            "seek_by" -> cmd.offsetMs?.let { offset ->
                val target = (player.currentPosition.coerceAtLeast(0L) + offset).coerceAtLeast(0L)
                player.seekTo(target)
                _state.update { it.copy(positionMs = target) }
            }
            "set_speed" -> cmd.speed?.let { sp ->
                val safe = sp.coerceIn(0.25f, 4f)
                player.playbackParameters = PlaybackParameters(safe, 1f)
                _state.update { it.copy(playbackSpeed = safe) }
            }
            "set_volume" -> cmd.volume?.let { vol ->
                val clamped = vol.coerceIn(0, 100)
                player.volume = clamped / 100f
                _state.update { it.copy(volume = clamped) }
            }
            "select_track" -> {
                val trackId = cmd.trackId
                when (cmd.trackType) {
                    "audio" -> if (trackId != null) {
                        val builder = player.trackSelectionParameters.buildUpon()
                        if (trackId < 0) {
                            builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        } else {
                            exoAudioTracks[trackId]?.let { (tg, idx) ->
                                builder.setOverrideForType(TrackSelectionOverride(tg, listOf(idx)))
                            }
                        }
                        player.trackSelectionParameters = builder.build()
                    }
                    "sub" -> if (trackId != null) {
                        val builder = player.trackSelectionParameters.buildUpon()
                        when (trackId) {
                            -1 -> {
                                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                onCuesChanged(emptyList())
                            }
                            -2 -> {
                                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            }
                            else -> {
                                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                exoSubTracks[trackId]?.let { (tg, idx) ->
                                    builder.setOverrideForType(TrackSelectionOverride(tg, listOf(idx)))
                                }
                            }
                        }
                        player.trackSelectionParameters = builder.build()
                    }
                }
                updateExoTracks(player.currentTracks)
            }
            "set_sub_delay" -> cmd.delayMs?.let { delayMs ->
                _state.update { it.copy(subtitleDelayMs = delayMs) }
            }
            "set_scale_mode" -> cmd.scaleMode?.let { mode ->
                applyExoScaleMode(mode, player)
                _state.update { it.copy(videoScaleMode = mode) }
            }
            "add_subtitle" -> cmd.subtitleUrl?.let { url ->
                val activeUrl = lastLoadRequest?.videoUrl ?: return@let
                val pos = player.currentPosition.coerceAtLeast(0L)
                val wasPlaying = player.playWhenReady

                val updatedConfigs = exoSubtitleConfigs.map { old ->
                    old.buildUpon().setSelectionFlags(0).build()
                }.toMutableList()
                updatedConfigs.add(
                    buildExoSubtitleConfig(
                        CastSubtitlePayload(
                            id = "extra_${updatedConfigs.size}",
                            url = url,
                            title = cmd.subtitleTitle ?: "外挂字幕",
                            language = cmd.subtitleLang
                        ),
                        isSelected = true
                    )
                )
                exoSubtitleConfigs.clear()
                exoSubtitleConfigs.addAll(updatedConfigs)

                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .build()
                player.setMediaItem(buildExoMediaItem(activeUrl, exoSubtitleConfigs), pos)
                player.playWhenReady = wasPlaying
                player.prepare()
            }
        }
        return _state.value
    }

    private suspend fun executeMpvCommand(cmd: CastCommandRequest): CastPlaybackState {
        val controller = ensureMpvController()
        controller.isReady.first { it }
        when (cmd.action) {
            "play" -> controller.pause(false)
            "pause" -> controller.pause(true)
            "toggle_play" -> {
                val paused = controller.getPropertyInt("pause") == 1
                controller.pause(!paused)
            }
            "seek" -> cmd.positionMs?.let { controller.seekTo(it, exact = false) }
            "seek_by" -> cmd.offsetMs?.let { offset ->
                val target = (_state.value.positionMs + offset).coerceAtLeast(0L)
                controller.seekTo(target, exact = false)
            }
            "set_speed" -> cmd.speed?.let { sp ->
                controller.setSpeed(sp.toDouble())
                _state.update { it.copy(playbackSpeed = sp) }
            }
            "set_volume" -> cmd.volume?.let { vol ->
                val clamped = vol.coerceIn(0, 100)
                controller.setVolume(clamped.toDouble())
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
                    controller.selectTrack(mpvType, value)
                    refreshMpvTracks()
                }
            }
            "set_sub_delay" -> cmd.delayMs?.let { delayMs ->
                controller.setPropertyString("sub-delay", (delayMs / 1000.0).toString())
                _state.update { it.copy(subtitleDelayMs = delayMs) }
            }
            "set_scale_mode" -> cmd.scaleMode?.let { mode ->
                applyMpvScaleMode(controller, mode)
                _state.update { it.copy(videoScaleMode = mode) }
            }
            "add_subtitle" -> cmd.subtitleUrl?.let { url ->
                controller.selectTrack("sid", "no")
                controller.addSubtitle(url, cmd.subtitleLang)
                refreshMpvTracks()
            }
        }
        return _state.value
    }

    suspend fun stop(): CastPlaybackState = withContext(Dispatchers.Main.immediate) {
        pendingLoadRequest = null
        lastLoadRequest = null
        if (isExoMode()) {
            exoProgressJob?.cancel()
            exoProgressJob = null
            onCuesChanged(emptyList())
            onVideoSizeChanged(0, 0, 1f)
            exoPlayer?.apply {
                playWhenReady = false
                stop()
                clearMediaItems()
            }
        } else {
            mpvController?.command("stop")
        }
        val keepVol = _state.value.volume
        _state.value = CastPlaybackState(decoderMode = currentDecoderMode, volume = keepVol)
        onPlaybackStoppedOrEnded()
        _state.value
    }

    fun attachSurfaceView(surfaceView: SurfaceView) {
        attachedSurfaceView = surfaceView
        if (isExoMode()) {
            exoPlayer?.setVideoSurfaceView(surfaceView)
        }
    }

    fun attachSurface(surface: Surface) {
        attachedSurface = surface
        scope.launch {
            if (isExoMode()) {
                attachedSurfaceView?.let { exoPlayer?.setVideoSurfaceView(it) }
            } else {
                mpvController?.attachSurface(surface)
            }
        }
    }

    fun setSurfaceSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            surfaceSize = width to height
        }
        scope.launch {
            if (!isExoMode()) {
                mpvController?.setSurfaceSize(width, height)
            }
        }
    }

    fun detachSurface() {
        attachedSurface = null
        scope.launch {
            if (isExoMode()) {
                attachedSurfaceView?.let { sv ->
                    runCatching { exoPlayer?.clearVideoSurfaceView(sv) }
                }
            } else {
                mpvController?.detachSurface()
            }
        }
    }

    /**
     * 在启动独立进程 :scrcpy 无线镜像前彻底释放宿主当前的 Media3/ExoPlayer 或 mpv 硬解实例，
     * 避免荣耀智慧屏 LOK-350（鸿鹄 818）出现双路硬解冲突。
     */
    fun releaseForExternalMirror() {
        pendingLoadRequest = null
        lastLoadRequest = null
        releaseExoPlayer()
        val keepVol = _state.value.volume
        _state.value = CastPlaybackState(decoderMode = currentDecoderMode, volume = keepVol)
        scope.launch {
            releaseMpvController()
        }
        onPlaybackStoppedOrEnded()
    }

    fun destroy() {
        exoProgressJob?.cancel()
        exoProgressJob = null
        exoPlayer?.release()
        exoPlayer = null
        scope.launch {
            releaseMpvController()
            scope.cancel()
        }
    }
}
