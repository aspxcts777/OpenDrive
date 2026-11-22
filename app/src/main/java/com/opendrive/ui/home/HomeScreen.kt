package com.opendrive.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opendrive.ui.projection.ProjectionMode

@Composable
fun HomeScreen(
    engineReady: Boolean,
    onLaunchMode: (ProjectionMode) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0D14))
            .padding(24.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Header: OpenDrive branding + native engine status
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "OpenDrive",
                    color = Color.White,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Unified CarPlay & Android Auto Receiver",
                    color = Color(0xFF94A3B8),
                    fontSize = 14.sp
                )
            }

            StatusPill(
                label = if (engineReady) "Rust Core: Connected" else "UI Shell (JNI Pending)",
                dotColor = if (engineReady) Color(0xFF30D158) else Color(0xFFF59E0B)
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Main launch tiles
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            ReceiverTile(
                title = "Apple CarPlay",
                subtitle = "Wired USB & Wireless · Tap to open preview shell",
                badge = "iOS",
                accentColor = Color(0xFF0A84FF),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                onClick = { onLaunchMode(ProjectionMode.CARPLAY) }
            )

            ReceiverTile(
                title = "Android Auto",
                subtitle = "Wired USB & Wireless · Tap to open preview shell",
                badge = "ANDROID",
                accentColor = Color(0xFF30D158),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                onClick = { onLaunchMode(ProjectionMode.ANDROID_AUTO) }
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Bottom connection bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF141821))
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Connection Status: Disconnected",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Connect an iPhone or Android phone via USB once USB Host & JNI are wired up.",
                    color = Color(0xFF94A3B8),
                    fontSize = 13.sp
                )
            }

            Text(
                text = "v0.1.0",
                color = Color(0xFF64748B),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun ReceiverTile(
    title: String,
    subtitle: String,
    badge: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(28.dp))
            .background(Color(0xFF141821))
            .border(1.5.dp, accentColor.copy(alpha = 0.45f), RoundedCornerShape(28.dp))
            .clickable(onClick = onClick)
            .padding(28.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = accentColor.copy(alpha = 0.18f)
            ) {
                Text(
                    text = badge,
                    color = accentColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = subtitle,
                    color = Color(0xFF94A3B8),
                    fontSize = 15.sp
                )
            }
        }
    }
}

@Composable
private fun StatusPill(label: String, dotColor: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xFF141821))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = label,
            color = Color(0xFFE2E8F0),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
    }
}