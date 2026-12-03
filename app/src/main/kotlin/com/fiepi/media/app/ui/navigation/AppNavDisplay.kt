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

package com.fiepi.media.app.ui.navigation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.fiepi.media.app.R
import com.fiepi.media.app.activity.PlayerActivity
import com.fiepi.media.app.cast.CastSessionManager
import com.fiepi.media.app.ui.saver.appNavKeyListSaver
import com.fiepi.media.app.ui.screen.browser.BrowserScreen
import com.fiepi.media.app.ui.screen.player.components.CastDeviceDialog
import com.fiepi.media.app.ui.screen.settings.SettingsScreen
import com.fiepi.media.app.ui.screen.source.SourceEditorScreen
import com.fiepi.media.app.ui.screen.source.SourceManagerScreen
import com.fiepi.media.app.ui.screen.stream.NetworkStreamScreen
import com.fiepi.media.app.ui.screen.task.FileTaskScreen
import com.fiepi.media.app.ui.transition.AppTransition
import com.fiepi.media.domain.usecases.AppUseCases
import org.koin.compose.koinInject


@Composable
fun AppNavDisplay(
    appUseCases: AppUseCases = koinInject(),
    castSessionManager: CastSessionManager = koinInject()
) {
    val context = LocalContext.current
    val castState by castSessionManager.uiState.collectAsState()
    var showPreselectCastDialog by remember { mutableStateOf(false) }

    LifecycleStartEffect(Unit) {
        appUseCases.connectRemoteSourceUseCase()
        onStopOrDispose {
            appUseCases.disconnectRemoteSourceUseCase()
        }
    }

    val backStack = rememberSaveable(saver = appNavKeyListSaver) {
        mutableStateListOf(AppNavKey.Browser)
    }

    fun onNavigateUp() {
        if (backStack.size > 1) {
            backStack.removeAt(backStack.size - 1)
        }
    }

    fun onNavigate(key: AppNavKey) {
        if (key is AppNavKey.Player) {
            context.startActivity(PlayerActivity.newIntent(context, key.sourceId, key.videoPath))
        } else if (key is AppNavKey.PlaylistPlayer) {
            context.startActivity(
                PlayerActivity.newPlaylistIntent(
                    context,
                    key.playlistId,
                    key.initialMediaId
                )
            )
        } else {
            backStack.add(key)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        NavDisplay(
            backStack = backStack,
            onBack = ::onNavigateUp,
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator()
            ),
            entryProvider = entryProvider {
                entry<AppNavKey.Browser> {
                    BrowserScreen(
                        onNavigate = ::onNavigate,
                    )
                }
                entry<AppNavKey.Settings> {
                    SettingsScreen(
                        onNavigateUp = ::onNavigateUp
                    )
                }
                entry<AppNavKey.SourceEditor> { key ->
                    SourceEditorScreen(
                        sourceId = key.id,
                        onNavigateUp = ::onNavigateUp
                    )
                }
                entry<AppNavKey.SourceManager> {
                    SourceManagerScreen(
                        onNavigateToEditor = { id -> onNavigate(AppNavKey.SourceEditor(id)) },
                        onNavigateUp = ::onNavigateUp
                    )
                }
                entry<AppNavKey.NetworkStream> {
                    NetworkStreamScreen(
                        onNavigateUp = ::onNavigateUp
                    )
                }
                entry<AppNavKey.FileTaskQueue> {
                    FileTaskScreen(
                        onNavigateBack = ::onNavigateUp
                    )
                }
            },
            transitionSpec = AppTransition.globalEnter(),
            popTransitionSpec = AppTransition.globalPop(),
            predictivePopTransitionSpec = AppTransition.globalPredictive()
        )

        val activeDevice = castState.activeDevice
        if (activeDevice != null) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .fillMaxWidth()
                    .clickable {
                        context.startActivity(PlayerActivity.newResumeCastIntent(context))
                    },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                tonalElevation = 6.dp,
                shadowElevation = 6.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CastConnected,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.cast_casting_to, activeDevice.name),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = castState.playbackState.title.ifBlank {
                                    stringResource(R.string.cast_return_to_remote)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { castSessionManager.togglePlayPause() }) {
                            Icon(
                                imageVector = if (castState.playbackState.isPlaying) {
                                    Icons.Rounded.Pause
                                } else {
                                    Icons.Rounded.PlayArrow
                                },
                                contentDescription = stringResource(R.string.player_control_play_pause),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        IconButton(onClick = { castSessionManager.stopCast(syncPositionToPhone = true) }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.cast_stop),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }
        } else {
            val selectedDevice = castState.selectedDevice
            if (selectedDevice != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .fillMaxWidth()
                        .clickable {
                            castSessionManager.refreshDevices()
                            showPreselectCastDialog = true
                        },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    tonalElevation = 4.dp,
                    shadowElevation = 4.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CastConnected,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.cast_preselected_to, selectedDevice.name),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stringResource(R.string.cast_preselected_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        IconButton(onClick = { castSessionManager.clearSelectedDevice() }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.cast_disconnect_play_local),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }
        }

        if (showPreselectCastDialog) {
            CastDeviceDialog(
                castState = castState,
                onRefresh = castSessionManager::refreshDevices,
                onSelectDevice = { device ->
                    castSessionManager.selectTargetDevice(device)
                    showPreselectCastDialog = false
                },
                onConnectManual = { host ->
                    castSessionManager.connectManualTarget(host) {
                        showPreselectCastDialog = false
                    }
                },
                onDisconnect = if (castState.selectedDevice != null) {
                    {
                        castSessionManager.clearSelectedDevice()
                        showPreselectCastDialog = false
                    }
                } else null,
                onDismiss = { showPreselectCastDialog = false }
            )
        }
    }
}
