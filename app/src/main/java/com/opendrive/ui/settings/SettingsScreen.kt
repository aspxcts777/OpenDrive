package com.opendrive.ui.settings

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opendrive.R
import com.opendrive.androidauto.AndroidAutoDisplayResolver
import com.opendrive.androidauto.AndroidAutoHotspotMode
import com.opendrive.androidauto.AndroidAutoResolution
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.androidauto.AndroidAutoVideoCodec
import com.opendrive.carplay.CarPlayHotspotMode
import com.opendrive.carplay.CarPlayResolutionPreset
import com.opendrive.carplay.CarPlayTransportMode
import com.opendrive.session.OpenDriveSettings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: OpenDriveSettings,
    sessionActive: Boolean,
    rustTelemetry: String,
    detectedScreenWidth: Int,
    detectedScreenHeight: Int,
    oemIconBitmap: Bitmap?,
    errorMessage: String? = null,
    statusBanner: String? = null,
    onSave: (OpenDriveSettings) -> Unit,
    onSaveAndReconnect: (OpenDriveSettings) -> Unit,
    onDisconnect: () -> Unit,
    onPickOemIcon: () -> Unit,
    onResetOemIcon: () -> Unit,
    onPickCarPlayCert: () -> Unit,
    onPickCarPlayKey: () -> Unit,
    onScanCarPlayFolder: () -> Unit,
    onPickAaCert: () -> Unit,
    onPickAaKey: () -> Unit,
    onScanAaFolder: () -> Unit,
    onConcertHallChanged: (enabled: Boolean, intensity: Float) -> Unit = { _, _ -> },
    onBack: () -> Unit
) {
    var draft by remember { mutableStateOf(settings) }
    var carPlayWidthText by remember { mutableStateOf(settings.carPlayWidth.toString()) }
    var carPlayHeightText by remember { mutableStateOf(settings.carPlayHeight.toString()) }
    var aaPortText by remember { mutableStateOf(settings.aaServerPort.toString()) }

    LaunchedEffect(
        settings.oemIconPath,
        settings.carPlayLocalCertUri,
        settings.carPlayLocalKeyUri,
        settings.aaClientCertUri,
        settings.aaClientKeyUri,
        settings.concertHallEnabled,
        settings.concertHallIntensity
    ) {
        draft = draft.copy(
            oemIconPath = settings.oemIconPath,
            carPlayLocalCertUri = settings.carPlayLocalCertUri,
            carPlayLocalKeyUri = settings.carPlayLocalKeyUri,
            aaClientCertUri = settings.aaClientCertUri,
            aaClientKeyUri = settings.aaClientKeyUri,
            concertHallEnabled = settings.concertHallEnabled,
            concertHallIntensity = settings.concertHallIntensity
        )
    }

    fun resolvedDraft(): OpenDriveSettings = draft.copy(
        carPlayWidth = carPlayWidthText.toIntOrNull()?.coerceIn(320, 4096) ?: draft.carPlayWidth,
        carPlayHeight = carPlayHeightText.toIntOrNull()?.coerceIn(240, 4096) ?: draft.carPlayHeight,
        aaServerPort = aaPortText.toIntOrNull()?.coerceIn(1, 65535) ?: draft.aaServerPort
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0D14))
            .windowInsetsPadding(WindowInsets.displayCutout)
            .imePadding()
            .padding(24.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "OpenDrive Settings",
                    color = Color.White,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Configure Apple CarPlay (xcertplay) & Android Auto (open-headunit). Swipe down with 3 fingers during projection to return here.",
                    color = Color(0xFF94A3B8),
                    fontSize = 13.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onBack) {
                    Text("Back", color = Color.White)
                }
                if (sessionActive) {
                    OutlinedButton(onClick = onDisconnect) {
                        Text("Disconnect", color = Color(0xFFF87171))
                    }
                }
                OutlinedButton(
                    onClick = {
                        onSave(resolvedDraft())
                        onBack()
                    }
                ) {
                    Text("Save", color = Color.White)
                }
                if (sessionActive) {
                    Button(
                        onClick = { onSaveAndReconnect(resolvedDraft()) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0A84FF))
                    ) {
                        Text("Save & Reconnect", color = Color.White)
                    }
                }
            }
        }

        if (!errorMessage.isNullOrBlank() || !statusBanner.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            val isErr = !errorMessage.isNullOrBlank()
            Text(
                text = if (isErr) errorMessage!! else statusBanner!!,
                color = if (isErr) Color(0xFFFCA5A5) else Color(0xFF86EFAC),
                fontSize = 13.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isErr) Color(0xFF3F1D24) else Color(0xFF132E22))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // General + Rust Telemetry
            SettingsSection(title = "General & Rust Core") {
                ToggleRow(
                    label = "Auto-connect on USB attach",
                    checked = draft.autoConnectUsb,
                    onCheckedChange = { draft = draft.copy(autoConnectUsb = it) }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val pct = (draft.concertHallIntensity * 100).roundToInt()
                    Button(
                        onClick = {
                            val nextEnabled = !draft.concertHallEnabled
                            draft = draft.copy(concertHallEnabled = nextEnabled)
                            onConcertHallChanged(nextEnabled, draft.concertHallIntensity)
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (draft.concertHallEnabled) Color(0xFF8B5CF6) else Color(0xFF1E293B),
                            contentColor = Color.White
                        )
                    ) {
                        Text(
                            text = if (draft.concertHallEnabled) {
                                "Concert Hall Effect: On ($pct%)"
                            } else {
                                "Concert Hall Effect: Off"
                            },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Switch(
                        checked = draft.concertHallEnabled,
                        onCheckedChange = { nextEnabled ->
                            draft = draft.copy(concertHallEnabled = nextEnabled)
                            onConcertHallChanged(nextEnabled, draft.concertHallIntensity)
                        }
                    )
                }
                Slider(
                    value = draft.concertHallIntensity,
                    onValueChange = { value ->
                        draft = draft.copy(concertHallIntensity = value)
                        onConcertHallChanged(draft.concertHallEnabled, value)
                    },
                    valueRange = 0f..1f,
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFFA78BFA),
                        activeTrackColor = Color(0xFF8B5CF6),
                        inactiveTrackColor = Color(0xFF1E293B)
                    )
                )
                if (rustTelemetry.isNotBlank()) {
                    Text(
                        text = "Telemetry: $rustTelemetry",
                        color = Color(0xFF94A3B8),
                        fontSize = 12.sp
                    )
                }
            }

            // Vehicle / OEM Emblem & Name
            SettingsSection(title = "Vehicle / OEM Identity") {
                Text(
                    text = "Customize the CarPlay home-button icon & label, Android Auto vehicle identity, and OpenDrive header.",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (oemIconBitmap != null) {
                        Image(
                            bitmap = oemIconBitmap.asImageBitmap(),
                            contentDescription = "Selected OEM emblem",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(14.dp))
                        )
                    } else {
                        Image(
                            painter = painterResource(id = R.drawable.ic_opendrive_logo),
                            contentDescription = "Default OpenDrive emblem",
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(14.dp))
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = onPickOemIcon) {
                            Text("Choose Car Emblem", color = Color.White)
                        }
                        if (draft.oemIconPath.isNotBlank()) {
                            OutlinedButton(onClick = {
                                draft = draft.copy(oemIconPath = "")
                                onResetOemIcon()
                            }) {
                                Text("Reset Default Icon", color = Color(0xFFF87171))
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(modifier = Modifier.weight(1f)) {
                        DarkTextField(
                            value = draft.oemName,
                            label = "Car Brand / OEM Name (e.g. Porsche, BMW, Honda)",
                            onValueChange = { draft = draft.copy(oemName = it) }
                        )
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        DarkTextField(
                            value = draft.oemModel,
                            label = "Model / Head Unit Label",
                            onValueChange = { draft = draft.copy(oemModel = it) }
                        )
                    }
                }
            }

            // Apple CarPlay (xcertplay)
            SettingsSection(title = "Apple CarPlay (xcertplay)") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onPickCarPlayCert) {
                        Text(
                            text = if (draft.carPlayLocalCertUri.isBlank()) {
                                "Pick .p7b Certificate"
                            } else {
                                "Change .p7b Certificate"
                            },
                            color = Color.White
                        )
                    }
                    OutlinedButton(onClick = onPickCarPlayKey) {
                        Text(
                            text = if (draft.carPlayLocalKeyUri.isBlank()) {
                                "Pick .pk8 Private Key"
                            } else {
                                "Change .pk8 Private Key"
                            },
                            color = Color.White
                        )
                    }
                    OutlinedButton(onClick = onScanCarPlayFolder) {
                        Text("Rescan assets/mfi", color = Color.White)
                    }
                }

                Text("Default Transport", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CarPlayTransportMode.entries.forEach { mode ->
                        ChoiceChip(
                            label = mode.name,
                            selected = draft.carPlayTransport == mode,
                            accent = Color(0xFF0A84FF),
                            onClick = { draft = draft.copy(carPlayTransport = mode) }
                        )
                    }
                }

                Text("CarPlay Resolution", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CarPlayResolutionPreset.entries.forEach { preset ->
                        val chipLabel = if (preset == CarPlayResolutionPreset.NATIVE) {
                            "Auto (${detectedScreenWidth}x$detectedScreenHeight)"
                        } else {
                            preset.label
                        }
                        ChoiceChip(
                            label = chipLabel,
                            selected = draft.carPlayResolutionPreset == preset,
                            accent = Color(0xFF0A84FF),
                            onClick = { draft = draft.copy(carPlayResolutionPreset = preset) }
                        )
                    }
                }

                if (draft.carPlayResolutionPreset == CarPlayResolutionPreset.CUSTOM) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(modifier = Modifier.weight(1f)) {
                            DarkTextField(
                                value = carPlayWidthText,
                                label = "Custom Width (px)",
                                keyboardType = KeyboardType.Number,
                                onValueChange = { raw ->
                                    val digits = raw.filter(Char::isDigit).take(4)
                                    carPlayWidthText = digits
                                    digits.toIntOrNull()?.takeIf { it in 320..4096 }?.let { w ->
                                        draft = draft.copy(carPlayWidth = w)
                                    }
                                }
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            DarkTextField(
                                value = carPlayHeightText,
                                label = "Custom Height (px)",
                                keyboardType = KeyboardType.Number,
                                onValueChange = { raw ->
                                    val digits = raw.filter(Char::isDigit).take(4)
                                    carPlayHeightText = digits
                                    digits.toIntOrNull()?.takeIf { it in 240..4096 }?.let { h ->
                                        draft = draft.copy(carPlayHeight = h)
                                    }
                                }
                            )
                        }
                    }
                }

                Text("Display Scale & Frame Rate", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5, 7, 8, 9, 10).forEach { tenths ->
                        val scaleLabel = if (tenths == 10) "1.0x (Full)" else "${tenths / 10}.${tenths % 10}x"
                        ChoiceChip(
                            label = scaleLabel,
                            selected = draft.carPlayScaleTenths == tenths,
                            accent = Color(0xFF0A84FF),
                            onClick = { draft = draft.copy(carPlayScaleTenths = tenths) }
                        )
                    }
                    listOf(30, 60).forEach { fps ->
                        ChoiceChip(
                            label = "$fps FPS",
                            selected = draft.carPlayFps == fps,
                            accent = Color(0xFF0A84FF),
                            onClick = { draft = draft.copy(carPlayFps = fps) }
                        )
                    }
                }

                Text("Wireless Hotspot Mode", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CarPlayHotspotMode.entries.forEach { hs ->
                        ChoiceChip(
                            label = hs.name,
                            selected = draft.carPlayHotspotMode == hs,
                            accent = Color(0xFF0A84FF),
                            onClick = { draft = draft.copy(carPlayHotspotMode = hs) }
                        )
                    }
                }
                if (draft.carPlayHotspotMode == CarPlayHotspotMode.MANUAL) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(modifier = Modifier.weight(1f)) {
                            DarkTextField(
                                value = draft.carPlayManualSsid,
                                label = "Manual Hotspot SSID",
                                onValueChange = { draft = draft.copy(carPlayManualSsid = it) }
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            DarkTextField(
                                value = draft.carPlayManualPassphrase,
                                label = "Manual Hotspot Password",
                                onValueChange = { draft = draft.copy(carPlayManualPassphrase = it) }
                            )
                        }
                    }
                }

                ToggleRow(
                    label = "HEVC (H.265) video",
                    checked = draft.carPlayHevc,
                    onCheckedChange = { draft = draft.copy(carPlayHevc = it) }
                )
                ToggleRow(
                    label = "Right-Hand Drive layout",
                    checked = draft.carPlayRightHandDrive,
                    onCheckedChange = { draft = draft.copy(carPlayRightHandDrive = it) }
                )
                ToggleRow(
                    label = "CarPlay Microphone Uplink",
                    checked = draft.carPlayMicEnabled,
                    onCheckedChange = { draft = draft.copy(carPlayMicEnabled = it) }
                )
                ToggleRow(
                    label = "Report GPS Location to iPhone",
                    checked = draft.carPlayLocationEnabled,
                    onCheckedChange = { draft = draft.copy(carPlayLocationEnabled = it) }
                )
            }

            // Android Auto (open-headunit)
            SettingsSection(title = "Android Auto (open-headunit)") {
                Text("Default Transport", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AndroidAutoTransportMode.entries.forEach { mode ->
                        ChoiceChip(
                            label = mode.name,
                            selected = draft.aaTransport == mode,
                            accent = Color(0xFF30D158),
                            onClick = { draft = draft.copy(aaTransport = mode) }
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(modifier = Modifier.weight(0.7f)) {
                        DarkTextField(
                            value = draft.aaServerIp,
                            label = "Headunit Server IP (for HEADUNIT_SERVER_TCP)",
                            onValueChange = { draft = draft.copy(aaServerIp = it) }
                        )
                    }
                    Box(modifier = Modifier.weight(0.3f)) {
                        DarkTextField(
                            value = aaPortText,
                            label = "Port",
                            keyboardType = KeyboardType.Number,
                            onValueChange = { raw ->
                                val digits = raw.filter(Char::isDigit).take(5)
                                aaPortText = digits
                                digits.toIntOrNull()?.takeIf { it in 1..65535 }?.let { p ->
                                    draft = draft.copy(aaServerPort = p)
                                }
                            }
                        )
                    }
                }
                DarkTextField(
                    value = draft.aaTargetBluetoothMac,
                    label = "Phone Bluetooth MAC (optional Native AA wake target)",
                    onValueChange = { draft = draft.copy(aaTargetBluetoothMac = it) }
                )

                Text("Projection Resolution", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AndroidAutoResolution.entries.forEach { res ->
                        val chipLabel = if (res == AndroidAutoResolution.AUTO) {
                            val resolved = AndroidAutoDisplayResolver.resolve(
                                AndroidAutoResolution.AUTO,
                                detectedScreenWidth,
                                detectedScreenHeight
                            )
                            "Auto (${resolved.width}x${resolved.height})"
                        } else {
                            res.label
                        }
                        ChoiceChip(
                            label = chipLabel,
                            selected = draft.aaResolution == res,
                            accent = Color(0xFF30D158),
                            onClick = { draft = draft.copy(aaResolution = res) }
                        )
                    }
                }

                Text("Video Codec", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AndroidAutoVideoCodec.entries.forEach { codec ->
                        ChoiceChip(
                            label = codec.name,
                            selected = draft.aaCodec == codec,
                            accent = Color(0xFF30D158),
                            onClick = { draft = draft.copy(aaCodec = codec) }
                        )
                    }
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onPickAaCert) {
                        Text(
                            if (draft.aaClientCertUri.isBlank()) "Import AA TLS Cert" else "AA Cert Imported",
                            color = Color.White
                        )
                    }
                    OutlinedButton(onClick = onPickAaKey) {
                        Text(
                            if (draft.aaClientKeyUri.isBlank()) "Import AA TLS Key" else "AA Key Imported",
                            color = Color.White
                        )
                    }
                    OutlinedButton(onClick = onScanAaFolder) {
                        Text("Rescan assets/aa", color = Color.White)
                    }
                }

                Text("Wireless Hotspot Mode", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AndroidAutoHotspotMode.entries.forEach { hs ->
                        ChoiceChip(
                            label = hs.name,
                            selected = draft.aaHotspotMode == hs,
                            accent = Color(0xFF30D158),
                            onClick = {
                                draft = draft.copy(
                                    aaHotspotMode = hs,
                                    aaUseWifiDirect = hs == AndroidAutoHotspotMode.WIFI_P2P
                                )
                            }
                        )
                    }
                }
                if (draft.aaHotspotMode == AndroidAutoHotspotMode.MANUAL) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(modifier = Modifier.weight(1f)) {
                            DarkTextField(
                                value = draft.aaManualSsid,
                                label = "Manual Hotspot SSID",
                                onValueChange = { draft = draft.copy(aaManualSsid = it) }
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            DarkTextField(
                                value = draft.aaManualPassphrase,
                                label = "Manual Hotspot Password",
                                onValueChange = { draft = draft.copy(aaManualPassphrase = it) }
                            )
                        }
                    }
                }
                ToggleRow(
                    label = "Android Auto Audio Output",
                    checked = draft.aaAudioEnabled,
                    onCheckedChange = { draft = draft.copy(aaAudioEnabled = it) }
                )
                ToggleRow(
                    label = "Android Auto Microphone Uplink",
                    checked = draft.aaMicEnabled,
                    onCheckedChange = { draft = draft.copy(aaMicEnabled = it) }
                )
                ToggleRow(
                    label = "Night Mode",
                    checked = draft.aaNightMode,
                    onCheckedChange = { draft = draft.copy(aaNightMode = it) }
                )
            }
            LegalAndCreditsSection(appVersion = "1.0")
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF141821))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title,
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
        content()
    }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, color = Color(0xFFE2E8F0), fontSize = 14.sp)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ChoiceChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) accent else Color(0xFF1E293B),
            contentColor = Color.White
        )
    ) {
        Text(label, fontSize = 12.sp)
    }
}

@Composable
private fun DarkTextField(
    value: String,
    label: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    onValueChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = Modifier.fillMaxWidth(),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedLabelColor = Color(0xFF94A3B8),
            unfocusedLabelColor = Color(0xFF94A3B8)
        )
    )
}
