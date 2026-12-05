package com.opendrive.androidauto

enum class AndroidAutoTransportMode {
    WIRED_USB,
    WIRELESS_NATIVE,
    HEADUNIT_SERVER_TCP
}

enum class AndroidAutoVideoCodec {
    H264,
    H265
}

enum class AndroidAutoHotspotMode {
    WIFI_P2P,
    LOCAL_ONLY_HOTSPOT,
    MANUAL
}

enum class AndroidAutoResolution(val width: Int, val height: Int) {
    RES_800x480(800, 480),
    RES_1280x720(1280, 720),
    RES_1920x1080(1920, 1080)
}

data class AndroidAutoAdapterConfig(
    val transport: AndroidAutoTransportMode = AndroidAutoTransportMode.WIRED_USB,
    val targetIp: String = "127.0.0.1",
    val targetPort: Int = 5277,
    val resolution: AndroidAutoResolution = AndroidAutoResolution.RES_1280x720,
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
    val errorMessage: String? = null
)
