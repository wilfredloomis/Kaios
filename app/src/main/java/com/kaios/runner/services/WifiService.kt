package com.kaios.runner.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log

/**
 * Bridges the KaiOS navigator.mozWifiManager API to Android's WifiManager.
 *
 * Provides real WiFi scanning, connection info, and network management.
 * KaiOS apps use mozWifiManager.getNetworks(), connectionInformation, etc.
 */
class WifiService(private val context: Context) {

    private val TAG = "WifiService"

    /** Anonymised MAC returned by Android 6+ when the real MAC is withheld. */
    private val DEFAULT_MAC_ADDRESS = "02:00:00:00:00:00"

    private val wifiManager: WifiManager?
        get() = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val connectivityManager: ConnectivityManager?
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** Whether WiFi hardware is available. */
    val isAvailable: Boolean
        get() = wifiManager != null

    /** Whether WiFi is currently enabled. */
    val isEnabled: Boolean
        get() = wifiManager?.isWifiEnabled ?: false

    /**
     * Returns comprehensive WiFi status info for the JS bridge.
     */
    fun getWifiInfo(): Map<String, Any?> {
        val wm = wifiManager
        if (wm == null) {
            return mapOf(
                "available" to false,
                "enabled" to false,
                "connected" to false,
                "ssid" to "",
                "bssid" to "",
                "rssi" to 0,
                "linkSpeed" to 0,
                "frequency" to 0,
                "ipAddress" to "",
                "macAddress" to "",
                "state" to "unavailable"
            )
        }

        val connectionInfo = wm.connectionInfo
        val isConnected = connectionInfo != null &&
            connectionInfo.networkId != -1 &&
            isNetworkConnected()

        return mapOf(
            "available" to true,
            "enabled" to wm.isWifiEnabled,
            "connected" to isConnected,
            "ssid" to (connectionInfo?.ssid?.trim('"') ?: ""),
            "bssid" to (connectionInfo?.bssid ?: ""),
            "rssi" to (connectionInfo?.rssi ?: 0),
            "linkSpeed" to (connectionInfo?.linkSpeed ?: 0),
            "frequency" to (connectionInfo?.frequency ?: 0),
            "ipAddress" to intToIp(connectionInfo?.ipAddress ?: 0),
            "macAddress" to wifiMacAddress(connectionInfo),
            "state" to when {
                !wm.isWifiEnabled -> "disabled"
                isConnected -> "connected"
                else -> "disconnected"
            },
            "dhcpInfo" to getDhcpInfo()
        )
    }

    /**
     * Starts a WiFi scan. Results are retrieved via getScanResults().
     * Requires ACCESS_FINE_LOCATION on Android 8+.
     */
    fun startScan(): Boolean {
        return try {
            wifiManager?.startScan() ?: false
        } catch (e: SecurityException) {
            Log.w(TAG, "WiFi scan requires location permission", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "WiFi scan failed", e)
            false
        }
    }

