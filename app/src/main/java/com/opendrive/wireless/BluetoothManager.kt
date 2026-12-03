package com.opendrive.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager as AndroidBluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

data class PairedPhoneDevice(
    val name: String,
    val address: String
)

/**
 * Manages Bluetooth adapter state, runtime permissions, and paired device discovery
 * for Wireless Apple CarPlay and Wireless Android Auto handshakes.
 */
class BluetoothManager(context: Context) {
    private val appContext = context.applicationContext
    private val systemBt = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? AndroidBluetoothManager

    fun isSupported(): Boolean = systemBt?.adapter != null

    fun isEnabled(): Boolean = systemBt?.adapter?.isEnabled == true

    fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun bondedDevices(): List<PairedPhoneDevice> {
        val adapter: BluetoothAdapter = systemBt?.adapter ?: return emptyList()
        if (!adapter.isEnabled || !hasConnectPermission()) return emptyList()
        return runCatching {
            adapter.bondedDevices.orEmpty().map { dev: BluetoothDevice ->
                PairedPhoneDevice(
                    name = dev.name ?: dev.address,
                    address = dev.address
                )
            }.sortedBy { it.name.lowercase() }
        }.getOrDefault(emptyList())
    }
}
