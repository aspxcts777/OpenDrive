package com.opendrive.session

import android.content.Context
import com.opendrive.androidauto.AndroidAutoAdapterConfig
import com.opendrive.androidauto.AndroidAutoHotspotMode
import com.opendrive.androidauto.AndroidAutoResolution
import com.opendrive.androidauto.AndroidAutoTransportMode
import com.opendrive.androidauto.AndroidAutoVideoCodec
import com.opendrive.audio.EqualizerPreset
import com.opendrive.carplay.CarPlayAdapterConfig
import com.opendrive.carplay.CarPlayHotspotMode
import com.opendrive.carplay.CarPlayMfiMode
import com.opendrive.carplay.CarPlayResolutionPreset
import com.opendrive.carplay.CarPlayTransportMode

data class OpenDriveSettings(
    val autoConnectUsb: Boolean = true,
    val autoEnablePrerequisites: Boolean = true,
    val autoOpenPreviousDevice: Boolean = true,
    val concertHallEnabled: Boolean = false,
    val concertHallIntensity: Float = 0.55f,
    val concertHallPreserveSubwoofer: Boolean = true,
    val concertHallSubCutoffHz: Int = 100,
    val equalizerPreset: EqualizerPreset = EqualizerPreset.FLAT,
    val dspHighPassHz: Int = 0,
    val dspLowPassHz: Int = 0,
    // Vehicle / OEM branding
    val oemName: String = "OpenDrive",
    val oemModel: String = "OpenDrive Receiver",
    val oemIconPath: String = "",
    // CarPlay settings (xcertplay — software .p7b + .pk8 authentication only)
    val carPlayTransport: CarPlayTransportMode = CarPlayTransportMode.WIRED,
    val carPlayLocalCertUri: String = "",
    val carPlayLocalKeyUri: String = "",
    val carPlayHotspotMode: CarPlayHotspotMode = CarPlayHotspotMode.WIFI_P2P,
    val carPlayManualSsid: String = "",
    val carPlayManualPassphrase: String = "",
    val carPlayResolutionPreset: CarPlayResolutionPreset = CarPlayResolutionPreset.NATIVE,
    val carPlayScaleTenths: Int = 10,
    val carPlayWidth: Int = 1920,
    val carPlayHeight: Int = 1080,
    val carPlayFps: Int = 60,
    val carPlayHevc: Boolean = true,
    val carPlayRightHandDrive: Boolean = false,
    val carPlayMicEnabled: Boolean = true,
    val carPlayLocationEnabled: Boolean = false,
    // Android Auto settings (open-headunit)
    val aaTransport: AndroidAutoTransportMode = AndroidAutoTransportMode.WIRED_USB,
    val aaServerIp: String = "127.0.0.1",
    val aaServerPort: Int = 5277,
    val aaResolution: AndroidAutoResolution = AndroidAutoResolution.AUTO,
    val aaDensityDpi: Int = 0,
    val aaFps: Int = 60,
    val aaCodec: AndroidAutoVideoCodec = AndroidAutoVideoCodec.H264,
    val aaMicEnabled: Boolean = true,
    val aaAudioEnabled: Boolean = true,
    val aaNightMode: Boolean = false,
    val aaUseWifiDirect: Boolean = true,
    val aaHotspotMode: AndroidAutoHotspotMode = if (aaUseWifiDirect) {
        AndroidAutoHotspotMode.WIFI_P2P
    } else {
        AndroidAutoHotspotMode.LOCAL_ONLY_HOTSPOT
    },
    val aaManualSsid: String = "",
    val aaManualPassphrase: String = "",
    val aaTargetBluetoothMac: String = "",
    val aaClientCertUri: String = "",
    val aaClientKeyUri: String = ""
) {
    fun toCarPlayConfig(overrideTransport: CarPlayTransportMode? = null): CarPlayAdapterConfig =
        CarPlayAdapterConfig(
            transport = overrideTransport ?: carPlayTransport,
            mfiMode = CarPlayMfiMode.LOCAL_FILES,
            localMfiCertificateUri = carPlayLocalCertUri,
            localMfiPrivateKeyUri = carPlayLocalKeyUri,
            hotspotMode = carPlayHotspotMode,
            manualHotspotSsid = carPlayManualSsid,
            manualHotspotPassphrase = carPlayManualPassphrase,
            resolutionPreset = carPlayResolutionPreset,
            displayScaleTenths = carPlayScaleTenths,
            widthPixels = carPlayWidth,
            heightPixels = carPlayHeight,
            fps = carPlayFps,
            hevcEnabled = carPlayHevc,
            rightHandDrive = carPlayRightHandDrive,
            microphoneEnabled = carPlayMicEnabled,
            locationReportingEnabled = carPlayLocationEnabled,
            manufacturer = oemName.ifBlank { "OpenDrive" },
            model = oemModel.ifBlank { oemName.ifBlank { "OpenDrive Receiver" } },
            oemLabel = oemName.ifBlank { "OpenDrive" },
            oemIconPath = oemIconPath
        )

    fun hasCarPlayAuthConfigured(): Boolean =
        carPlayLocalCertUri.isNotBlank() && carPlayLocalKeyUri.isNotBlank()

    fun resolveReconnectCarPlayTransport(
        previousSettings: OpenDriveSettings,
        activeTransport: CarPlayTransportMode?
    ): CarPlayTransportMode = if (carPlayTransport != previousSettings.carPlayTransport) {
        carPlayTransport
    } else {
        activeTransport ?: carPlayTransport
    }

    fun resolveReconnectAndroidAutoTransport(
        previousSettings: OpenDriveSettings,
        activeTransport: AndroidAutoTransportMode?
    ): AndroidAutoTransportMode = if (aaTransport != previousSettings.aaTransport) {
        aaTransport
    } else {
        activeTransport ?: aaTransport
    }

    fun toAndroidAutoConfig(overrideTransport: AndroidAutoTransportMode? = null): AndroidAutoAdapterConfig =
        AndroidAutoAdapterConfig(
            transport = overrideTransport ?: aaTransport,
            targetIp = aaServerIp,
            targetPort = aaServerPort,
            resolution = aaResolution,
            densityDpi = aaDensityDpi,
            fps = aaFps,
            codec = aaCodec,
            microphoneEnabled = aaMicEnabled,
            audioSinkEnabled = aaAudioEnabled,
            nightMode = aaNightMode,
            useWifiDirect = aaHotspotMode == AndroidAutoHotspotMode.WIFI_P2P,
            hotspotMode = aaHotspotMode,
            manualHotspotSsid = aaManualSsid,
            manualHotspotPassphrase = aaManualPassphrase,
            targetBluetoothAddress = aaTargetBluetoothMac,
            clientCertUri = aaClientCertUri,
            clientKeyUri = aaClientKeyUri,
            vehicleMake = oemName.ifBlank { "OpenDrive" },
            vehicleModel = oemModel.ifBlank { oemName.ifBlank { "OpenDrive Receiver" } },
            headUnitMake = oemName.ifBlank { "OpenDrive" },
            headUnitModel = oemModel.ifBlank { oemName.ifBlank { "OpenDrive Receiver" } }
        )
}

class OpenDriveSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): OpenDriveSettings {
        val defaults = OpenDriveSettings()
        return OpenDriveSettings(
            autoConnectUsb = prefs.getBoolean("auto_connect_usb", defaults.autoConnectUsb),
            autoEnablePrerequisites = prefs.getBoolean("auto_enable_prereqs", defaults.autoEnablePrerequisites),
            autoOpenPreviousDevice = prefs.getBoolean("auto_open_prev_device", defaults.autoOpenPreviousDevice),
            concertHallEnabled = prefs.getBoolean("concert_hall_enabled", defaults.concertHallEnabled),
            concertHallIntensity = prefs.getFloat("concert_hall_intensity", defaults.concertHallIntensity).coerceIn(0f, 1f),
            concertHallPreserveSubwoofer = prefs.getBoolean("concert_hall_preserve_sub", defaults.concertHallPreserveSubwoofer),
            concertHallSubCutoffHz = prefs.getInt("concert_hall_sub_hz", defaults.concertHallSubCutoffHz).coerceIn(10, 120),
            equalizerPreset = enumOrDefault(prefs.getString("eq_preset", null), defaults.equalizerPreset),
            dspHighPassHz = prefs.getInt("dsp_hpf_hz", defaults.dspHighPassHz).coerceAtLeast(0),
            dspLowPassHz = prefs.getInt("dsp_lpf_hz", defaults.dspLowPassHz).coerceAtLeast(0),
            oemName = prefs.getString("oem_name", defaults.oemName) ?: defaults.oemName,
            oemModel = prefs.getString("oem_model", defaults.oemModel) ?: defaults.oemModel,
            oemIconPath = prefs.getString("oem_icon_path", "").orEmpty(),
            carPlayTransport = enumOrDefault(prefs.getString("cp_transport", null), defaults.carPlayTransport),
            carPlayLocalCertUri = prefs.getString("cp_local_cert_uri", "").orEmpty(),
            carPlayLocalKeyUri = prefs.getString("cp_local_key_uri", "").orEmpty(),
            carPlayHotspotMode = enumOrDefault(prefs.getString("cp_hotspot_mode", null), defaults.carPlayHotspotMode),
            carPlayManualSsid = prefs.getString("cp_manual_ssid", "").orEmpty(),
            carPlayManualPassphrase = prefs.getString("cp_manual_psk", "").orEmpty(),
            carPlayResolutionPreset = enumOrDefault(prefs.getString("cp_res_preset", null), defaults.carPlayResolutionPreset),
            carPlayScaleTenths = prefs.getInt("cp_scale_tenths", defaults.carPlayScaleTenths).coerceIn(3, 10),
            carPlayWidth = prefs.getInt("cp_width", defaults.carPlayWidth),
            carPlayHeight = prefs.getInt("cp_height", defaults.carPlayHeight),
            carPlayFps = prefs.getInt("cp_fps", defaults.carPlayFps),
            carPlayHevc = prefs.getBoolean("cp_hevc", defaults.carPlayHevc),
            carPlayRightHandDrive = prefs.getBoolean("cp_rhd", defaults.carPlayRightHandDrive),
            carPlayMicEnabled = prefs.getBoolean("cp_mic", defaults.carPlayMicEnabled),
            carPlayLocationEnabled = prefs.getBoolean("cp_loc", defaults.carPlayLocationEnabled),
            aaTransport = enumOrDefault(prefs.getString("aa_transport", null), defaults.aaTransport),
            aaServerIp = prefs.getString("aa_server_ip", defaults.aaServerIp) ?: defaults.aaServerIp,
            aaServerPort = prefs.getInt("aa_server_port", defaults.aaServerPort),
            aaResolution = loadAaResolution(defaults.aaResolution),
            aaDensityDpi = prefs.getInt("aa_dpi", defaults.aaDensityDpi),
            aaFps = prefs.getInt("aa_fps", defaults.aaFps),
            aaCodec = enumOrDefault(prefs.getString("aa_codec", null), defaults.aaCodec),
            aaMicEnabled = prefs.getBoolean("aa_mic", defaults.aaMicEnabled),
            aaAudioEnabled = prefs.getBoolean("aa_audio", defaults.aaAudioEnabled),
            aaNightMode = prefs.getBoolean("aa_night", defaults.aaNightMode),
            aaUseWifiDirect = prefs.getBoolean("aa_wifi_direct", defaults.aaUseWifiDirect),
            aaHotspotMode = enumOrDefault(
                prefs.getString("aa_hotspot_mode", null),
                if (prefs.getBoolean("aa_wifi_direct", defaults.aaUseWifiDirect)) {
                    AndroidAutoHotspotMode.WIFI_P2P
                } else {
                    AndroidAutoHotspotMode.LOCAL_ONLY_HOTSPOT
                }
            ),
            aaManualSsid = prefs.getString("aa_manual_ssid", "").orEmpty(),
            aaManualPassphrase = prefs.getString("aa_manual_psk", "").orEmpty(),
            aaTargetBluetoothMac = prefs.getString("aa_bt_mac", "").orEmpty(),
            aaClientCertUri = prefs.getString("aa_cert_uri", "").orEmpty(),
            aaClientKeyUri = prefs.getString("aa_key_uri", "").orEmpty()
        )
    }

    fun save(settings: OpenDriveSettings) {
        prefs.edit()
            .putBoolean("auto_connect_usb", settings.autoConnectUsb)
            .putBoolean("auto_enable_prereqs", settings.autoEnablePrerequisites)
            .putBoolean("auto_open_prev_device", settings.autoOpenPreviousDevice)
            .putBoolean("concert_hall_enabled", settings.concertHallEnabled)
            .putFloat("concert_hall_intensity", settings.concertHallIntensity.coerceIn(0f, 1f))
            .putBoolean("concert_hall_preserve_sub", settings.concertHallPreserveSubwoofer)
            .putInt("concert_hall_sub_hz", settings.concertHallSubCutoffHz.coerceIn(10, 120))
            .putString("eq_preset", settings.equalizerPreset.name)
            .putInt("dsp_hpf_hz", settings.dspHighPassHz)
            .putInt("dsp_lpf_hz", settings.dspLowPassHz)
            .putString("oem_name", settings.oemName)
            .putString("oem_model", settings.oemModel)
            .putString("oem_icon_path", settings.oemIconPath)
            .putString("cp_transport", settings.carPlayTransport.name)
            .putString("cp_local_cert_uri", settings.carPlayLocalCertUri)
            .putString("cp_local_key_uri", settings.carPlayLocalKeyUri)
            .putString("cp_hotspot_mode", settings.carPlayHotspotMode.name)
            .putString("cp_manual_ssid", settings.carPlayManualSsid)
            .putString("cp_manual_psk", settings.carPlayManualPassphrase)
            .putString("cp_res_preset", settings.carPlayResolutionPreset.name)
            .putInt("cp_scale_tenths", settings.carPlayScaleTenths)
            .putInt("cp_width", settings.carPlayWidth)
            .putInt("cp_height", settings.carPlayHeight)
            .putInt("cp_fps", settings.carPlayFps)
            .putBoolean("cp_hevc", settings.carPlayHevc)
            .putBoolean("cp_rhd", settings.carPlayRightHandDrive)
            .putBoolean("cp_mic", settings.carPlayMicEnabled)
            .putBoolean("cp_loc", settings.carPlayLocationEnabled)
            .putString("aa_transport", settings.aaTransport.name)
            .putString("aa_server_ip", settings.aaServerIp)
            .putInt("aa_server_port", settings.aaServerPort)
            .putString("aa_res", settings.aaResolution.name)
            .putBoolean(KEY_AA_AUTO_RES_MIGRATED, true)
            .putInt("aa_dpi", settings.aaDensityDpi)
            .putInt("aa_fps", settings.aaFps)
            .putString("aa_codec", settings.aaCodec.name)
            .putBoolean("aa_mic", settings.aaMicEnabled)
            .putBoolean("aa_audio", settings.aaAudioEnabled)
            .putBoolean("aa_night", settings.aaNightMode)
            .putBoolean("aa_wifi_direct", settings.aaHotspotMode == AndroidAutoHotspotMode.WIFI_P2P)
            .putString("aa_hotspot_mode", settings.aaHotspotMode.name)
            .putString("aa_manual_ssid", settings.aaManualSsid)
            .putString("aa_manual_psk", settings.aaManualPassphrase)
            .putString("aa_bt_mac", settings.aaTargetBluetoothMac)
            .putString("aa_cert_uri", settings.aaClientCertUri)
            .putString("aa_key_uri", settings.aaClientKeyUri)
            .apply()
    }

    private fun loadAaResolution(defaultResolution: AndroidAutoResolution): AndroidAutoResolution {
        val raw = prefs.getString("aa_res", null)
        if (!prefs.getBoolean(KEY_AA_AUTO_RES_MIGRATED, false)) {
            val migrated = if (raw.isNullOrBlank() || raw == AndroidAutoResolution.RES_1280x720.name) {
                AndroidAutoResolution.AUTO
            } else {
                enumOrDefault(raw, defaultResolution)
            }
            prefs.edit()
                .putString("aa_res", migrated.name)
                .putBoolean(KEY_AA_AUTO_RES_MIGRATED, true)
                .apply()
            return migrated
        }
        return enumOrDefault(raw, defaultResolution)
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(raw: String?, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == raw } ?: fallback

    fun recordRememberedConnection(
        modeName: String,
        transportName: String,
        btAddress: String? = null,
        usbSignature: String? = null
    ) {
        val editor = prefs.edit()
            .putString("last_conn_mode", modeName)
            .putString("last_conn_transport", transportName)
        if (!btAddress.isNullOrBlank()) {
            val normalized = btAddress.uppercase()
            editor.putString("last_bt_address", normalized)
            editor.putString("bt_mode_$normalized", "$modeName|$transportName")
        }
        if (!usbSignature.isNullOrBlank()) {
            editor.putString("last_usb_sig", usbSignature)
        }
        editor.apply()
    }

    fun getRememberedBtConnection(btAddress: String): Pair<String, String>? {
        val normalized = btAddress.uppercase()
        val stored = prefs.getString("bt_mode_$normalized", null)
        if (!stored.isNullOrBlank() && stored.contains('|')) {
            val parts = stored.split('|', limit = 2)
            return parts[0] to parts[1]
        }
        return null
    }

    fun getLastBtAddress(): String = prefs.getString("last_bt_address", "").orEmpty()

    fun getLastRememberedConnection(): Triple<String, String, String>? {
        val mode = prefs.getString("last_conn_mode", null) ?: return null
        val transport = prefs.getString("last_conn_transport", null) ?: return null
        val usbSig = prefs.getString("last_usb_sig", "").orEmpty()
        return Triple(mode, transport, usbSig)
    }

    private companion object {
        const val PREFS = "opendrive_settings"
        const val KEY_AA_AUTO_RES_MIGRATED = "aa_auto_res_migrated"
    }
}
