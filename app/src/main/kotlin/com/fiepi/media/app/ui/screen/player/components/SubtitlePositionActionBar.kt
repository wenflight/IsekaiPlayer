/*
 * IsekaiPlayer - Sovereign above myriad realms; shatter every mortal cipher.
 * Copyright (C) 2026 onlymash
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.fiepi.media.app.ui.screen.player.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fiepi.media.app.R
import com.fiepi.media.app.ui.hooks.LocalAppHaptics
import com.fiepi.media.app.ui.screen.player.viewmodel.PlayerControlMode
import com.fiepi.media.app.ui.screen.player.viewmodel.PlayerIntent
import com.fiepi.media.app.ui.screen.player.viewmodel.PlayerState
import com.fiepi.media.app.ui.theme.AppTheme
import kotlin.math.roundToInt

/**
 * MX Player-style subtitle vertical position adjustment panel.
 * Positioned at the top of the screen so it never obscures bottom subtitles.
 */
@Composable
fun SubtitlePositionActionBar(
    state: PlayerState,
    isTemporary: Boolean,
    onTemporaryChange: (Boolean) -> Unit,
    onIntent: (PlayerIntent) -> Unit,
    modifier: Modifier = Modifier
) {
    val currentPosition = state.effectiveSubtitlePosition.coerceIn(-10, 100)
    val valueText = when {
        currentPosition > 0 -> "+$currentPosition%"
        else -> "$currentPosition%"
    }

    val interactionSource = remember { MutableInteractionSource() }
    val range = -10f..100f

    Box(
        modifier = modifier
            .padding(top = 16.dp)
            .width(340.dp)
            .playerButtonSurface(interactionSource, RoundedCornerShape(28.dp), scaleTarget = 1f)
            .clickable(
                interactionSource = interactionSource,
                indication = null
            ) { /* Intercept clicks */ }
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceAround
            ) {
                SubtitlePositionIconButton(
                    onClick = {
                        val next = (currentPosition - 1).coerceIn(-10, 100)
                        onIntent(PlayerIntent.SetSubtitlePosition(next, persist = !isTemporary))
                    },
                    icon = Icons.Outlined.Remove,
                    enabled = currentPosition > -10
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.widthIn(min = 100.dp)
                ) {
                    Text(
                        text = valueText,
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                            fontFeatureSettings = "tnum"
                        ),
                        color = Color.White,
                        maxLines = 1
                    )
                    Text(
                        text = stringResource(R.string.player_subtitle_position),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.7f)
                    )
                }

                SubtitlePositionIconButton(
                    onClick = {
                        val next = (currentPosition + 1).coerceIn(-10, 100)
                        onIntent(PlayerIntent.SetSubtitlePosition(next, persist = !isTemporary))
                    },
                    icon = Icons.Outlined.Add,
                    enabled = currentPosition < 100
                )
            }

            val sliderState = remember {
                SliderState(
                    value = currentPosition.toFloat(),
                    trackRange = range
                )
            }

            LaunchedEffect(currentPosition) {
                if (!sliderState.isDragging) {
                    sliderState.value = currentPosition.toFloat().coerceIn(range.start, range.endInclusive)
                }
            }

            Slider(
                state = sliderState,
                onValueChange = { newValue ->
                    val next = newValue.roundToInt().coerceIn(-10, 100)
                    onIntent(PlayerIntent.SetSubtitlePosition(next, persist = !isTemporary))
                    if (sliderState.isDragging) {
                        sliderState.value = newValue
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                colors = SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = 0.24f),
                    activeTickColor = Color.White,
                    inactiveTickColor = Color.White.copy(alpha = 0.24f),
                )
            )

            Text(
                text = stringResource(R.string.player_subtitle_position_hint),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.65f),
                textAlign = TextAlign.Center
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.alpha(0.85f)
            ) {
                Text(
                    text = stringResource(R.string.player_control_adjust_temporary),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White
                )
                Switch(
                    checked = isTemporary,
                    onCheckedChange = onTemporaryChange,
                    modifier = Modifier.scale(0.7f),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                        uncheckedThumbColor = Color.White.copy(alpha = 0.5f),
                        uncheckedTrackColor = Color.White.copy(alpha = 0.1f),
                        uncheckedBorderColor = Color.Transparent
                    )
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SubtitlePositionActionButton(
                    onClick = {
                        onIntent(PlayerIntent.SetSubtitlePosition(0, persist = !isTemporary))
                    },
                    modifier = Modifier.size(40.dp),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Replay,
                        contentDescription = stringResource(R.string.player_subtitle_position_reset),
                        modifier = Modifier.size(20.dp)
                    )
                }

                SubtitlePositionActionButton(
                    onClick = { onIntent(PlayerIntent.SetControlMode(PlayerControlMode.Normal)) },
                    modifier = Modifier.size(40.dp),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.common_close),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SubtitlePositionIconButton(
    onClick: () -> Unit,
    icon: ImageVector,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val appHaptics = LocalAppHaptics.current

    Box(
        modifier = Modifier
            .size(48.dp)
            .playerButtonSurface(interactionSource, CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = {
                    appHaptics.performClick()
                    onClick()
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) Color.White else Color.White.copy(alpha = 0.38f)
        )
    }
}

@Composable
private fun SubtitlePositionActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val appHaptics = LocalAppHaptics.current

    Box(
        modifier = modifier
            .playerButtonSurface(interactionSource, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    appHaptics.performClick()
                    onClick()
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            content()
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun SubtitlePositionActionBarPreview() {
    AppTheme {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            SubtitlePositionActionBar(
                state = PlayerState(persistedSubtitlePosition = 12),
                isTemporary = true,
                onTemporaryChange = {},
                onIntent = {}
            )
        }
    }
}
