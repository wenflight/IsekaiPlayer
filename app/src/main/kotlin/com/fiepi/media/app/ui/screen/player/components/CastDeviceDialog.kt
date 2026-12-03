package com.fiepi.media.app.ui.screen.player.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fiepi.media.app.R
import com.fiepi.media.app.cast.CastDevice
import com.fiepi.media.app.cast.CastDeviceType
import com.fiepi.media.app.cast.CastUiState

@Composable
fun CastDeviceDialog(
    castState: CastUiState,
    onRefresh: () -> Unit,
    onSelectDevice: (CastDevice) -> Unit,
    onConnectManual: (String) -> Unit,
    onDisconnect: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    var manualHost by remember(castState.lastManualHost) {
        mutableStateOf(castState.lastManualHost)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.cast_select_device),
                    style = MaterialTheme.typography.titleLarge
                )
                if (castState.isScanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    IconButton(onClick = onRefresh) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.cast_refresh)
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (castState.devices.isEmpty()) {
                    Text(
                        text = if (castState.isScanning) {
                            stringResource(R.string.cast_scanning)
                        } else {
                            stringResource(R.string.cast_no_devices)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(castState.devices, key = { it.id }) { device ->
                            val isSelectedOrActive =
                                castState.activeDevice?.id == device.id ||
                                    castState.selectedDevice?.id == device.id
                            CastDeviceRow(
                                device = device,
                                isActive = isSelectedOrActive,
                                onClick = { onSelectDevice(device) }
                            )
                        }
                    }
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.cast_manual_ip_title),
                    style = MaterialTheme.typography.labelLarge
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = {
                            Text(text = stringResource(R.string.cast_manual_ip_hint))
                        }
                    )
                    Button(
                        onClick = { onConnectManual(manualHost) },
                        enabled = manualHost.isNotBlank() && !castState.isConnecting
                    ) {
                        Text(text = stringResource(R.string.cast_connect))
                    }
                }

                if (castState.isConnecting) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = stringResource(R.string.cast_connecting),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                castState.errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
        dismissButton = if (castState.targetDevice != null && onDisconnect != null) {
            {
                TextButton(onClick = onDisconnect) {
                    Text(
                        text = stringResource(R.string.cast_disconnect_play_local),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        } else null
    )
}

@Composable
private fun CastDeviceRow(
    device: CastDevice,
    isActive: Boolean,
    onClick: () -> Unit
) {
    val containerColor = if (isActive) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        color = containerColor,
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (device.type == CastDeviceType.ISEKAI_CAST) Icons.Rounded.Tv else Icons.Rounded.Cast,
                contentDescription = null,
                tint = if (device.type == CastDeviceType.ISEKAI_CAST) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = device.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (device.type == CastDeviceType.ISEKAI_CAST) {
                        stringResource(R.string.cast_badge_isekaicast)
                    } else {
                        stringResource(R.string.cast_badge_dlna)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (device.type == CastDeviceType.ISEKAI_CAST) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}
