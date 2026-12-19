package com.opendrive.system

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.opendrive.session.OpenDriveSessionCoordinator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Automatically launches OpenDrive and restores the remembered projection mode when a previously
 * connected iPhone or Android device connects over Bluetooth.
 *
 * Multiple profiles (ACL, A2DP, Headset/HFP) fire within milliseconds for a single phone connect;
 * a 15-second monotonic burst cooldown deduplicates them per MAC address.
 */
class DeviceAutoOpenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val shouldCheck = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
            ACTION_HEADSET_CLIENT_CONNECTION_STATE_CHANGED -> {
                intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
            }
            else -> false
        }
        if (!shouldCheck) return

        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val address = device?.address?.takeIf { it.isNotBlank() } ?: return
        if (!tryAcquireBurstSlot(address)) return

        val appContext = context.applicationContext
        val coordinator = OpenDriveSessionCoordinator.get(appContext)
        coordinator.handleBluetoothDeviceConnected(appContext, address)
    }

    companion object {
        private const val ACTION_HEADSET_CLIENT_CONNECTION_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"
        private const val BT_BURST_DEBOUNCE_MS = 15_000L
        private val lastTriggeredAtMs = ConcurrentHashMap<String, Long>()

        internal fun tryAcquireBurstSlot(
            address: String,
            nowMs: Long = SystemClock.elapsedRealtime()
        ): Boolean {
            val key = address.trim().uppercase(Locale.US)
            val prev = lastTriggeredAtMs[key]
            if (prev != null && nowMs - prev < BT_BURST_DEBOUNCE_MS) {
                return false
            }
            lastTriggeredAtMs[key] = nowMs
            return true
        }
    }
}
