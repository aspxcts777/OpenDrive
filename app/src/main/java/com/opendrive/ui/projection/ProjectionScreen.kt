package com.opendrive.ui.projection

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.opendrive.androidauto.AndroidAutoHotspotMode
import com.opendrive.carplay.CarPlayHotspotMode
import com.opendrive.session.OpenDriveUiState
import com.opendrive.wireless.HeadunitHotspotController
import kotlin.math.abs
import kotlin.math.hypot

enum class ProjectionMode(
    val title: String,
    val accentColor: Color,
    val upstreamName: String
) {
    CARPLAY(
        title = "Apple CarPlay",
        accentColor = Color(0xFF0A84FF),
        upstreamName = "xcertplay"
    ),
    ANDROID_AUTO(
        title = "Android Auto",
        accentColor = Color(0xFF30D158),
        upstreamName = "open-headunit"
    )
}

@SuppressLint("ClickableViewAccessibility")
@Composable
fun ProjectionScreen(
    mode: ProjectionMode,
    uiState: OpenDriveUiState,
    onAttachSurface: (Surface, Int, Int) -> Unit,
    onDetachSurface: (Surface) -> Unit,
    onTouchEvent: (MotionEvent, Int, Int) -> Boolean,
    onCancelTouch: () -> Unit,
    onRecoverSession: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenWifiSettings: () -> Unit = {},
    onOpenHotspotSettings: () -> Unit = {},
    onSwitchToLocalHotspot: () -> Unit = {},
    onExit: () -> Unit
) {
    val density = LocalDensity.current.density
    val swipeThresholdPx = THREE_FINGER_SWIPE_DISTANCE_DP * density
    val tapSlopPx = THREE_FINGER_TAP_SLOP_DP * density

    val videoW = when (mode) {
        ProjectionMode.CARPLAY -> uiState.carPlayState.streamWidth
        ProjectionMode.ANDROID_AUTO -> uiState.androidAutoState.videoWidth
    }.coerceAtLeast(1)
    val videoH = when (mode) {
        ProjectionMode.CARPLAY -> uiState.carPlayState.streamHeight
        ProjectionMode.ANDROID_AUTO -> uiState.androidAutoState.videoHeight
    }.coerceAtLeast(1)
    val streamAspect = videoW.toFloat() / videoH.toFloat()

    // Full-screen projection surface with aspect-fit sizing; a 3-finger gesture opens Settings.
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        val containerAspect = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else streamAspect
        val surfaceModifier = if (containerAspect > streamAspect) {
            Modifier.fillMaxHeight().aspectRatio(streamAspect)
        } else {
            Modifier.fillMaxWidth().aspectRatio(streamAspect)
        }
        AndroidView(
            modifier = surfaceModifier,
            factory = { ctx ->
                var gestureSequenceActive = false
                var gestureTracking = false
                var gestureTriggered = false
                var gestureStartX = 0f
                var gestureStartY = 0f
                var gestureDownTimeMs = 0L

                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            onAttachSurface(holder.surface, width.coerceAtLeast(1), height.coerceAtLeast(1))
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            w: Int,
                            h: Int
                        ) {
                            onAttachSurface(holder.surface, w, h)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            onDetachSurface(holder.surface)
                        }
                    })
                    setOnTouchListener { view, motionEvent ->
                        when (motionEvent.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                gestureSequenceActive = false
                                gestureTracking = false
                                gestureTriggered = false
                            }
                            MotionEvent.ACTION_POINTER_DOWN -> {
                                if (motionEvent.pointerCount == THREE_FINGER_COUNT && !gestureSequenceActive) {
                                    gestureSequenceActive = true
                                    gestureTracking = true
                                    gestureTriggered = false
                                    gestureDownTimeMs = motionEvent.eventTime
                                    gestureStartX = pointerCentroid(motionEvent, horizontal = true)
                                    gestureStartY = pointerCentroid(motionEvent, horizontal = false)
                                    onCancelTouch()
                                    return@setOnTouchListener true
                                }
                            }
                        }

                        if (gestureSequenceActive) {
                            when (motionEvent.actionMasked) {
                                MotionEvent.ACTION_MOVE -> {
                                    if (gestureTracking && motionEvent.pointerCount == THREE_FINGER_COUNT) {
                                        val dx = abs(pointerCentroid(motionEvent, horizontal = true) - gestureStartX)
                                        val dy = pointerCentroid(motionEvent, horizontal = false) - gestureStartY
                                        if (dy >= swipeThresholdPx && dy >= dx * THREE_FINGER_SWIPE_DIRECTION_RATIO) {
                                            gestureTriggered = true
                                            gestureTracking = false
                                            onOpenSettings()
                                        }
                                    }
                                }
                                MotionEvent.ACTION_POINTER_UP -> {
                                    if (gestureTracking && !gestureTriggered && motionEvent.pointerCount == THREE_FINGER_COUNT) {
                                        val dx = pointerCentroid(motionEvent, horizontal = true) - gestureStartX
                                        val dy = pointerCentroid(motionEvent, horizontal = false) - gestureStartY
                                        val elapsed = motionEvent.eventTime - gestureDownTimeMs
                                        if (elapsed <= THREE_FINGER_TAP_TIMEOUT_MS && hypot(dx, dy) <= tapSlopPx) {
                                            gestureTriggered = true
                                            onOpenSettings()
                                        }
                                    }
                                    gestureTracking = false
                                }
                                MotionEvent.ACTION_UP,
                                MotionEvent.ACTION_CANCEL -> {
                                    gestureSequenceActive = false
                                    gestureTracking = false
                                    gestureTriggered = false
                                }
                            }
                            return@setOnTouchListener true
                        }

                        onTouchEvent(motionEvent, view.width, view.height)
                    }
                }
            }
        )

        if (!uiState.isStreaming) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = mode.accentColor.copy(alpha = 0.18f)
                ) {
                    Text(
                        text = "${mode.title} · ${uiState.activeTransportLabel.ifBlank { mode.upstreamName }}",
                        color = mode.accentColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }

                val headingText = if (
                    uiState.wifiDirectFallbackNotice != null &&
                    uiState.connectionStatus == uiState.wifiDirectFallbackNotice
                ) {
                    "Connect via Local Hotspot"
                } else {
                    uiState.connectionStatus
                }
                Text(
                    text = headingText,
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )

                if (uiState.detailText.isNotBlank()) {
                    Text(
                        text = uiState.detailText,
                        color = Color(0xFF94A3B8),
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center
                    )
                }

                uiState.errorMessage?.let { err ->
                    Text(
                        text = err,
                        color = Color(0xFFF87171),
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }

                when {
                    uiState.wifiDirectFallbackNotice != null -> {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF451A03).copy(alpha = 0.72f),
                            modifier = Modifier
                                .border(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = uiState.wifiDirectFallbackNotice,
                                    color = Color(0xFFFDE68A),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center
                                )
                                Button(
                                    onClick = onOpenHotspotSettings,
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD97706))
                                ) {
                                    Text("Open Hotspot Settings", color = Color.White, fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    uiState.wirelessTakingTooLong -> {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF1E293B).copy(alpha = 0.85f),
                            modifier = Modifier
                                .border(1.dp, mode.accentColor.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = HeadunitHotspotController.TAKING_TIME_HINT,
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center
                                )
                                val isWifiDirectActive = when (mode) {
                                    ProjectionMode.CARPLAY -> uiState.settings.carPlayHotspotMode == CarPlayHotspotMode.WIFI_P2P
                                    ProjectionMode.ANDROID_AUTO -> uiState.settings.aaHotspotMode == AndroidAutoHotspotMode.WIFI_P2P
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(
                                        onClick = onOpenWifiSettings,
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF334155))
                                    ) {
                                        Text("Open Wi-Fi Settings", color = Color.White, fontSize = 12.sp)
                                    }
                                    if (isWifiDirectActive) {
                                        OutlinedButton(onClick = onSwitchToLocalHotspot) {
                                            Text("Use Local Hotspot", color = Color.White, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Text(
                    text = "Swipe down or tap with 3 fingers anytime for Settings",
                    color = Color(0xFF64748B),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(6.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = onRecoverSession,
                        colors = ButtonDefaults.buttonColors(containerColor = mode.accentColor)
                    ) {
                        Text("Reconnect", color = Color.White)
                    }
                    Button(
                        onClick = onOpenSettings,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF262C3A))
                    ) {
                        Text("Settings", color = Color.White)
                    }
                    OutlinedButton(onClick = onExit) {
                        Text("Disconnect", color = Color.White)
                    }
                }
            }
        }
    }
}

private fun pointerCentroid(event: MotionEvent, horizontal: Boolean): Float {
    val count = event.pointerCount.coerceAtLeast(1)
    var sum = 0f
    for (i in 0 until count) {
        sum += if (horizontal) event.getX(i) else event.getY(i)
    }
    return sum / count.toFloat()
}

private const val THREE_FINGER_COUNT = 3
private const val THREE_FINGER_SWIPE_DISTANCE_DP = 56f
private const val THREE_FINGER_TAP_SLOP_DP = 24f
private const val THREE_FINGER_SWIPE_DIRECTION_RATIO = 1.15f
private const val THREE_FINGER_TAP_TIMEOUT_MS = 450L
