package com.opendrive.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.opendrive.MainActivity

/**
 * Foreground service keeping wireless/wired CarPlay & Android Auto projection sessions alive when
 * the head unit returns to home launcher or switches apps, and reacting to ignition/sleep/Wi-Fi
 * lifecycle events.
 */
class OpenDriveService : Service() {

    @Volatile private var screenOffAtMs: Long = 0L
    private var lifecycleReceiverRegistered = false

    private val systemLifecycleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val appCtx = applicationContext
            val coordinator = OpenDriveSessionCoordinator.get(appCtx)
            when (action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffAtMs = SystemClock.elapsedRealtime()
                }
                Intent.ACTION_SCREEN_ON -> {
                    val sleptMs = if (screenOffAtMs > 0L) {
                        SystemClock.elapsedRealtime() - screenOffAtMs
                    } else {
                        0L
                    }
                    screenOffAtMs = 0L
                    if (sleptMs >= SLEEP_WAKE_THRESHOLD_MS) {
                        coordinator.onSystemWakeFromSleep(appCtx)
                    }
                }
                Intent.ACTION_SHUTDOWN,
                "android.intent.action.QUICKBOOT_POWEROFF" -> {
                    coordinator.onLinkLossShutdown()
                }
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val wifiState = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    if (wifiState == WifiManager.WIFI_STATE_DISABLING || wifiState == WifiManager.WIFI_STATE_DISABLED) {
                        coordinator.onWifiRadioDisabled()
                    } else if (wifiState == WifiManager.WIFI_STATE_ENABLED) {
                        coordinator.onWifiRadioEnabled(appCtx)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        registerLifecycleReceiver()
    }

    override fun onDestroy() {
        synchronized(serviceLock) {
            foregroundActive = false
            startRequested = false
            stopPending = false
        }
        unregisterLifecycleReceiver()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "Projection active"
        val notification = buildNotification(status)
        enterForeground(notification)

        val shouldStopNow = synchronized(serviceLock) {
            startRequested = false
            foregroundActive = true
            val pending = stopPending
            stopPending = false
            pending
        }
        if (shouldStopNow) {
            synchronized(serviceLock) {
                foregroundActive = false
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun enterForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val baseTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                intArrayOf(
                    baseTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                    baseTypes,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                intArrayOf(baseTypes)
            }
            for (typeMask in candidates) {
                val started = runCatching {
                    startForeground(NOTIFICATION_ID, notification, typeMask)
                    true
                }.getOrDefault(false)
                if (started) return
            }
        }
        runCatching { startForeground(NOTIFICATION_ID, notification) }
    }

    private fun registerLifecycleReceiver() {
        if (lifecycleReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction("android.intent.action.QUICKBOOT_POWEROFF")
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(systemLifecycleReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(systemLifecycleReceiver, filter)
            }
            lifecycleReceiverRegistered = true
        }
    }

    private fun unregisterLifecycleReceiver() {
        if (!lifecycleReceiverRegistered) return
        lifecycleReceiverRegistered = false
        runCatching { unregisterReceiver(systemLifecycleReceiver) }
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "OpenDrive Projection",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pending = PendingIntent.getActivity(this, 0, launchIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenDrive")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "opendrive_projection"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_STATUS = "status"
        private const val SLEEP_WAKE_THRESHOLD_MS = 60_000L

        private val serviceLock = Any()
        @Volatile private var startRequested = false
        @Volatile private var foregroundActive = false
        @Volatile private var stopPending = false

        fun start(context: Context, status: String) {
            val intent = Intent(context, OpenDriveService::class.java).putExtra(EXTRA_STATUS, status)
            synchronized(serviceLock) {
                stopPending = false
                startRequested = true
            }
            val started = runCatching {
                context.startForegroundService(intent)
                true
            }.getOrDefault(false)
            if (!started) {
                synchronized(serviceLock) {
                    startRequested = false
                    stopPending = false
                }
            }
        }

        fun stop(context: Context) {
            val shouldStopImmediately = synchronized(serviceLock) {
                when {
                    foregroundActive -> {
                        stopPending = false
                        startRequested = false
                        true
                    }
                    startRequested -> {
                        // Defer stopService until onStartCommand promotes the pending startForegroundService.
                        stopPending = true
                        false
                    }
                    else -> false
                }
            }
            if (shouldStopImmediately) {
                runCatching { context.stopService(Intent(context, OpenDriveService::class.java)) }
            }
        }
    }
}
