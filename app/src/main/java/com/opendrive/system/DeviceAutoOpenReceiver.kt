package com.opendrive.system

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.opendrive.session.OpenDriveSessionCoordinator

/**
 * Listens for Bluetooth device connections (ACL / A2DP / HFP) and wakes OpenDrive automatically
 * when a previously connected phone connects while `autoOpenPreviousDevice` is enabled.
 */
class DeviceAutoOpenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            ?: return

        val shouldHandle = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED) ==
                    BluetoothProfile.STATE_CONNECTED
            }
            else -> false
        }
        if (!shouldHandle) return

        val address = device.address ?: return
        val coordinator = OpenDriveSessionCoordinator.get(context.applicationContext)
        coordinator.handleBluetoothDeviceConnected(context.applicationContext, address)
    }
}
