package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.ConnectionState
import com.example.model.DisplayOption
import com.example.model.ResolutionPreset
import com.example.model.StreamTelemetry
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlin.math.roundToInt

@Composable
fun DexStreamScreen(
    uiState: DexStreamUiState,
    onWssUrlChange: (String) -> Unit,
    onRoomPinChange: (String) -> Unit,
    onResolutionSelect: (ResolutionPreset) -> Unit,
    onJpegQualityChange: (Int) -> Unit,
    onDisplaySelect: (DisplayOption) -> Unit,
    onAllowPrimaryToggle: (Boolean) -> Unit,
    onRefreshDisplays: () -> Unit,
    onStartStreaming: () -> Unit,
    onStopStreaming: () -> Unit
) {
    val isStreaming = uiState.telemetry.isActive

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            StreamActionBottomBar(
                isStreaming = isStreaming,
                canStart = uiState.canStartStreaming,
                selectedDisplayId = uiState.effectiveSelectedDisplayId,
                resolution = uiState.settings.resolution,
                onStartClick = onStartStreaming,
                onStopClick = onStopStreaming
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item(key = "hero") {
                    CockpitHeroCard(telemetry = uiState.telemetry)
                }

                item(key = "telemetry") {
                    LiveTelemetryStrip(telemetry = uiState.telemetry)
                }

                if (!uiState.validationError.isNullOrBlank()) {
                    item(key = "error_banner") {
                        ErrorAlertBanner(message = uiState.validationError)
                    }
                }

                item(key = "relay_config") {
                    RelayConnectionCard(
                        wssUrl = uiState.settings.wssUrl,
                        roomPin = uiState.settings.roomPin,
                        isWssUrlValid = uiState.isWssUrlValid,
                        isPinValid = uiState.isPinValid,
                        enabled = !isStreaming,
                        onWssUrlChange = onWssUrlChange,
                        onRoomPinChange = onRoomPinChange
                    )
                }

                item(key = "display_selector") {
                    DisplaySelectorCard(
                        displays = uiState.displays,
                        selectedDisplayId = uiState.effectiveSelectedDisplayId,
                        hasSecondaryDexDisplay = uiState.hasSecondaryDexDisplay,
                        allowPrimaryForTest = uiState.settings.allowPrimaryForTest,
                        enabled = !isStreaming,
                        onDisplaySelect = onDisplaySelect,
                        onAllowPrimaryToggle = onAllowPrimaryToggle,
                        onRefreshDisplays = onRefreshDisplays
                    )
                }

                item(key = "encoding_config") {
                    EncodingPipelineCard(
                        selectedResolution = uiState.settings.resolution,
                        jpegQuality = uiState.settings.jpegQuality,
                        resolutionEnabled = !isStreaming,
                        onResolutionSelect = onResolutionSelect,
                        onJpegQualityChange = onJpegQualityChange
                    )
                }

                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun CockpitHeroCard(telemetry: StreamTelemetry) {
    val statusColor by animateColorAsState(
        targetValue = when (telemetry.state) {
            ConnectionState.STREAMING -> MaterialTheme.colorScheme.secondary
            ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> MaterialTheme.colorScheme.tertiary
            ConnectionState.ERROR -> MaterialTheme.colorScheme.error
            ConnectionState.IDLE -> MaterialTheme.colorScheme.primary
        },
        animationSpec = spring(),
        label = "status_color"
    )

    val statusText = when (telemetry.state) {
        ConnectionState.IDLE -> stringResource(R.string.status_idle)
        ConnectionState.CONNECTING -> stringResource(R.string.status_connecting)
        ConnectionState.STREAMING -> stringResource(R.string.status_streaming)
        ConnectionState.RECONNECTING -> stringResource(R.string.status_reconnecting)
        ConnectionState.ERROR -> stringResource(R.string.status_error)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(176.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.img_cockpit_hero_1796030495121),
                contentDescription = stringResource(R.string.cd_cockpit_banner),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0.0f to MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                                0.58f to MaterialTheme.colorScheme.background.copy(alpha = 0.72f),
                                1.0f to MaterialTheme.colorScheme.background.copy(alpha = 0.25f)
                            )
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = statusColor.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(statusColor)
                            )
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelMedium,
                                color = statusColor
                            )
                        }
                    }

                    Icon(
                        imageVector = Icons.Filled.DirectionsCar,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                        modifier = Modifier.size(22.dp)
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.hero_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.hero_badge_spec),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveTelemetryStrip(telemetry: StreamTelemetry) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("telemetry_strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        TelemetryMetricTile(
            label = stringResource(R.string.metric_fps),
            value = "${telemetry.fps}",
            accent = if (telemetry.fps >= 45) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f)
        )
        TelemetryMetricTile(
            label = stringResource(R.string.metric_latency),
            value = telemetry.latencyMs?.let { "${it}ms" } ?: "--",
            accent = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f)
        )
        TelemetryMetricTile(
            label = stringResource(R.string.metric_dropped),
            value = "${telemetry.droppedFrames}",
            accent = if (telemetry.droppedFrames > 0L) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        TelemetryMetricTile(
            label = stringResource(R.string.metric_bitrate),
            value = if (telemetry.bitrateKbps > 0) "${telemetry.bitrateKbps}K" else "--",
            accent = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        TelemetryMetricTile(
            label = stringResource(R.string.metric_viewers),
            value = "${telemetry.viewerCount}",
            accent = if (telemetry.viewerCount > 0) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.85f)
        )
    }
}

