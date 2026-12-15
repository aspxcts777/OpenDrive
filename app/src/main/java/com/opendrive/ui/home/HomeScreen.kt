package com.opendrive.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opendrive.BuildConfig
import com.opendrive.R
import com.opendrive.androidauto.AndroidAutoDisplayResolver
import com.opendrive.androidauto.AndroidAutoResolution
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.audio.EqualizerPreset
import com.opendrive.carplay.CarPlayResolutionPreset
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.session.OpenDriveUiState
import com.opendrive.update.GitHubUpdateState
import com.opendrive.usb.DetectedUsbDevice
import com.opendrive.usb.DetectedUsbRole
import kotlin.math.roundToInt

@Composable
fun HomeScreen(
    uiState: OpenDriveUiState,
    onStartCarPlay: (CarPlayTransportMode) -> Unit,
    onStartAndroidAuto: (AndroidAutoTransportMode) -> Unit,
    onRequestUsbPermission: (DetectedUsbDevice) -> Unit,
    onRefreshDevices: () -> Unit,
    onConcertHallChanged: (enabled: Boolean, intensity: Float) -> Unit = { _, _ -> },
    onEqualizerChanged: (EqualizerPreset) -> Unit = {},
    onPreserveSubChanged: (Boolean) -> Unit = {},
    onFixPrerequisites: () -> Unit = {},
    onCheckForUpdates: () -> Unit = {},
    onOpenSettings: () -> Unit
) {
    var concertHallSliderExpanded by rememberSaveable { mutableStateOf(false) }
    val keyboardArrowUpIcon = remember {
        ImageVector.Builder(
            name = "KeyboardArrowUp",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(fill = SolidColor(Color.White)) {
                moveTo(7.41f, 15.41f)
                lineTo(12f, 10.83f)
                lineTo(16.59f, 15.41f)
                lineTo(18f, 14f)
                lineTo(12f, 8f)
                lineTo(6f, 14f)
                close()
            }
        }.build()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0D14))
            .windowInsetsPadding(WindowInsets.displayCutout)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Header: OEM / OpenDrive branding + Version + Readiness + Rust Core status + Settings
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val customBitmap = uiState.oemIconBitmap
                if (customBitmap != null) {
                    Image(
                        bitmap = customBitmap.asImageBitmap(),
                        contentDescription = "Vehicle emblem",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                    )
                } else {
                    Image(
                        painter = painterResource(id = R.drawable.ic_opendrive_logo),
                        contentDescription = "OpenDrive icon",
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                    )
                }
                val displayBrand = uiState.settings.oemName.trim().ifBlank { "OpenDrive" }
                Column {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = displayBrand,
                            color = Color.White,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            color = Color(0xFF64748B),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = if (displayBrand == "OpenDrive") {
                            "Unified Wired & Wireless CarPlay + Android Auto Receiver"
                        } else {
                            "Powered by OpenDrive v${BuildConfig.VERSION_NAME} · CarPlay & Android Auto"
                        },
                        color = Color(0xFF94A3B8),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val updateState = uiState.updateState
                if (updateState is GitHubUpdateState.UpdateAvailable) {
                    StatusPill(
                        label = "Update v${updateState.latestVersion}",
                        dotColor = Color(0xFF0A84FF),
                        onClick = onOpenSettings
                    )
                }

                if (uiState.prerequisites.issueCount > 0) {
                    StatusPill(
                        label = "Setup (${uiState.prerequisites.issueCount})",
                        dotColor = Color(0xFFF59E0B),
                        onClick = onFixPrerequisites
                    )
                }

                StatusPill(
                    label = if (uiState.rustEngineReady) {
                        "Rust Core v${uiState.rustEngineVersion}: Ready"
                    } else {
                        "Rust Core: Fallback"
                    },
                    dotColor = if (uiState.rustEngineReady) Color(0xFF30D158) else Color(0xFFF59E0B),
                    onClick = onCheckForUpdates
                )

                OutlinedButton(
                    onClick = onOpenSettings,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text("Settings", color = Color.White, fontSize = 13.sp)
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Main launch tiles
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val cpResSummary = when (uiState.settings.carPlayResolutionPreset) {
                CarPlayResolutionPreset.NATIVE ->
                    "Auto ${uiState.detectedScreenWidth}x${uiState.detectedScreenHeight}"
                CarPlayResolutionPreset.CUSTOM ->
                    "${uiState.settings.carPlayWidth}x${uiState.settings.carPlayHeight}"
                else -> uiState.settings.carPlayResolutionPreset.label
            }
            val cpScaleSuffix = if (uiState.settings.carPlayScaleTenths < 10) {
                " (${uiState.settings.carPlayScaleTenths / 10}.${uiState.settings.carPlayScaleTenths % 10}x)"
            } else {
                ""
            }
            ReceiverCard(
                title = "Apple CarPlay",
                subtitle = "Powered by xcertplay · $cpResSummary@${uiState.settings.carPlayFps}$cpScaleSuffix",
                badge = "iOS · CARPLAY",
                accentColor = Color(0xFF0A84FF),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                primaryActionLabel = "Wired USB",
                onPrimaryAction = { onStartCarPlay(CarPlayTransportMode.WIRED) },
                secondaryActions = listOf(
                    "Wireless" to { onStartCarPlay(CarPlayTransportMode.WIRELESS) }
                )
            )

            val aaResSummary = if (uiState.settings.aaResolution == AndroidAutoResolution.AUTO) {
                val resolved = AndroidAutoDisplayResolver.resolve(
                    AndroidAutoResolution.AUTO,
                    uiState.detectedScreenWidth,
                    uiState.detectedScreenHeight
                )
                "Auto ${resolved.width}x${resolved.height}"
            } else {
                "${uiState.settings.aaResolution.width}x${uiState.settings.aaResolution.height}"
            }
            ReceiverCard(
                title = "Android Auto",
                subtitle = "Powered by open-headunit · $aaResSummary · ${uiState.settings.aaCodec.displayLabel}",
                badge = "ANDROID AUTO",
                accentColor = Color(0xFF30D158),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                primaryActionLabel = "Wired USB",
                onPrimaryAction = { onStartAndroidAuto(AndroidAutoTransportMode.WIRED_USB) },
                secondaryActions = listOf(
                    "Wireless Native" to { onStartAndroidAuto(AndroidAutoTransportMode.WIRELESS_NATIVE) },
                    "Self Mode" to { onStartAndroidAuto(AndroidAutoTransportMode.HEADUNIT_SERVER_TCP) }
                )
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Shared Concert Hall & Audio DSP bar (plain text label + Switch + collapsible EQ/Slider)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF141821))
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clickable {
                            val nextEnabled = !uiState.settings.concertHallEnabled
                            if (nextEnabled) concertHallSliderExpanded = true
                            onConcertHallChanged(nextEnabled, uiState.settings.concertHallIntensity)
                        },
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val pct = (uiState.settings.concertHallIntensity * 100).roundToInt()
                    Text(
                        text = if (uiState.settings.concertHallEnabled) {
                            "Concert Hall Effect · On ($pct%)"
                        } else {
                            "Concert Hall Effect · Off"
                        },
                        color = if (uiState.settings.concertHallEnabled) Color(0xFFC4B5FD) else Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val eqSuffix = if (uiState.settings.equalizerPreset != EqualizerPreset.FLAT) {
                        " · EQ: ${uiState.settings.equalizerPreset.displayLabel}"
                    } else {
                        ""
                    }
                    Text(
                        text = "Applies to CarPlay & AA media$eqSuffix",
                        color = Color(0xFF94A3B8),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Switch(
                        checked = uiState.settings.concertHallEnabled,
                        onCheckedChange = { nextEnabled ->
                            if (nextEnabled) concertHallSliderExpanded = true
                            onConcertHallChanged(nextEnabled, uiState.settings.concertHallIntensity)
                        }
                    )
                    IconButton(
                        onClick = { concertHallSliderExpanded = !concertHallSliderExpanded }
                    ) {
                        Icon(
                            imageVector = keyboardArrowUpIcon,
                            contentDescription = if (concertHallSliderExpanded) {
                                "Collapse Audio DSP panel"
                            } else {
                                "Expand Audio DSP panel"
                            },
                            tint = Color.White,
                            modifier = Modifier.rotate(if (concertHallSliderExpanded) 0f else 180f)
                        )
                    }
                }
            }
            if (concertHallSliderExpanded) {
                Slider(
                    value = uiState.settings.concertHallIntensity,
                    onValueChange = { value ->
                        onConcertHallChanged(uiState.settings.concertHallEnabled, value)
                    },
                    valueRange = 0f..1f,
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFFA78BFA),
                        activeTrackColor = Color(0xFF8B5CF6),
                        inactiveTrackColor = Color(0xFF1E293B)
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        EqualizerPreset.entries.forEach { preset ->
                            val selected = uiState.settings.equalizerPreset == preset
                            FilterChip(
                                selected = selected,
                                onClick = { onEqualizerChanged(preset) },
                                label = { Text(preset.displayLabel, fontSize = 11.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Color(0xFF8B5CF6),
                                    selectedLabelColor = Color.White,
                                    containerColor = Color(0xFF1E293B),
                                    labelColor = Color(0xFFCBD5E1)
                                )
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.padding(start = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "Keep Sub Clean (${uiState.settings.concertHallSubCutoffHz} Hz)",
                            color = Color(0xFFCBD5E1),
                            fontSize = 11.sp
                        )
                        Switch(
                            checked = uiState.settings.concertHallPreserveSubwoofer,
                            onCheckedChange = onPreserveSubChanged
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Bottom hardware & connection status bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF141821))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "Status: ${uiState.connectionStatus}",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val usbSummary = if (uiState.usbDevices.isEmpty()) {
                    "USB: No devices attached"
                } else {
                    uiState.usbDevices.joinToString(" | ") { dev ->
                        val roleLabel = when (dev.role) {
                            DetectedUsbRole.APPLE_IPHONE -> "iPhone"
                            DetectedUsbRole.ANDROID_PHONE -> "Android"
                            DetectedUsbRole.MFI_CH341_BRIDGE -> "MFi Bridge"
                            DetectedUsbRole.UNKNOWN -> "USB Device"
                        }
                        val perm = if (dev.hasPermission) "permitted" else "tap Grant USB"
                        "${dev.displayName} [$roleLabel, $perm]"
                    }
                }
                val wifiCaps = uiState.wifiCapabilities
                val wirelessSummary = buildString {
                    append("BT Paired: ${uiState.bondedPhones.size}")
                    if (wifiCaps != null) {
                        append(" · Wi-Fi P2P: ${if (wifiCaps.p2pSupported) "Yes" else "No"}")
                        append(" · 5GHz: ${if (wifiCaps.supports5Ghz) "Yes" else "2.4GHz"}")
                    }
                }
                Text(
                    text = "$usbSummary · $wirelessSummary",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val unpermitted = uiState.usbDevices.firstOrNull {
                    !it.hasPermission && it.role != DetectedUsbRole.UNKNOWN
                } ?: uiState.usbDevices.firstOrNull { !it.hasPermission }
                if (unpermitted != null) {
                    Button(
                        onClick = { onRequestUsbPermission(unpermitted) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0A84FF))
                    ) {
                        Text("Grant USB", fontSize = 12.sp, color = Color.White)
                    }
                }
                OutlinedButton(onClick = onRefreshDevices) {
                    Text("Scan USB/BT", fontSize = 12.sp, color = Color(0xFFE2E8F0))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReceiverCard(
    title: String,
    subtitle: String,
    badge: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
    primaryActionLabel: String,
    onPrimaryAction: () -> Unit,
    secondaryActions: List<Pair<String, () -> Unit>>
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xFF141821))
            .border(1.5.dp, accentColor.copy(alpha = 0.45f), RoundedCornerShape(24.dp))
            .clickable(onClick = onPrimaryAction)
            .padding(18.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = accentColor.copy(alpha = 0.18f)
                ) {
                    Text(
                        text = badge,
                        color = accentColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }

                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Text(
                    text = subtitle,
                    color = Color(0xFF94A3B8),
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onPrimaryAction,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accentColor,
                        contentColor = Color.White
                    )
                ) {
                    Text(
                        text = primaryActionLabel,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                secondaryActions.forEach { (label, action) ->
                    OutlinedButton(
                        onClick = action,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            color = Color.White,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    label: String,
    dotColor: Color,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xFF141821))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = label,
            color = Color(0xFFE2E8F0),
            fontSize = 12.sp,
            maxLines = 1,
            softWrap = false
        )
    }
}
