package com.fiepi.media.app.cast

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.fiepi.media.app.R
import com.fiepi.media.app.service.CastKeepAliveService
import com.fiepi.media.cast.protocol.CastCommandRequest
import com.fiepi.media.cast.protocol.CastLoadRequest
import com.fiepi.media.cast.protocol.CastPlaybackState
import com.fiepi.media.cast.protocol.CastSubtitlePayload
import com.fiepi.media.domain.player.CastMediaProxy
import com.fiepi.media.domain.player.MediaPlayer
import com.fiepi.media.domain.player.model.TrackType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class CastSessionManager(
    private val context: Context,
    private val mediaPlayer: MediaPlayer,
    private val castMediaProxy: CastMediaProxy
) {
    private val dlnaClient = DlnaClient(context)
    private val isekaiCastClient = IsekaiCastClient(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val prefs by lazy {
        context.getSharedPreferences("cast_prefs", Context.MODE_PRIVATE)
    }

    private val _uiState = MutableStateFlow(
        CastUiState(
            lastManualHost = prefs.getString("last_manual_host", "") ?: ""
        )
    )
    val uiState: StateFlow<CastUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null
    private var pollJob: Job? = null
    private var directCastJob: Job? = null

    fun hasTargetDevice(): Boolean = _uiState.value.targetDevice != null

    fun ensureLocalPlaybackReady() {
        directCastJob?.cancel()
        directCastJob = null
        mediaPlayer.setSuppressLocalAutoPlay(false)
        _uiState.update { it.copy(pendingDirectCast = false) }
    }

    fun selectTargetDevice(device: CastDevice) {
        _uiState.update {
            it.copy(
                selectedDevice = device,
                errorMessage = null
            )
        }
    }

    fun clearSelectedDevice() {
        directCastJob?.cancel()
        directCastJob = null
        mediaPlayer.setSuppressLocalAutoPlay(false)
        _uiState.update {
            it.copy(
                selectedDevice = null,
                pendingDirectCast = false,
                isConnecting = false,
                errorMessage = null
            )
        }
    }

    fun connectManualTarget(hostInput: String, onConnected: () -> Unit = {}) {
        val trimmed = hostInput.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            _uiState.update { it.copy(isConnecting = true, errorMessage = null) }
            val device = isekaiCastClient.probeManualHost(trimmed)
            if (device != null) {
                prefs.edit().putString("last_manual_host", trimmed).apply()
                _uiState.update { state ->
                    val updatedList = (listOf(device) + state.devices).distinctBy { it.id }
                    state.copy(
                        isConnecting = false,
                        devices = updatedList,
                        selectedDevice = device,
                        lastManualHost = trimmed,
                        errorMessage = null
                    )
                }
                onConnected()
            } else {
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        errorMessage = context.getString(R.string.cast_error_connect_failed)
                    )
                }
            }
        }
    }

    fun armDirectCast() {
        if (_uiState.value.targetDevice == null) return
        directCastJob?.cancel()
        val baselineVersion = mediaPlayer.castContextReadyVersion.value
        mediaPlayer.setSuppressLocalAutoPlay(true)
        _uiState.update {
            it.copy(
                pendingDirectCast = true,
                isConnecting = true,
                errorMessage = null
            )
        }
        directCastJob = scope.launch {
            val ready = withTimeoutOrNull(15_000L) {
                mediaPlayer.castContextReadyVersion.first { it > baselineVersion }
            }
            val currentTarget = _uiState.value.targetDevice
            if (ready == null) {
                mediaPlayer.setSuppressLocalAutoPlay(false)
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        errorMessage = context.getString(R.string.cast_error_no_media)
                    )
                }
                return@launch
            }
            if (currentTarget == null) {
                mediaPlayer.setSuppressLocalAutoPlay(false)
                _uiState.update {
                    it.copy(
                        pendingDirectCast = false,
                        isConnecting = false
                    )
                }
                return@launch
            }
            startCastInternal(currentTarget)
        }
    }

    fun retryDirectCast() {
        val target = _uiState.value.targetDevice ?: return
        directCastJob?.cancel()
        directCastJob = scope.launch {
            startCastInternal(target)
        }
    }

    fun fallbackToLocalPlayback() {
        directCastJob?.cancel()
        directCastJob = null
        pollJob?.cancel()
        pollJob = null
        val resumePos = mediaPlayer.state.value.currentPosition.coerceAtLeast(0L)
        _uiState.update {
            it.copy(
                activeDevice = null,
                selectedDevice = null,
                pendingDirectCast = false,
                playbackState = CastPlaybackState(),
                isConnecting = false,
                errorMessage = null
            )
        }
        CastKeepAliveService.stop(context)
        mediaPlayer.resumeLocalPlayback(resumePos)
    }

    fun refreshDevices() {
        scanJob?.cancel()
        scanJob = scope.launch {
            _uiState.update { it.copy(isScanning = true, errorMessage = null) }
            val isekaiDeferred = async { isekaiCastClient.discoverDevices() }
            val dlnaDeferred = async { dlnaClient.discoverDevices() }
            val combined = (isekaiDeferred.await() + dlnaDeferred.await())
                .distinctBy { it.id }
                .sortedWith(compareBy<CastDevice> { it.type != CastDeviceType.ISEKAI_CAST }.thenBy { it.name })

            _uiState.update {
                it.copy(
                    isScanning = false,
                    devices = combined
                )
            }
        }
    }

    fun connectManualHost(hostInput: String) {
        val trimmed = hostInput.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            _uiState.update { it.copy(isConnecting = true, errorMessage = null) }
            val device = isekaiCastClient.probeManualHost(trimmed)
            if (device != null) {
                prefs.edit().putString("last_manual_host", trimmed).apply()
                _uiState.update { state ->
                    val updatedList = (listOf(device) + state.devices).distinctBy { it.id }
                    state.copy(
                        isConnecting = false,
                        devices = updatedList,
                        lastManualHost = trimmed
                    )
                }
                startCastInternal(device)
            } else {
                _uiState.update {
                    it.copy(
                        isConnecting = false,
                        errorMessage = context.getString(R.string.cast_error_connect_failed)
                    )
                }
            }
        }
    }

    fun startCast(device: CastDevice) {
        scope.launch {
            startCastInternal(device)
        }
    }

    private suspend fun startCastInternal(device: CastDevice) {
        val castContext = mediaPlayer.getCurrentCastContext()
        if (castContext == null) {
            _uiState.update { it.copy(errorMessage = context.getString(R.string.cast_error_no_media)) }
            return
        }

        val (video, source) = castContext
        val localState = mediaPlayer.state.value
        val startPositionMs = localState.currentPosition.coerceAtLeast(0L)
        val title = localState.mediaTitle?.takeIf { it.isNotBlank() } ?: video.name

        _uiState.update { it.copy(isConnecting = true, errorMessage = null) }
        mediaPlayer.pause()

        val proxied = kotlinx.coroutines.withContext(Dispatchers.IO) {
            castMediaProxy.registerVideoAndSubtitles(video, source)
        }
        if (proxied == null) {
            _uiState.update {
                it.copy(
                    isConnecting = false,
                    errorMessage = context.getString(R.string.cast_error_no_lan)
                )
            }
            return
        }

        val success: Boolean
        val initialRemoteState: CastPlaybackState

        if (device.type == CastDeviceType.ISEKAI_CAST) {
            val selectedSub = localState.subtitleTracks.firstOrNull { it.isSelected }
            val matchedExternalUrl = if (selectedSub != null && selectedSub.isExternal) {
                proxied.subtitles.firstOrNull { sub ->
                    selectedSub.title.contains(sub.title, ignoreCase = true) ||
                        sub.title.contains(selectedSub.title, ignoreCase = true)
                }?.url ?: proxied.subtitles.firstOrNull()?.url
            } else {
                null
            }
            val selectedEmbeddedSubId = if (selectedSub != null && !selectedSub.isExternal && selectedSub.id > 0) {
                selectedSub.id
            } else {
                null
            }
            val selectedAudioId = localState.audioTracks.firstOrNull { it.isSelected && it.id > 0 }?.id

            val loadReq = CastLoadRequest(
                title = title,
                videoUrl = proxied.videoUrl,
                positionMs = startPositionMs,
                playbackSpeed = localState.playbackSpeed,
                subtitles = proxied.subtitles.mapIndexed { idx, sub ->
                    CastSubtitlePayload(
                        id = idx.toString(),
                        url = sub.url,
                        title = sub.title,
                        language = sub.language,
                        extension = sub.extension
                    )
                },
                selectedSubtitleUrl = matchedExternalUrl,
                selectedEmbeddedSubId = selectedEmbeddedSubId,
                selectedAudioId = selectedAudioId,
                subtitleDelayMs = localState.subtitleDelay,
                videoScaleMode = "fit"
            )
            val resp = isekaiCastClient.load(device, loadReq)
            success = resp != null
            initialRemoteState = resp ?: CastPlaybackState(
                state = "loading",
                title = title,
                positionMs = startPositionMs,
                durationMs = localState.duration,
                isPlaying = true
            )
        } else {
            val srtSubUrl = proxied.subtitles.firstOrNull {
                it.extension.equals("srt", ignoreCase = true)
            }?.url
            val ok = dlnaClient.setAvTransportUriAndPlay(
                device = device,
                videoUrl = proxied.videoUrl,
                title = title,
                mimeType = proxied.videoMimeType,
                srtSubtitleUrl = srtSubUrl
            )
            if (ok && startPositionMs > 3000L) {
                delay(800L)
                dlnaClient.seekTo(device, startPositionMs)
            }
            success = ok
            initialRemoteState = CastPlaybackState(
                state = "playing",
                title = title,
                positionMs = startPositionMs,
                durationMs = localState.duration,
                isPlaying = ok
            )
        }

        if (!success) {
            castMediaProxy.stop()
            _uiState.update {
                it.copy(
                    isConnecting = false,
                    errorMessage = context.getString(R.string.cast_error_connect_failed)
                )
            }
            return
        }

        CastKeepAliveService.start(context, device.name, title)
        _uiState.update {
            it.copy(
                isConnecting = false,
                selectedDevice = device,
                activeDevice = device,
                pendingDirectCast = false,
                playbackState = initialRemoteState,
                errorMessage = null
            )
        }
        startPolling(device)
    }

    fun stopCast(syncPositionToPhone: Boolean = true) {
        val active = _uiState.value.activeDevice
        val lastPos = _uiState.value.playbackState.positionMs
        directCastJob?.cancel()
        directCastJob = null
        pollJob?.cancel()
        pollJob = null

        _uiState.update {
            it.copy(
                activeDevice = null,
                selectedDevice = null,
                pendingDirectCast = false,
                playbackState = CastPlaybackState(),
                isConnecting = false,
                errorMessage = null
            )
        }

        CastKeepAliveService.stop(context)

        scope.launch {
            if (active != null) {
                when (active.type) {
                    CastDeviceType.ISEKAI_CAST ->
                        isekaiCastClient.sendCommand(active, CastCommandRequest(action = "stop"))
                    CastDeviceType.DLNA -> dlnaClient.stop(active)
                }
            }
            castMediaProxy.stop()
            if (syncPositionToPhone) {
                mediaPlayer.resumeLocalPlayback(lastPos)
            } else {
                mediaPlayer.setSuppressLocalAutoPlay(false)
            }
        }
    }

    fun togglePlayPause() {
        val device = _uiState.value.activeDevice ?: return
        val currentlyPlaying = _uiState.value.playbackState.isPlaying
        scope.launch {
            when (device.type) {
                CastDeviceType.ISEKAI_CAST -> {
                    val action = if (currentlyPlaying) "pause" else "play"
                    isekaiCastClient.sendCommand(device, CastCommandRequest(action = action))?.let(::updateRemoteState)
                }
                CastDeviceType.DLNA -> {
                    val ok = if (currentlyPlaying) dlnaClient.pause(device) else dlnaClient.play(device)
                    if (ok) {
                        _uiState.update {
                            it.copy(playbackState = it.playbackState.copy(isPlaying = !currentlyPlaying))
                        }
                    }
                }
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val device = _uiState.value.activeDevice ?: return
        val target = positionMs.coerceAtLeast(0L)
        _uiState.update {
            it.copy(playbackState = it.playbackState.copy(positionMs = target))
        }
        scope.launch {
            when (device.type) {
                CastDeviceType.ISEKAI_CAST -> {
                    isekaiCastClient.sendCommand(device, CastCommandRequest(action = "seek", positionMs = target))
                        ?.let(::updateRemoteState)
                }
                CastDeviceType.DLNA -> {
                    dlnaClient.seekTo(device, target)
                }
            }
        }
    }

    fun seekBy(offsetMs: Long) {
        val current = _uiState.value.playbackState.positionMs
        val duration = _uiState.value.playbackState.durationMs
        val target = if (duration > 0L) {
            (current + offsetMs).coerceIn(0L, duration)
        } else {
            (current + offsetMs).coerceAtLeast(0L)
        }
        seekTo(target)
    }

    fun setVolume(volumePercent: Int) {
        val device = _uiState.value.activeDevice ?: return
        val clamped = volumePercent.coerceIn(0, 100)
        _uiState.update {
            it.copy(playbackState = it.playbackState.copy(volume = clamped))
        }
        scope.launch {
            when (device.type) {
                CastDeviceType.ISEKAI_CAST -> {
                    isekaiCastClient.sendCommand(device, CastCommandRequest(action = "set_volume", volume = clamped))
                        ?.let(::updateRemoteState)
                }
                CastDeviceType.DLNA -> {
                    dlnaClient.setVolume(device, clamped)
                }
            }
        }
    }

    fun setSpeed(speed: Float) {
        val device = _uiState.value.activeDevice ?: return
        if (device.type != CastDeviceType.ISEKAI_CAST) return
        scope.launch {
            isekaiCastClient.sendCommand(device, CastCommandRequest(action = "set_speed", speed = speed))
                ?.let(::updateRemoteState)
        }
    }

    fun selectTrack(type: TrackType, trackId: Int) {
        val device = _uiState.value.activeDevice ?: return
        if (device.type != CastDeviceType.ISEKAI_CAST) return
        val typeStr = when (type) {
            TrackType.Audio -> "audio"
            TrackType.Subtitle -> "sub"
            TrackType.Video -> "video"
        }
        scope.launch {
            isekaiCastClient.sendCommand(
                device,
                CastCommandRequest(action = "select_track", trackType = typeStr, trackId = trackId)
            )?.let(::updateRemoteState)
        }
    }

    fun setSubtitleDelay(delayMs: Long) {
        val device = _uiState.value.activeDevice ?: return
        if (device.type != CastDeviceType.ISEKAI_CAST) return
        scope.launch {
            isekaiCastClient.sendCommand(
                device,
                CastCommandRequest(action = "set_sub_delay", delayMs = delayMs)
            )?.let(::updateRemoteState)
        }
    }

    fun setScaleMode(scaleMode: String) {
        val device = _uiState.value.activeDevice ?: return
        if (device.type != CastDeviceType.ISEKAI_CAST) return
        scope.launch {
            isekaiCastClient.sendCommand(
                device,
                CastCommandRequest(action = "set_scale_mode", scaleMode = scaleMode)
            )?.let(::updateRemoteState)
        }
    }

    fun setDecoderMode(decoderMode: String) {
        val device = _uiState.value.activeDevice ?: return
        if (device.type != CastDeviceType.ISEKAI_CAST) return
        scope.launch {
            isekaiCastClient.sendCommand(
                device,
                CastCommandRequest(action = "set_decoder_mode", decoderMode = decoderMode)
            )?.let(::updateRemoteState)
        }
    }

    fun addExternalSubtitle(uri: Uri) {
        val device = _uiState.value.activeDevice ?: return
        if (device.type != CastDeviceType.ISEKAI_CAST) return
        scope.launch {
            val fileName = resolveUriDisplayName(uri) ?: "subtitle.srt"
            val ext = fileName.substringAfterLast('.', "srt")
            val proxiedSub = castMediaProxy.registerExtraSubtitle(
                uriString = uri.toString(),
                title = fileName,
                extension = ext
            ) ?: return@launch

            isekaiCastClient.sendCommand(
                device,
                CastCommandRequest(
                    action = "add_subtitle",
                    subtitleUrl = proxiedSub.url,
                    subtitleTitle = proxiedSub.title,
                    subtitleLang = proxiedSub.language
                )
            )?.let(::updateRemoteState)
        }
    }

    private fun resolveUriDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun startPolling(device: CastDevice) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && _uiState.value.activeDevice?.id == device.id) {
                when (device.type) {
                    CastDeviceType.ISEKAI_CAST -> {
                        isekaiCastClient.getState(device)?.let(::updateRemoteState)
                    }
                    CastDeviceType.DLNA -> {
                        val posInfo = dlnaClient.getPositionInfo(device)
                        val transportState = dlnaClient.getTransportState(device)
                        val vol = dlnaClient.getVolume(device)
                        _uiState.update { current ->
                            val prev = current.playbackState
                            val isPlaying = when (transportState?.uppercase()) {
                                "PLAYING" -> true
                                "PAUSED_PLAYBACK", "STOPPED" -> false
                                else -> prev.isPlaying
                            }
                            current.copy(
                                playbackState = prev.copy(
                                    state = transportState?.lowercase() ?: prev.state,
                                    positionMs = posInfo?.positionMs?.takeIf { it > 0L || !isPlaying } ?: prev.positionMs,
                                    durationMs = posInfo?.durationMs?.takeIf { it > 0L } ?: prev.durationMs,
                                    isPlaying = isPlaying,
                                    isBuffering = transportState.equals("TRANSITIONING", ignoreCase = true),
                                    volume = vol ?: prev.volume
                                )
                            )
                        }
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun updateRemoteState(remote: CastPlaybackState) {
        _uiState.update { it.copy(playbackState = remote) }
    }
}
