package com.opendrive.wireless

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.core.content.ContextCompat

data class WifiDirectCapabilities(
    val wifiEnabled: Boolean,
    val p2pSupported: Boolean,
    val supports5Ghz: Boolean,
    val hasWirelessPermissions: Boolean
)

/**
 * Inspects Wi-Fi Direct / P2P availability, 5 GHz band support, and required runtime permissions
 * for Wireless CarPlay and Wireless Android Auto.
 */
class WifiDirectManager(context: Context) {
    private val appContext = context.applicationContext
    private val wifiManager = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val p2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    fun hasWirelessPermissions(): Boolean {
        val locationOk = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val nearbyOk = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
            return nearbyOk || locationOk
        }
        return locationOk
    }

    fun inspectCapabilities(): WifiDirectCapabilities {
        val wifiEnabled = wifiManager?.isWifiEnabled == true
        val p2pSupported = p2pManager != null &&
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        val supports5Ghz = wifiManager?.is5GHzBandSupported == true
        return WifiDirectCapabilities(
            wifiEnabled = wifiEnabled,
            p2pSupported = p2pSupported,
            supports5Ghz = supports5Ghz,
            hasWirelessPermissions = hasWirelessPermissions()
        )
    }

    fun requiredRuntimePermissions(): Array<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()
}