@Composable
private fun TelemetryMetricTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = value,
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 9.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ErrorAlertBanner(message: String) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("error_banner"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

@Composable
private fun RelayConnectionCard(
    wssUrl: String,
    roomPin: String,
    isWssUrlValid: Boolean,
    isPinValid: Boolean,
    enabled: Boolean,
    onWssUrlChange: (String) -> Unit,
    onRoomPinChange: (String) -> Unit
) {
    SectionCard(
        title = stringResource(R.string.section_relay),
        icon = Icons.Outlined.CloudUpload
    ) {
        OutlinedTextField(
            value = wssUrl,
            onValueChange = onWssUrlChange,
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.label_wss_url)) },
            placeholder = { Text(stringResource(R.string.placeholder_wss_url)) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Filled.Security,
                    contentDescription = null,
                    tint = if (isWssUrlValid) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            isError = wssUrl.isNotEmpty() && !isWssUrlValid,
            supportingText = if (wssUrl.isNotEmpty() && !isWssUrlValid) {
                { Text(stringResource(R.string.error_invalid_wss)) }
            } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outline
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("wss_url_input")
        )

        Spacer(modifier = Modifier.height(12.dp))

        OutlinedTextField(
            value = roomPin,
            onValueChange = onRoomPinChange,
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.label_room_pin)) },
            placeholder = { Text(stringResource(R.string.placeholder_room_pin)) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Outlined.Key,
                    contentDescription = null,
                    tint = if (isPinValid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            isError = roomPin.isNotEmpty() && !isPinValid,
            supportingText = if (roomPin.isNotEmpty() && !isPinValid) {
                { Text(stringResource(R.string.error_invalid_pin)) }
            } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outline
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("room_pin_input")
        )
    }
}

