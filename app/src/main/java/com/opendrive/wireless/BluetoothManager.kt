package com.opendrive.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager as AndroidBluetoothManager
import android.bluetooth.BluetoothProfile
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

    @SuppressLint("MissingPermission")
    fun queryConnectedBondedAddresses(onResult: (List<String>) -> Unit) {
        val adapter: BluetoothAdapter = systemBt?.adapter ?: run {
            onResult(emptyList())
            return
        }
        if (!adapter.isEnabled || !hasConnectPermission()) {
            onResult(emptyList())
            return
        }
        val a2dpState = runCatching { adapter.getProfileConnectionState(BluetoothProfile.A2DP) }
            .getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
        val headsetState = runCatching { adapter.getProfileConnectionState(BluetoothProfile.HEADSET) }
            .getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
        if (a2dpState != BluetoothProfile.STATE_CONNECTED && headsetState != BluetoothProfile.STATE_CONNECTED) {
            onResult(emptyList())
            return
        }
        val profileToCheck = if (a2dpState == BluetoothProfile.STATE_CONNECTED) {
            BluetoothProfile.A2DP
        } else {
            BluetoothProfile.HEADSET
        }
        val ok = runCatching {
            adapter.getProfileProxy(appContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    val addrs = runCatching {
                        proxy.connectedDevices.orEmpty().mapNotNull { it.address?.uppercase() }
                    }.getOrDefault(emptyList())
                    runCatching { adapter.closeProfileProxy(profile, proxy) }
                    onResult(addrs)
                }

                override fun onServiceDisconnected(profile: Int) {}
            }, profileToCheck)
        }.getOrDefault(false)
        if (!ok) onResult(emptyList())
    }
}
