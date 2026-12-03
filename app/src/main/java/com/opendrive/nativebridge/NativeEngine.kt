package com.opendrive.nativebridge

/**
 * Safe Kotlin/JNI interface to the Rust `libopendrive.so` session & device core.
 */
object NativeEngine {
    const val DEVICE_UNKNOWN = 0
    const val DEVICE_IOS = 1
    const val DEVICE_ANDROID = 2

    const val TRANSPORT_USB = 1
    const val TRANSPORT_BLUETOOTH = 2
    const val TRANSPORT_WIFI_DIRECT = 3
    const val TRANSPORT_WIFI_TCP = 4

    const val STATE_DISCONNECTED = 0
    const val STATE_DEVICE_DETECTED = 1
    const val STATE_CONNECTING = 2
    const val STATE_CONNECTED = 3
    const val STATE_FAILED = 4

    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        isLoaded = runCatching {
            System.loadLibrary("opendrive")
            true
        }.getOrDefault(false)
    }

    fun safeInitialize(): Boolean =
        if (isLoaded) runCatching { initialize() }.getOrDefault(false) else false

    external fun initialize(): Boolean
    external fun getEngineVersion(): String
    external fun classifyUsbDevice(
        vendorId: Int,
        productId: Int,
        manufacturer: String?,
        product: String?
    ): Int

    external fun onDeviceDetected(deviceType: Int, transportKind: Int): Int
    external fun startConnection(): Boolean
    external fun onConnectionSucceeded(): Boolean
    external fun onConnectionFailed(reason: String): Boolean
    external fun onConnectionTimedOut(): Boolean
    external fun retryConnection(): Boolean
    external fun onDeviceRemoved(deviceType: Int, transportKind: Int): Boolean
    external fun disconnect(): Boolean

    external fun getSessionStateCode(): Int
    external fun getActiveDeviceType(): Int
    external fun getActiveTransportKind(): Int
    external fun getLastFailureReason(): String

    external fun updateCarPlayStage(stageCode: Int, detail: String)
    external fun updateAndroidAutoStage(stageCode: Int, detail: String)
    external fun recordProtocolMetrics(
        deviceType: Int,
        videoFrames: Long,
        audioPackets: Long,
        touchEvents: Long
    )

    external fun getProtocolTelemetrySnapshot(): String
}