    /**
     * Returns the latest scan results.
     */
    fun getScanResults(): List<Map<String, Any?>> {
        return try {
            wifiManager?.scanResults?.map { result ->
                mapOf(
                    // ScanResult exposes public fields SSID/BSSID, not getters.
                    "ssid" to (result.SSID ?: ""),
                    "bssid" to (result.BSSID ?: ""),
                    "capabilities" to (result.capabilities ?: ""),
                    "level" to result.level,
                    "frequency" to result.frequency,
                    "timestamp" to result.timestamp,
                    "channelWidth" to getChannelWidth(result),
                    "centerFreq0" to result.centerFreq0,
                    "centerFreq1" to result.centerFreq1,
                    "is80211mcResponder" to (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) result.is80211mcResponder else false),
                    "security" to parseSecurity(result.capabilities)
                )
            } ?: emptyList()
        } catch (e: SecurityException) {
            Log.w(TAG, "Scan results require location permission", e)
            emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "getScanResults failed", e)
            emptyList()
        }
    }

    /**
     * Connects to a WiFi network by SSID.
     */
    fun connectToNetwork(ssid: String, password: String? = null): Boolean {
        val wm = wifiManager ?: return false
        try {
            // Remove existing config for this SSID
            val existingConfig = wm.configuredNetworks?.find {
                it.SSID?.trim('"') == ssid
            }
            if (existingConfig != null) {
                wm.removeNetwork(existingConfig.networkId)
            }

            val config = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                if (password != null && password.isNotEmpty()) {
                    // WPA/WPA2
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                    preSharedKey = "\"$password\""
                } else {
                    // Open network
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                }
            }

            val netId = wm.addNetwork(config)
            if (netId == -1) return false

            wm.disconnect()
            wm.enableNetwork(netId, true)
            wm.reconnect()
            return true
        } catch (e: SecurityException) {
            Log.w(TAG, "WiFi connect requires CHANGE_WIFI_STATE permission", e)
            return false
        } catch (e: Exception) {
            Log.e(TAG, "connectToNetwork failed", e)
            return false
        }
    }

    /**
     * Disconnects from the current WiFi network.
     */
    fun disconnect(): Boolean {
        return try {
            wifiManager?.disconnect()
            true
        } catch (e: Exception) {
            Log.e(TAG, "disconnect failed", e)
            false
        }
    }

    /** Enables WiFi. */
    fun enable(): Boolean {
        return try {
            wifiManager?.isWifiEnabled = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "enable failed", e)
            false
        }
    }

    /** Disables WiFi. */
    fun disable(): Boolean {
        return try {
            wifiManager?.isWifiEnabled = false
            true
        } catch (e: Exception) {
            Log.e(TAG, "disable failed", e)
            false
        }
    }

    /**
     * Returns the configured (saved) networks.
     */
    fun getConfiguredNetworks(): List<Map<String, Any?>> {
        return try {
            wifiManager?.configuredNetworks?.map { config ->
                mapOf(
                    "ssid" to (config.SSID?.trim('"') ?: ""),
                    "networkId" to config.networkId,
                    "status" to config.status,
                    "security" to when {
                        config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) -> "WPA-PSK"
                        config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_EAP) -> "WPA-EAP"
                        config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.IEEE8021X) -> "IEEE8021X"
                        else -> "NONE"
                    },
                    "priority" to config.priority,
                    "hidden" to config.hiddenSSID
                )
            } ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "getConfiguredNetworks failed", e)
            emptyList()
        }
    }

    /**
     * Removes a saved network configuration by SSID.
     */
    fun forgetNetwork(ssid: String): Boolean {
        val wm = wifiManager ?: return false
        return try {
            val config = wm.configuredNetworks?.find {
                it.SSID?.trim('"') == ssid
            } ?: return false
            wm.removeNetwork(config.networkId)
            wm.saveConfiguration()
            true
        } catch (e: Exception) {
            Log.e(TAG, "forgetNetwork failed", e)
            false
        }
    }

    private fun isNetworkConnected(): Boolean {
        val cm = connectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun getDhcpInfo(): Map<String, Any?> {
        val dhcp = wifiManager?.dhcpInfo ?: return emptyMap()
        return mapOf(
            "ipAddress" to intToIp(dhcp.ipAddress),
            "gateway" to intToIp(dhcp.gateway),
            "netmask" to intToIp(dhcp.netmask),
            "dns1" to intToIp(dhcp.dns1),
            "dns2" to intToIp(dhcp.dns2),
            "serverAddress" to intToIp(dhcp.serverAddress),
            "leaseDuration" to dhcp.leaseDuration
        )
    }

    private fun intToIp(addr: Int): String {
        return "${addr and 0xFF}.${(addr shr 8) and 0xFF}.${(addr shr 16) and 0xFF}.${(addr shr 24) and 0xFF}"
    }

    @Suppress("DEPRECATION")
    private fun getChannelWidth(result: ScanResult): String = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M -> "unknown"
        result.channelWidth == ScanResult.CHANNEL_WIDTH_20MHZ -> "20MHz"
        result.channelWidth == ScanResult.CHANNEL_WIDTH_40MHZ -> "40MHz"
        result.channelWidth == ScanResult.CHANNEL_WIDTH_80MHZ -> "80MHz"
        result.channelWidth == ScanResult.CHANNEL_WIDTH_160MHZ -> "160MHz"
        result.channelWidth == ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> "80+80MHz"
        else -> "unknown"
    }

    /**
     * Returns the WiFi MAC address.
     *
     * Note: the MAC address lives on [WifiInfo], not [WifiManager]. Since
     * Android 6 (API 23) the platform returns the anonymised constant
     * 02:00:00:00:00:00 to apps for privacy, so callers should treat this as
     * informational only.
     */
    @Suppress("DEPRECATION")
    private fun wifiMacAddress(info: WifiInfo?): String {
        return try {
            info?.macAddress ?: DEFAULT_MAC_ADDRESS
        } catch (e: Exception) {
            Log.w(TAG, "macAddress unavailable", e)
            DEFAULT_MAC_ADDRESS
        }
    }

    private fun parseSecurity(capabilities: String?): List<String> {
        val caps = capabilities ?: return emptyList()
        val securities = mutableListOf<String>()
        if (caps.contains("WPA3", ignoreCase = true)) securities.add("WPA3")
        if (caps.contains("WPA2", ignoreCase = true)) securities.add("WPA2")
        if (caps.contains("WPA", ignoreCase = true) && !caps.contains("WPA2", ignoreCase = true)) securities.add("WPA")
        if (caps.contains("WEP", ignoreCase = true)) securities.add("WEP")
        if (caps.contains("ESS", ignoreCase = true) && securities.isEmpty()) securities.add("NONE")
        return securities.ifEmpty { listOf("NONE") }
    }
}
