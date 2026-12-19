package com.opendrive.androidauto

import com.andrerinas.openheadunit.aap.protocol.proto.Control

enum class AndroidAutoTransportMode(val displayLabel: String) {
    WIRED_USB("Wired USB"),
    WIRELESS_NATIVE("Wireless Native"),
    HEADUNIT_SERVER_TCP("Self Mode")
}

enum class AndroidAutoVideoCodec(val displayLabel: String) {
    H264("H.264"),
    H265("H.265")
}

enum class AndroidAutoHotspotMode(val displayLabel: String) {
    WIFI_P2P("Wi-Fi P2P"),
    LOCAL_ONLY_HOTSPOT("Local Hotspot"),
    MANUAL("Manual")
}

enum class AndroidAutoResolution(
    val width: Int,
    val height: Int,
    val label: String = "${width}x${height}"
) {
    AUTO(0, 0, "Auto (Screen Native)"),
    RES_800x480(800, 480),
    RES_1280x720(1280, 720),
    RES_1920x1080(1920, 1080),
    RES_2560x1440(2560, 1440)
}

data class AndroidAutoDisplaySpec(
    val width: Int,
    val height: Int,
    val codecResolution: Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType
)

object AndroidAutoDisplayResolver {
    fun resolve(
        preset: AndroidAutoResolution,
        screenWidth: Int,
        screenHeight: Int
    ): AndroidAutoDisplaySpec = when (preset) {
        AndroidAutoResolution.RES_800x480 -> AndroidAutoDisplaySpec(
            width = 800,
            height = 480,
            codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480
        )
        AndroidAutoResolution.RES_1280x720 -> AndroidAutoDisplaySpec(
            width = 1280,
            height = 720,
            codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1280x720
        )
        AndroidAutoResolution.RES_1920x1080 -> AndroidAutoDisplaySpec(
            width = 1920,
            height = 1080,
            codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1920x1080
        )
        AndroidAutoResolution.RES_2560x1440 -> AndroidAutoDisplaySpec(
            width = 2560,
            height = 1440,
            codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._2560x1440
        )
        AndroidAutoResolution.AUTO -> resolveForDisplay(screenWidth, screenHeight)
    }

    fun effectiveDensityDpi(configuredDpi: Int, spec: AndroidAutoDisplaySpec): Int {
        if (configuredDpi > 0) return configuredDpi.coerceIn(80, 480)
        val maxSide = maxOf(spec.width, spec.height)
        return when {
            maxSide >= 2400 -> 300
            maxSide >= 1800 -> 220
            maxSide >= 1200 -> 160
            else -> 130
        }
    }

    private fun resolveForDisplay(screenWidth: Int, screenHeight: Int): AndroidAutoDisplaySpec {
        val w = screenWidth.coerceAtLeast(320)
        val h = screenHeight.coerceAtLeast(240)
        return if (h > w) {
            if (w >= 1400 && h >= 2500) {
                AndroidAutoDisplaySpec(
                    width = 1440,
                    height = 2560,
                    codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1440x2560
                )
            } else if (w >= 1080 && h >= 1920) {
                AndroidAutoDisplaySpec(
                    width = 1080,
                    height = 1920,
                    codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1080x1920
                )
            } else {
                AndroidAutoDisplaySpec(
                    width = 720,
                    height = 1280,
                    codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._720x1280
                )
            }
        } else {
            when {
                w >= 2400 && h >= 1350 -> AndroidAutoDisplaySpec(
                    width = 2560,
                    height = 1440,
                    codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._2560x1440
                )
                w >= 1600 && h >= 900 -> AndroidAutoDisplaySpec(
                    width = 1920,
                    height = 1080,
                    codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1920x1080
                )
                w >= 1024 && h >= 600 -> AndroidAutoDisplaySpec(
                    width = 1280,
                    height = 720,
                    codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._1280x720
                )
                else -> AndroidAutoDisplaySpec(
                    width = 800,
                    height = 480,
                    codecResolution = Control.Service.MediaSinkService.VideoConfiguration.VideoCodecResolutionType._800x480
                )
            }
        }
    }
}

data class AndroidAutoAdapterConfig(
    val transport: AndroidAutoTransportMode = AndroidAutoTransportMode.WIRED_USB,
    val targetIp: String = "127.0.0.1",
    val targetPort: Int = 5277,
    val resolution: AndroidAutoResolution = AndroidAutoResolution.AUTO,
    val densityDpi: Int = 160,
    val fps: Int = 60,
    val codec: AndroidAutoVideoCodec = AndroidAutoVideoCodec.H264,
    val microphoneEnabled: Boolean = true,
    val audioSinkEnabled: Boolean = true,
    val audioFocusEnabled: Boolean = true,
    val locationReportingEnabled: Boolean = false,
    val nightMode: Boolean = false,
    val rightHandDrive: Boolean = false,
    val useWifiDirect: Boolean = true,
    val hotspotMode: AndroidAutoHotspotMode = if (useWifiDirect) {
        AndroidAutoHotspotMode.WIFI_P2P
    } else {
        AndroidAutoHotspotMode.LOCAL_ONLY_HOTSPOT
    },
    val manualHotspotSsid: String = "",
    val manualHotspotPassphrase: String = "",
    val targetBluetoothAddress: String = "",
    val clientCertUri: String = "",
    val clientKeyUri: String = "",
    val vehicleMake: String = "OpenDrive",
    val vehicleModel: String = "OpenDrive",
    val vehicleYear: String = "2026",
    val headUnitMake: String = "OpenDrive",
    val headUnitModel: String = "OpenDrive Receiver"
)

/**
 * Mirrors Rust `AndroidAutoStage` numeric codes in `core/src/protocols/android_auto.rs`.
 */
object AndroidAutoCoreStage {
    const val IDLE = 0
    const val USB_AOA_SWITCHING = 1
    const val WAITING_FOR_TRANSPORT = 2
    const val VERSION_NEGOTIATION = 3
    const val TLS_HANDSHAKE = 4
    const val SERVICE_DISCOVERY = 5
    const val CHANNEL_SETUP = 6
    const val STREAMING = 7
    const val FAILED = 8
}

data class AndroidAutoAdapterState(
    val running: Boolean = false,
    val streaming: Boolean = false,
    val stageCode: Int = AndroidAutoCoreStage.IDLE,
    val statusText: String = "Idle",
    val detail: String = "",
    val hotspotSsid: String? = null,
    val hotspotIp: String? = null,
    val videoWidth: Int = 1280,
    val videoHeight: Int = 720,
    val wifiDirectFallbackRequired: Boolean = false,
    val wifiDirectFallbackMessage: String? = null,
    val errorMessage: String? = null
)
