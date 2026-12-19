package com.opendrive.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.opendrive.session.OpenDriveSessionCoordinator
import com.opendrive.session.OpenDriveSettingsStore

/**
 * Restores remembered projection or wireless standby cleanly after head-unit cold boot,
 * QuickBoot wake, or automotive ACC-on events.
 */
class BootCompleteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        val appContext = context.applicationContext
        val settings = OpenDriveSettingsStore(appContext).load()
        if (!settings.autoOpenPreviousDevice) return
        val coordinator = OpenDriveSessionCoordinator.get(appContext)
        coordinator.tryAutoOpenRememberedDeviceOnLaunch(appContext)
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "com.qf.action.ACC_ON",
            "com.ts.action.ACC_ON",
            "com.microntek.acc.on"
        )
    }
}
