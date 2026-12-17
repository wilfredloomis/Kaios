package com.kaios.runner.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

enum class AppTrust { WEB, SIGNED_DEVELOPER, SYSTEM_UNSUPPORTED }

enum class KaiosPermission(
    val permissionName: String,
    val androidPermission: String?,
    val requiredTrust: AppTrust,
    val description: String
) {
    VIBRATE("vibrate", android.Manifest.permission.VIBRATE, AppTrust.WEB, "Vibration"),
    GEOLOCATION("geolocation", android.Manifest.permission.ACCESS_FINE_LOCATION, AppTrust.WEB, "Location"),
    NOTIFICATIONS("desktop-notification", android.Manifest.permission.POST_NOTIFICATIONS, AppTrust.WEB, "Notifications"),
    BATTERY("battery", null, AppTrust.WEB, "Battery Status"),
    STORAGE("device-storage:apps", null, AppTrust.WEB, "App Storage"),
    STORAGE_MUSIC("device-storage:music", android.Manifest.permission.READ_EXTERNAL_STORAGE, AppTrust.WEB, "Music Storage"),
    STORAGE_PICTURES("device-storage:pictures", android.Manifest.permission.READ_EXTERNAL_STORAGE, AppTrust.WEB, "Picture Storage"),
    STORAGE_VIDEOS("device-storage:videos", android.Manifest.permission.READ_EXTERNAL_STORAGE, AppTrust.WEB, "Video Storage"),
    CAMERA("camera", android.Manifest.permission.CAMERA, AppTrust.SIGNED_DEVELOPER, "Camera"),
    AUDIO_CAPTURE("audio-capture", android.Manifest.permission.RECORD_AUDIO, AppTrust.SIGNED_DEVELOPER, "Microphone"),
    CONTACTS_READ("contacts:read", android.Manifest.permission.READ_CONTACTS, AppTrust.SIGNED_DEVELOPER, "Read Contacts"),
    CONTACTS_WRITE("contacts:write", android.Manifest.permission.WRITE_CONTACTS, AppTrust.SIGNED_DEVELOPER, "Write Contacts"),
    ALARMS("alarms", null, AppTrust.WEB, "Alarms"),
    TETHERING("tethering", null, AppTrust.SYSTEM_UNSUPPORTED, "Network Tethering"),
    BLUETOOTH("bluetooth", android.Manifest.permission.BLUETOOTH_CONNECT, AppTrust.SIGNED_DEVELOPER, "Bluetooth"),
    SMS("sms", null, AppTrust.SYSTEM_UNSUPPORTED, "SMS"),
    TELEPHONY("telephony", android.Manifest.permission.READ_PHONE_STATE, AppTrust.SIGNED_DEVELOPER, "Telephony"),
    NFC("nfc", android.Manifest.permission.NFC, AppTrust.WEB, "NFC");

    companion object {
        fun fromString(name: String): KaiosPermission? =
            entries.find { it.permissionName == name }

        fun getSupportedPermissions(): List<KaiosPermission> =
            entries.filter { it.requiredTrust != AppTrust.SYSTEM_UNSUPPORTED }
    }
}

class PermissionManager(private val context: Context) {

    fun classifyTrust(manifestPermissions: List<String>, isSigned: Boolean): AppTrust {
        val hasPrivileged = manifestPermissions.any { perm ->
            KaiosPermission.fromString(perm)?.requiredTrust == AppTrust.SYSTEM_UNSUPPORTED
        }
        return when {
            hasPrivileged -> AppTrust.SYSTEM_UNSUPPORTED
            isSigned -> AppTrust.SIGNED_DEVELOPER
            else -> AppTrust.WEB
        }
    }

    fun getSupportedPermissions(declared: List<String>): List<KaiosPermission> {
        return declared.mapNotNull { KaiosPermission.fromString(it) }
            .filter { it.requiredTrust != AppTrust.SYSTEM_UNSUPPORTED }
    }

    fun hasAndroidPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    fun missingAndroidPermissions(kaiosPermissions: List<KaiosPermission>): List<String> {
        return kaiosPermissions.mapNotNull { it.androidPermission }
            .distinct()
            .filter { !hasAndroidPermission(it) }
    }

    fun isPermissionGranted(kaiosPerm: KaiosPermission, grantedPerms: String): Boolean {
        return grantedPerms.split(",").contains(kaiosPerm.permissionName)
    }
}
