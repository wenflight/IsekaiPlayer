package com.fiepi.media.app.ui.screen.player.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fiepi.media.app.R
import com.fiepi.media.app.cast.CastDeviceType
import com.fiepi.media.app.cast.CastUiState
import com.fiepi.media.app.ui.utils.formatEndTime
import com.fiepi.media.app.ui.utils.formatRemainingTime
import com.fiepi.media.app.ui.utils.formatTime
import com.fiepi.media.cast.protocol.CastTrackInfo
import com.fiepi.media.domain.player.model.TrackType
import kotlinx.coroutines.delay

@Composable
fun CastRemoteOverlay(
    castState: CastUiState,
    showRemainingTime: Boolean,
    onToggleRemainingTime: () -> Unit,
    onBack: () -> Unit,
    onSwitchDevice: () -> Unit,
    onStopCast: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onVolumeChange: (Int) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onSelectTrack: (TrackType, Int) -> Unit,
    onSubtitleDelayChange: (Long) -> Unit,
    onScaleModeChange: (String) -> Unit,
    onDecoderModeChange: (String) -> Unit,
    onAddExternalSubtitle: (Uri) -> Unit
) {
    val activeDevice = castState.activeDevice ?: return
    val playback = castState.playbackState
    val isIsekaiCast = activeDevice.type == CastDeviceType.ISEKAI_CAST

    var showSubtitleDialog by remember { mutableStateOf(false) }
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSpeedDialog by remember { mutableStateOf(false) }
    var showDelayDialog by remember { mutableStateOf(false) }
    var showDecoderDialog by remember { mutableStateOf(false) }

    val subtitlePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onAddExternalSubtitle(uri)
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF101218))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { /* consume touch */ }
            .windowInsetsPadding(WindowInsets.systemBars)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        val isCompactHeight = maxHeight < 460.dp

        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cast_return_to_remote),
                            tint = Color.White
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.CastConnected,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = activeDevice.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = if (isIsekaiCast) {
                                stringResource(R.string.cast_badge_isekaicast)
                            } else {
                                stringResource(R.string.cast_badge_dlna)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onSwitchDevice) {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = stringResource(R.string.cast_switch_device),
                            tint = Color.White
                        )
                    }
                    OutlinedButton(
                        onClick = onStopCast,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF8A80))
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(text = stringResource(R.string.cast_stop))
                    }
                }
            }

            // Center title, slider, transport
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 4.dp else 10.dp)
            ) {
                Text(
                    text = playback.title.ifBlank { stringResource(R.string.cast_title) },
                    style = if (isCompactHeight) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = if (isCompactHeight) 1 else 2,
                    overflow = TextOverflow.Ellipsis
                )

                val statusText = when {
                    !playback.errorMessage.isNullOrBlank() -> playback.errorMessage!!
                    playback.isBuffering -> stringResource(R.string.cast_state_buffering)
                    playback.isPlaying -> stringResource(R.string.cast_state_playing)
                    else -> stringResource(R.string.cast_state_paused)
                }
                val hwInfo = playback.hwdecCurrent.takeIf { isIsekaiCast && it.isNotBlank() }?.let { " ($it)" } ?: ""
                Text(
                    text = statusText + hwInfo,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (!playback.errorMessage.isNullOrBlank()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        Color.White.copy(alpha = 0.75f)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                val safeDuration = maxOf(playback.durationMs, 1L)
                var isDragging by remember { mutableStateOf(false) }
                var sliderPos by remember(playback.positionMs) {
                    mutableFloatStateOf(playback.positionMs.coerceIn(0L, safeDuration).toFloat())
                }
                val displayedMs = if (isDragging) sliderPos.toLong() else playback.positionMs.coerceIn(0L, safeDuration)

                Slider(
                    value = displayedMs.toFloat(),
                    onValueChange = {
                        isDragging = true
                        sliderPos = it
                    },
                    onValueChangeFinished = {
                        isDragging = false
                        onSeekTo(sliderPos.toLong())
                    },
                    valueRange = 0f..safeDuration.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isCompactHeight) 32.dp else 40.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = formatTime(displayedMs, playback.durationMs),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = Color.White
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (playback.durationMs > 0L) {
                            CastEndTimeClock(
                                positionMs = displayedMs,
                                durationMs = playback.durationMs,
                                playbackSpeed = playback.playbackSpeed
                            )
                        }
                        val rightTimeText = if (showRemainingTime && playback.durationMs > 0L) {
                            formatRemainingTime(displayedMs, playback.durationMs)
                        } else {
                            formatTime(playback.durationMs)
                        }
                        Text(
                            text = rightTimeText,
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = Color.White,
                            modifier = Modifier
                                .clickable(onClick = onToggleRemainingTime)
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                }

                // Transport controls
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    IconButton(
                        onClick = { onSeekBy(-10_000L) },
                        modifier = Modifier.size(if (isCompactHeight) 44.dp else 56.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FastRewind,
                            contentDescription = stringResource(R.string.player_control_rewind, 10),
                            tint = Color.White,
                            modifier = Modifier.size(if (isCompactHeight) 28.dp else 34.dp)
                        )
                    }

                    FilledIconButton(
                        onClick = onTogglePlayPause,
                        modifier = Modifier.size(if (isCompactHeight) 56.dp else 72.dp),
                        shape = CircleShape
                    ) {
                        Icon(
                            imageVector = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(R.string.player_control_play_pause),
                            modifier = Modifier.size(if (isCompactHeight) 32.dp else 40.dp)
                        )
                    }

                    IconButton(
                        onClick = { onSeekBy(10_000L) },
                        modifier = Modifier.size(if (isCompactHeight) 44.dp else 56.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FastForward,
                            contentDescription = stringResource(R.string.player_control_forward, 10),
                            tint = Color.White,
                            modifier = Modifier.size(if (isCompactHeight) 28.dp else 34.dp)
                        )
                    }
                }
            }

            // Bottom action buttons + volume (always visible without scrolling!)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 4.dp else 8.dp)
            ) {
                if (isIsekaiCast) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                    ) {
                        val subCount = playback.subtitleTracks.size
                        FilledTonalButton(
                            onClick = { showSubtitleDialog = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Subtitles, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (subCount > 0) {
                                    "${stringResource(R.string.cast_subtitles)} ($subCount)"
                                } else {
                                    stringResource(R.string.cast_subtitles)
                                }
                            )
                        }

                        val audioCount = playback.audioTracks.size
                        FilledTonalButton(
                            onClick = { showAudioDialog = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Audiotrack, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (audioCount > 0) {
                                    "${stringResource(R.string.cast_audio_tracks)} ($audioCount)"
                                } else {
                                    stringResource(R.string.cast_audio_tracks)
                                }
                            )
                        }

                        FilledTonalButton(
                            onClick = { showDelayDialog = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Timer, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.cast_sub_delay_fmt, playback.subtitleDelayMs))
                        }

                        FilledTonalButton(
                            onClick = { showSpeedDialog = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("${playback.playbackSpeed}x")
                        }

                        val nextScale = when (playback.videoScaleMode) {
                            "fit" -> "fill"
                            "fill" -> "original"
                            else -> "fit"
                        }
                        FilledTonalButton(
                            onClick = { onScaleModeChange(nextScale) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.AspectRatio, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(playback.videoScaleMode.uppercase())
                        }

                        FilledTonalButton(
                            onClick = { showDecoderDialog = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(decoderModeLabel(playback.decoderMode))
                        }
                    }
                } else {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.08f)),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.cast_dlna_subtitle_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.75f),
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.size(20.dp)
                    )
                    var volumeValue by remember(playback.volume) {
                        mutableFloatStateOf(playback.volume.toFloat())
                    }
                    Slider(
                        value = volumeValue,
                        onValueChange = { volumeValue = it },
                        onValueChangeFinished = { onVolumeChange(volumeValue.toInt()) },
                        valueRange = 0f..100f,
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                    )
                    Text(
                        text = "${volumeValue.toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.width(40.dp)
                    )
                }
            }
        }
    }

    if (showSubtitleDialog) {
        TrackPickerDialog(
            title = stringResource(R.string.cast_subtitles),
            tracks = playback.subtitleTracks,
            includeOffOption = true,
            emptyHint = stringResource(R.string.cast_no_subtitles_hint),
            onSelect = { id ->
                onSelectTrack(TrackType.Subtitle, id)
                showSubtitleDialog = false
            },
            extraActionText = stringResource(R.string.cast_add_external_subtitle),
            onExtraAction = {
                showSubtitleDialog = false
                subtitlePicker.launch(arrayOf("*/*"))
            },
            onDismiss = { showSubtitleDialog = false }
        )
    }

    if (showAudioDialog) {
        TrackPickerDialog(
            title = stringResource(R.string.cast_audio_tracks),
            tracks = playback.audioTracks,
            includeOffOption = false,
            onSelect = { id ->
                onSelectTrack(TrackType.Audio, id)
                showAudioDialog = false
            },
            onDismiss = { showAudioDialog = false }
        )
    }

    if (showSpeedDialog) {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        AlertDialog(
            onDismissRequest = { showSpeedDialog = false },
            title = { Text(stringResource(R.string.player_control_playback_speed)) },
            text = {
                Column {
                    speeds.forEach { sp ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSpeedChange(sp)
                                    showSpeedDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = playback.playbackSpeed == sp,
                                onClick = {
                                    onSpeedChange(sp)
                                    showSpeedDialog = false
                                }
                            )
                            Text("${sp}x")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSpeedDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    if (showDelayDialog) {
        val currentDelay = playback.subtitleDelayMs
        AlertDialog(
            onDismissRequest = { showDelayDialog = false },
            title = { Text(stringResource(R.string.cast_sub_delay_title)) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "$currentDelay ms",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onSubtitleDelayChange(currentDelay - 500L) }) { Text("-0.5s") }
                        Button(onClick = { onSubtitleDelayChange(currentDelay - 100L) }) { Text("-0.1s") }
                        Button(onClick = { onSubtitleDelayChange(0L) }) { Text("0") }
                        Button(onClick = { onSubtitleDelayChange(currentDelay + 100L) }) { Text("+0.1s") }
                        Button(onClick = { onSubtitleDelayChange(currentDelay + 500L) }) { Text("+0.5s") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDelayDialog = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }

    if (showDecoderDialog) {
        val modes = listOf(
            "exo" to stringResource(R.string.cast_decoder_exo),
            "embed" to stringResource(R.string.cast_decoder_embed),
            "auto" to stringResource(R.string.cast_decoder_auto),
            "copy" to stringResource(R.string.cast_decoder_copy),
            "sw" to stringResource(R.string.cast_decoder_sw),
            "vulkan" to stringResource(R.string.cast_decoder_vulkan)
        )
        AlertDialog(
            onDismissRequest = { showDecoderDialog = false },
            title = { Text(stringResource(R.string.cast_decoder_mode)) },
            text = {
                Column {
                    modes.forEach { (key, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onDecoderModeChange(key)
                                    showDecoderDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = playback.decoderMode == key,
                                onClick = {
                                    onDecoderModeChange(key)
                                    showDecoderDialog = false
                                }
                            )
                            Text(label)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDecoderDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun decoderModeLabel(mode: String): String {
    return when (mode) {
        "exo" -> stringResource(R.string.cast_decoder_exo)
        "embed" -> stringResource(R.string.cast_decoder_embed)
        "copy" -> stringResource(R.string.cast_decoder_copy)
        "sw" -> stringResource(R.string.cast_decoder_sw)
        "vulkan" -> stringResource(R.string.cast_decoder_vulkan)
        else -> stringResource(R.string.cast_decoder_auto)
    }
}

@Composable
private fun CastEndTimeClock(
    positionMs: Long,
    durationMs: Long,
    playbackSpeed: Float
) {
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            val current = System.currentTimeMillis()
            nowMillis = current
            delay(1000L - (current % 1000L))
        }
    }
    val endTime = formatEndTime(
        nowMillis = nowMillis,
        positionMillis = positionMs,
        durationMillis = durationMs,
        playbackSpeed = playbackSpeed
    )
    Text(
        text = stringResource(R.string.player_ends_at, endTime),
        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
        color = Color.White.copy(alpha = 0.75f)
    )
}

@Composable
private fun TrackPickerDialog(
    title: String,
    tracks: List<CastTrackInfo>,
    includeOffOption: Boolean,
    emptyHint: String? = null,
    onSelect: (Int) -> Unit,
    extraActionText: String? = null,
    onExtraAction: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (tracks.isEmpty() && !emptyHint.isNullOrBlank()) {
                    Text(
                        text = emptyHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                    if (includeOffOption) {
                        val noneSelected = tracks.none { it.selected }
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelect(-1) }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = noneSelected, onClick = { onSelect(-1) })
                                Text(stringResource(R.string.cast_track_off))
                            }
                        }
                    }
                    items(tracks, key = { "${it.type}_${it.id}" }) { track ->
                        val label = buildString {
                            append(track.title.ifBlank { "Track ${track.id}" })
                            if (!track.language.isNullOrBlank()) append(" (${track.language})")
                            if (track.external) append(" [External]")
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(track.id) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = track.selected, onClick = { onSelect(track.id) })
                            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        dismissButton = if (extraActionText != null && onExtraAction != null) {
            {
                TextButton(onClick = onExtraAction) {
                    Text(extraActionText)
                }
            }
        } else null,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}
