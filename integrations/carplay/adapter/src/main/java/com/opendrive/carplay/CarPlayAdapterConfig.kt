package com.opendrive.carplay

enum class CarPlayTransportMode(val displayLabel: String) {
    WIRED("Wired USB"),
    WIRELESS("Wireless")
}

enum class CarPlayMfiMode {
    LOCAL_FILES,
    REMOTE,
    USB_CH341,
    LINUX_I2C
}

enum class CarPlayHotspotMode(val displayLabel: String) {
    WIFI_P2P("Wi-Fi P2P"),
    LOCAL_ONLY_HOTSPOT("Local Hotspot"),
    MANUAL("Manual")
}

enum class CarPlayResolutionPreset(
    val label: String,
    val widthPixels: Int,
    val heightPixels: Int
) {
    NATIVE("Auto (Screen Native)", 0, 0),
    RES_1280x720("1280x720", 1280, 720),
    RES_1920x1080("1920x1080", 1920, 1080),
    RES_2400x1080("2400x1080", 2400, 1080),
    RES_2560x1440("2560x1440", 2560, 1440),
    CUSTOM("Custom", 1920, 1080)
}

data class CarPlayAdapterConfig(
    val transport: CarPlayTransportMode = CarPlayTransportMode.WIRED,
    val mfiMode: CarPlayMfiMode = CarPlayMfiMode.LOCAL_FILES,
    val ch341VendorId: Int = 0x1A86,
    val ch341ProductId: Int = 0x5512,
    val ch341ResetGpio: Int? = null,
    val linuxI2cPath: String = "/dev/i2c-1",
    val remoteMfiServer: String = "",
    val remoteMfiToken: String = "",
    val localMfiCertificateUri: String = "",
    val localMfiPrivateKeyUri: String = "",
    val hotspotMode: CarPlayHotspotMode = CarPlayHotspotMode.WIFI_P2P,
    val manualHotspotSsid: String = "",
    val manualHotspotPassphrase: String = "",
    val resolutionPreset: CarPlayResolutionPreset = CarPlayResolutionPreset.NATIVE,
    val displayScaleTenths: Int = 10,
    val widthPixels: Int = 1920,
    val heightPixels: Int = 1080,
    val widthPhysicalMm: Int = 200,
    val heightPhysicalMm: Int = 112,
    val fps: Int = 60,
    val hevcEnabled: Boolean = true,
    val preferSoftwareHevc: Boolean = false,
    val rightHandDrive: Boolean = false,
    val microphoneEnabled: Boolean = true,
    val locationReportingEnabled: Boolean = false,
    val audioFocusEnabled: Boolean = true,
    val manufacturer: String = "OpenDrive",
    val model: String = "OpenDrive Receiver",
    val oemLabel: String = "OpenDrive",
    val oemIconPath: String = "",
    val targetBluetoothAddress: String = ""
) {
    fun hasLocalPkcsCredentials(): Boolean =
        localMfiCertificateUri.isNotBlank() && localMfiPrivateKeyUri.isNotBlank()

    fun isAuthReady(): Boolean = when (mfiMode) {
        CarPlayMfiMode.LOCAL_FILES -> hasLocalPkcsCredentials()
        CarPlayMfiMode.REMOTE -> remoteMfiServer.isNotBlank()
        CarPlayMfiMode.LINUX_I2C -> linuxI2cPath.isNotBlank()
        CarPlayMfiMode.USB_CH341 -> true
    }
}

/**
 * Mirrors Rust `CarPlayStage` numeric codes in `core/src/protocols/carplay.rs`.
 */
object CarPlayCoreStage {
    const val IDLE = 0
    const val DISCOVERING_MFI = 1
    const val AUTHENTICATING_MFI = 2
    const val STARTING_WIRELESS = 3
    const val WAITING_FOR_DEVICE = 4
    const val HANDSHAKING_IAP2 = 5
    const val HANDSHAKING_AIRPLAY = 6
    const val STREAMING = 7
    const val FAILED = 8
}

data class CarPlayAdapterState(
    val running: Boolean = false,
    val streaming: Boolean = false,
    val stageCode: Int = CarPlayCoreStage.IDLE,
    val statusText: String = "Idle",
    val detail: String = "",
    val hotspotSsid: String? = null,
    val hotspotAddress: String? = null,
    val peerName: String? = null,
    val streamWidth: Int = 1920,
    val streamHeight: Int = 1080,
    val wifiDirectFallbackRequired: Boolean = false,
    val wifiDirectFallbackMessage: String? = null,
    val errorMessage: String? = null,
    val retryableError: Boolean = true
)
