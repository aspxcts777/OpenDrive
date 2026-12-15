package com.opendrive.system

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.opendrive.usb.DetectedUsbDevice

data class SystemPrerequisitesStatus(
    val bluetoothSupported: Boolean = false,
    val bluetoothEnabled: Boolean = false,
    val wifiSupported: Boolean = false,
    val wifiEnabled: Boolean = false,
    val p2pSupported: Boolean = false,
    val locationServicesEnabled: Boolean = true,
    val hasBluetoothPermissions: Boolean = false,
    val hasWifiPermissions: Boolean = false,
    val hasMicrophonePermission: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val carPlayVpnPrepared: Boolean = true,
    val unpermittedUsbCount: Int = 0,
    val missingPermissions: List<String> = emptyList()
) {
    val wirelessReady: Boolean
        get() = hasBluetoothPermissions &&
            hasWifiPermissions &&
            bluetoothEnabled &&
            wifiEnabled &&
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || locationServicesEnabled)

    val issueCount: Int
        get() {
            var count = 0
            if (missingPermissions.isNotEmpty()) count++
            if (bluetoothSupported && !bluetoothEnabled) count++
            if (wifiSupported && !wifiEnabled) count++
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !locationServicesEnabled) count++
            if (!carPlayVpnPrepared) count++
            if (unpermittedUsbCount > 0) count++
            return count
        }
}

object SystemPrerequisitesInspector {
    fun inspect(context: Context, usbDevices: List<DetectedUsbDevice>): SystemPrerequisitesStatus {
        val app = context.applicationContext
        val btMgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val btAdapter = btMgr?.adapter
        val wifiMgr = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val locMgr = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

        val btPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            listOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }

        val wifiPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missing = mutableListOf<String>()
        val runtimePerms = buildList {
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
        }.distinct()

        for (perm in runtimePerms) {
            if (ContextCompat.checkSelfPermission(app, perm) != PackageManager.PERMISSION_GRANTED) {
                missing += perm
            }
        }

        val hasBt = btPermissions.all {
            ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
        }
        val hasWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(app, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            wifiPermissions.all {
                ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
            }
        }
        val hasMic = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val btEnabled = runCatching { btAdapter?.isEnabled == true }.getOrDefault(false)
        val wifiEnabled = runCatching { wifiMgr?.isWifiEnabled == true }.getOrDefault(false)
        val p2pSupported = app.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        val locEnabled = locMgr?.let { LocationManagerCompat.isLocationEnabled(it) } ?: true
        val vpnPrepared = runCatching { VpnService.prepare(app) == null }.getOrDefault(true)
        val unpermittedUsb = usbDevices.count { !it.hasPermission }

        return SystemPrerequisitesStatus(
            bluetoothSupported = btAdapter != null,
            bluetoothEnabled = btEnabled,
            wifiSupported = wifiMgr != null,
            wifiEnabled = wifiEnabled,
            p2pSupported = p2pSupported,
            locationServicesEnabled = locEnabled,
            hasBluetoothPermissions = hasBt,
            hasWifiPermissions = hasWifi,
            hasMicrophonePermission = hasMic,
            hasNotificationPermission = hasNotif,
            carPlayVpnPrepared = vpnPrepared,
            unpermittedUsbCount = unpermittedUsb,
            missingPermissions = missing
        )
    }

    @Suppress("DEPRECATION")
    fun tryEnableBluetoothSilently(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return false
        val btMgr = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btMgr?.adapter ?: return false
        if (adapter.isEnabled) return true
        return runCatching { adapter.enable() }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun tryEnableWifiSilently(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return false
        val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        if (wifiMgr.isWifiEnabled) return true
        return runCatching { wifiMgr.setWifiEnabled(true) }.getOrDefault(false)
    }
}
