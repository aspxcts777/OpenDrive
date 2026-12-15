package com.opendrive.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class LegalDialogType(val title: String) {
    PRIVACY("Privacy, Cookies & Local Storage"),
    CREDITS("Open-Source Credits & Licenses"),
    SAFETY_TRADEMARKS("Safety & Trademark Disclaimer")
}

@Composable
fun LegalAndCreditsSection(
    modifier: Modifier = Modifier,
    appVersion: String = com.opendrive.BuildConfig.VERSION_NAME
) {
    var expanded by remember { mutableStateOf(false) }
    var activeDialog by remember { mutableStateOf<LegalDialogType?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF141821))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Legal, Privacy & Credits",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "OpenDrive v$appVersion • GPL-3.0 / AGPL-3.0 • Offline Notices",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "Collapse Legal" else "Expand Legal",
                tint = Color(0xFF94A3B8)
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.padding(top = 4.dp)) {
                HorizontalDivider(
                    color = Color(0xFF1E293B),
                    modifier = Modifier.padding(bottom = 8.dp)
                )

                LegalRowItem(
                    title = "Privacy, Cookies & Local Storage",
                    subtitle = "100% local processing; no analytics SDKs, ad trackers, or web cookies",
                    onClick = { activeDialog = LegalDialogType.PRIVACY }
                )
                LegalRowItem(
                    title = "Open-Source Credits & Licenses",
                    subtitle = "xcertplay (GPL-3.0), open-headunit (AGPL-3.0), Rust & Android libraries",
                    onClick = { activeDialog = LegalDialogType.CREDITS }
                )
                LegalRowItem(
                    title = "Driving Safety & Trademark Disclaimer",
                    subtitle = "Independent of Apple Inc. & Google LLC; configure only while parked",
                    onClick = { activeDialog = LegalDialogType.SAFETY_TRADEMARKS }
                )
            }
        }
    }

    activeDialog?.let { dialogType ->
        AlertDialog(
            onDismissRequest = { activeDialog = null },
            containerColor = Color(0xFF141821),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFE2E8F0),
            title = { Text(dialogType.title) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    when (dialogType) {
                        LegalDialogType.PRIVACY -> {
                            Text(
                                text = "• Local-Only Processing: Audio DSP, video decoding, and projection run locally on this head unit. OpenDrive uses no advertising SDKs, external telemetry, or web cookies.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• Local Settings & Keys: Preferences, OEM emblem/name, and any imported certificates or private keys (.p7b / .pk8 / keystore) stay on local device storage.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• Microphone & GPS: Mic audio is routed only to active CarPlay / Android Auto sessions (and monitored locally to auto-bypass Concert Hall DSP). GPS coordinates are sent only to a connected iPhone when CarPlay GPS reporting is enabled.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                        }
                        LegalDialogType.CREDITS -> {
                            Text(
                                text = "• OpenDrive Original Code: Licensed under GNU GPL-3.0-only.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• xcertplay (shilapi/xcertplay, commit 1298fb3 / tag 1.4.2): Licensed under GNU GPL-3.0 — Apple CarPlay protocol/session integration.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• open-headunit (andreknieriem/open-headunit, commit 320d0f1): Licensed under GNU AGPL-3.0 — Android Auto AAP protocol, framing, USB AOA & Conscrypt TLS core.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• Combined Work Notice: Combining GPL-3.0 and AGPL-3.0 components carries GPL-3.0 / AGPL-3.0 Section 13 source obligations upon distribution or network interaction.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• Libraries & Crates: Bouncy Castle (MIT/Bouncy Castle), Concentus (BSD-style), Conscrypt (Apache-2.0), Protobuf Java (BSD-3-Clause), AndroidX & Compose (Apache-2.0), Rust jni & cxx (MIT/Apache-2.0).",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                        }
                        LegalDialogType.SAFETY_TRADEMARKS -> {
                            Text(
                                text = "• Road Safety: Never change settings, pair devices, or troubleshoot while driving. Provided 'AS IS' without warranty; user assumes all legal and vehicle safety responsibility.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• Trademarks: OpenDrive is an independent project and is not affiliated with, endorsed by, sponsored by, or connected to Apple Inc. or Google LLC.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                            Text(
                                text = "• Apple CarPlay, CarPlay, iPhone, and Siri are trademarks of Apple Inc. Android, Android Auto, and Gemini are trademarks of Google LLC.",
                                fontSize = 13.sp,
                                color = Color(0xFFE2E8F0)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                }
            },
            confirmButton = {
                TextButton(onClick = { activeDialog = null }) {
                    Text("Close", color = Color(0xFF0A84FF))
                }
            }
        )
    }
}

@Composable
private fun LegalRowItem(
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF94A3B8)
        )
    }
}