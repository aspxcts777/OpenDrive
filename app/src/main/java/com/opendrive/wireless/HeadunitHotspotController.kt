package com.opendrive.wireless

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Best-effort helper to inspect or enable the headunit's built-in system hotspot and open
 * the Android Hotspot / Wi-Fi settings screens when OS restrictions prevent toggling it directly.
 */
object HeadunitHotspotController {

    const val WIFI_DIRECT_CONNECTING_LABEL = "Connecting via Wi-Fi Direct"
    const val TAKING_TIME_HINT = "Taking time? Connect to Wi-Fi manually"
    const val WIFI_DIRECT_FALLBACK_MESSAGE =
        "Looks like something went wrong or this headunit doesn't support Wi-Fi Direct. Connect via local hotspot"

    /**
     * Returns true if the headunit's system SoftAP / tethering hotspot appears active.
     */
    fun isSystemHotspotEnabled(context: Context): Boolean {
        val app = context.applicationContext
        val wifiMgr = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr != null) {
            val apFlag = runCatching {
                val method = wifiMgr.javaClass.getMethod("isWifiApEnabled")
                method.invoke(wifiMgr) as? Boolean
            }.getOrNull()
            if (apFlag == true) return true
            val apState = runCatching {
                (wifiMgr.javaClass.getMethod("getWifiApState").invoke(wifiMgr) as? Number)?.toInt()
            }.getOrNull()
            if (apState == 13) return true
        }
        return findActiveSystemHotspotIp() != null
    }

    /**
     * Attempts to turn on the headunit's system Wi-Fi hotspot programmatically (succeeds on some
     * permissive/custom headunit AOSP ROMs, returns false on standard unprivileged Android).
     */
    @Suppress("DEPRECATION")
    fun tryEnableSystemHotspot(context: Context): Boolean {
        val app = context.applicationContext
        if (isSystemHotspotEnabled(app)) return true

        val wifiMgr = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr != null) {
            val legacyStarted = runCatching {
                val method = wifiMgr.javaClass.getMethod(
                    "setWifiApEnabled",
                    WifiConfiguration::class.java,
                    Boolean::class.javaPrimitiveType
                )
                method.invoke(wifiMgr, null, true) as? Boolean == true
            }.getOrDefault(false)
            if (legacyStarted && waitUntilHotspotActive(app, timeoutMs = 1_500L)) {
                return true
            }
        }

        // Some Android 7-10 ROMs expose startTethering with a permissive callback signature.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val connMgr = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (connMgr != null) {
                val invoked = runCatching {
                    val cbClass = Class.forName("android.net.ConnectivityManager\$OnStartTetheringCallback")
                    val startMethod = connMgr.javaClass.getMethod(
                        "startTethering",
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType,
                        cbClass
                    )
                    startMethod.invoke(connMgr, 0, false, null)
                    true
                }.getOrDefault(false)
                if (invoked && waitUntilHotspotActive(app, timeoutMs = 1_500L)) {
                    return true
                }
            }
        }

        return isSystemHotspotEnabled(app)
    }

    /**
     * Ordered candidate Intents for opening Android's Hotspot & Tethering settings screen.
     */
    fun buildHotspotSettingsIntents(): List<Intent> = listOf(
        Intent().setClassName("com.android.settings", "com.android.settings.Settings\$TetherSettingsActivity"),
        Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
        Intent("android.settings.TETHER_SETTINGS"),
        Intent(Settings.ACTION_WIRELESS_SETTINGS),
        Intent(Settings.ACTION_WIFI_SETTINGS)
    )

    /**
     * Opens the headunit's Hotspot & Tethering Settings page so the user can toggle Hotspot on.
     */
    fun openHotspotSettings(context: Context): Boolean {
        val pm = context.packageManager
        val isActivity = context is android.app.Activity
        for (candidate in buildHotspotSettingsIntents()) {
            val intent = Intent(candidate).apply {
                if (!isActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolvable = runCatching { pm.resolveActivity(intent, 0) != null }.getOrDefault(false)
            if (!resolvable) continue
            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return openWifiSettings(context)
    }

    /**
     * Opens the system Wi-Fi settings panel or full Wi-Fi settings activity.
     */
    fun openWifiSettings(context: Context): Boolean {
        val isActivity = context is android.app.Activity
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Intent(Settings.Panel.ACTION_WIFI))
            }
            add(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
        for (candidate in candidates) {
            val intent = Intent(candidate).apply {
                if (!isActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }

    fun findActiveSystemHotspotIp(): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val n = iface.name.lowercase()
            if (n.startsWith("tun") || n.startsWith("rmnet") || n.startsWith("dummy") || n.contains("p2p")) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress ?: continue
                    if (n.contains("ap") || n.contains("swlan") || n.contains("softap") || host.startsWith("192.168.43.")) {
                        return host
                    }
                }
            }
        }
        return null
    }

    private fun waitUntilHotspotActive(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isSystemHotspotEnabled(context)) return true
            runCatching { Thread.sleep(150L) }
        }
        return isSystemHotspotEnabled(context)
    }
}