@Composable
private fun DisplaySelectorCard(
    displays: List<DisplayOption>,
    selectedDisplayId: Int?,
    hasSecondaryDexDisplay: Boolean,
    allowPrimaryForTest: Boolean,
    enabled: Boolean,
    onDisplaySelect: (DisplayOption) -> Unit,
    onAllowPrimaryToggle: (Boolean) -> Unit,
    onRefreshDisplays: () -> Unit
) {
    SectionCard(
        title = stringResource(R.string.section_display),
        icon = Icons.Filled.DesktopWindows,
        headerAction = {
            IconButton(
                onClick = onRefreshDisplays,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("refresh_displays_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.cd_refresh_displays),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    ) {
        AnimatedVisibility(visible = !hasSecondaryDexDisplay) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f))
            ) {
                Text(
                    text = stringResource(R.string.dex_safety_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            displays.forEach { display ->
                val isSelected = display.displayId == selectedDisplayId
                val isLockedPrimary = display.isPrimary && !allowPrimaryForTest
                val borderColor = when {
                    isSelected -> MaterialTheme.colorScheme.primary
                    display.isDexCandidate -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
                    else -> MaterialTheme.colorScheme.outline
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable(enabled = enabled && !isLockedPrimary) {
                            onDisplaySelect(display)
                        }
                        .testTag("display_option_${display.displayId}"),
                    shape = MaterialTheme.shapes.small,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (isLockedPrimary) 0.45f else 0.85f)
                    },
                    border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = if (display.isDexCandidate) {
                                Icons.Filled.DesktopWindows
                            } else {
                                Icons.Filled.Smartphone
                            },
                            contentDescription = stringResource(R.string.cd_display_icon),
                            tint = when {
                                isSelected -> MaterialTheme.colorScheme.primary
                                display.isDexCandidate -> MaterialTheme.colorScheme.secondary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(24.dp)
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "ID ${display.displayId} · ${display.name}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                            }

                            Text(
                                text = "${display.width} × ${display.height} · ${display.refreshRateHz} Hz · ${display.densityDpi} dpi",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            val badgeText = when {
                                display.isDexCandidate -> stringResource(R.string.badge_dex_secondary)
                                allowPrimaryForTest -> stringResource(R.string.badge_primary_unlocked)
                                else -> stringResource(R.string.badge_primary_locked)
                            }
                            val badgeColor = when {
                                display.isDexCandidate -> MaterialTheme.colorScheme.secondary
                                allowPrimaryForTest -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeColor
                            )
                        }

                        if (isLockedPrimary) {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        } else if (isSelected) {
                            Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.toggle_allow_primary_test),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Switch(
                checked = allowPrimaryForTest,
                onCheckedChange = onAllowPrimaryToggle,
                enabled = enabled,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.tertiary
                ),
                modifier = Modifier.testTag("allow_primary_switch")
            )
        }
    }
}

@Composable
private fun EncodingPipelineCard(
    selectedResolution: ResolutionPreset,
    jpegQuality: Int,
    resolutionEnabled: Boolean,
    onResolutionSelect: (ResolutionPreset) -> Unit,
    onJpegQualityChange: (Int) -> Unit
) {
    SectionCard(
        title = stringResource(R.string.section_encoding),
        icon = Icons.Filled.Tune
    ) {
        Text(
            text = stringResource(R.string.label_resolution),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ResolutionOptionTile(
                title = stringResource(R.string.resolution_1080p_title),
                subtitle = stringResource(R.string.resolution_1080p_sub),
                selected = selectedResolution == ResolutionPreset.FHD_1080P,
                enabled = resolutionEnabled,
                onClick = { onResolutionSelect(ResolutionPreset.FHD_1080P) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("resolution_1080p_button")
            )
            ResolutionOptionTile(
                title = stringResource(R.string.resolution_2k_title),
                subtitle = stringResource(R.string.resolution_2k_sub),
                selected = selectedResolution == ResolutionPreset.QHD_2K,
                enabled = resolutionEnabled,
                onClick = { onResolutionSelect(ResolutionPreset.QHD_2K) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("resolution_2k_button")
            )
        }

        Spacer(modifier = Modifier.height(18.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Speed,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = stringResource(R.string.label_jpeg_quality),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Text(
                    text = "$jpegQuality%",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        Slider(
            value = jpegQuality.toFloat(),
            onValueChange = { onJpegQualityChange(it.roundToInt()) },
            valueRange = 60f..90f,
            steps = 5,
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.outline
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("jpeg_quality_slider")
        )

        val hintText = when {
            jpegQuality <= 68 -> stringResource(R.string.jpeg_hint_fast)
            jpegQuality >= 84 -> stringResource(R.string.jpeg_hint_sharp)
            else -> stringResource(R.string.jpeg_hint_balanced)
        }
        Text(
            text = hintText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ResolutionOptionTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled = enabled, onClick = onClick),
        shape = MaterialTheme.shapes.small,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    icon: ImageVector,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                headerAction?.invoke()
            }
            Spacer(modifier = Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun StreamActionBottomBar(
    isStreaming: Boolean,
    canStart: Boolean,
    selectedDisplayId: Int?,
    resolution: ResolutionPreset,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 8.dp,
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outline,
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
            )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            Button(
                onClick = { if (isStreaming) onStopClick() else onStartClick() },
                enabled = isStreaming || canStart,
                shape = MaterialTheme.shapes.medium,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isStreaming) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    contentColor = if (isStreaming) {
                        MaterialTheme.colorScheme.onError
                    } else {
                        MaterialTheme.colorScheme.onPrimary
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp)
                    .height(56.dp)
                    .testTag("stream_toggle_button")
            ) {
                Icon(
                    imageVector = if (isStreaming) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = stringResource(R.string.cd_stream_action),
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = if (isStreaming) {
                        stringResource(R.string.action_stop_stream)
                    } else {
                        val suffix = selectedDisplayId?.let { " · ID $it · ${resolution.shortLabel}" } ?: ""
                        stringResource(R.string.action_start_stream) + suffix
                    },
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}
