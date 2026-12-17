package com.kaios.runner.services

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * Bridges the KaiOS navigator.mozSettings API to Android SharedPreferences.
 *
 * KaiOS apps use navigator.mozSettings.createLock().get(key) and .set(obj)
 * to read/write system settings like 'language.current', 'deviceinfo.os',
 * 'ril.radio.disabled', etc.
 */
class SettingsService(private val context: Context) {

    private val TAG = "SettingsService"
    private val prefs: SharedPreferences =
        context.getSharedPreferences("kaios_settings", Context.MODE_PRIVATE)
    private val emulatorClock = EmulatorClock(context)

    /**
     * Returns a setting value by key. Returns null if not set.
     * Values are stored as strings internally.
     */
    fun getSetting(key: String): String? {
        return prefs.getString(key, null)
    }

    /**
     * Sets a setting value. The value is coerced to String for storage.
     */
    fun setSetting(key: String, value: Any?): Boolean {
        return try {
            prefs.edit().putString(key, value?.toString() ?: "").apply()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set setting $key", e)
            false
        }
    }

    /**
     * Returns all stored settings as a map for debugging.
     */
    fun getAllSettings(): Map<String, Any?> {
        return prefs.all
    }

    /**
     * Clears a specific setting.
     */
    fun clearSetting(key: String) {
        prefs.edit().remove(key).apply()
    }

    /**
     * Returns commonly-read settings with sensible defaults.
     * These are the settings KaiOS apps typically request.
     */
    fun getDefaultSettings(): Map<String, Any?> {
        return mapOf(
            "language.current" to "en-US",
            "deviceinfo.os" to "KaiOS",
            "deviceinfo.software" to "2.5.1",
            "deviceinfo.hardware" to android.os.Build.MODEL,
            "deviceinfo.platform_build_id" to android.os.Build.DISPLAY,
            "deviceinfo.platform_version" to android.os.Build.VERSION.RELEASE,
            "deviceinfo.firmware_revision" to android.os.Build.VERSION.SDK_INT.toString(),
            "deviceinfo.manufacturer" to android.os.Build.MANUFACTURER,
            "ril.radio.disabled" to "false",
            "ril.data.roaming_enabled" to "false",
            "ril.data.connected" to "false",
            "tethering.wifi.enabled" to "false",
            "tethering.wifi.max_clients" to "5",
            "bluetooth.enabled" to "false",
            "wifi.enabled" to "false",
            "wifi.screen_off" to "false",
            "audio.volume.alarm" to "7",
            "audio.volume.media" to "10",
            "audio.volume.notification" to "5",
            "audio.volume.dtfm" to "5",
            "audio.volume.telephony" to "10",
            "display.screen.timeout" to "30",
            "display.screen.brightness" to "100",
            "time.timezone" to java.util.TimeZone.getDefault().id,
            "time.date" to java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .format(java.util.Date(emulatorClock.now())),
            "operator.alpha" to "KaiOS Runner",
            "operator.mcc" to "",
            "operator.mnc" to ""
        )
    }

    /**
     * Returns a single setting with fallback to default.
     */
    fun getSettingWithDefault(key: String): String {
        val stored = getSetting(key)
        if (stored != null) return stored
        return getDefaultSettings()[key]?.toString() ?: ""
    }
}
