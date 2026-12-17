package com.kaios.runner.install

import android.content.Context
import android.util.Log
import com.kaios.runner.data.KaiosPermission
import com.kaios.runner.data.PermissionManager

data class PermissionScanResult(
    val declaredPermissions: List<String>,
    val supportedPermissions: List<KaiosPermission>,
    val unsupportedPermissions: List<String>,
    val requiresSignature: Boolean,
    val trustLevel: String
)

class PermissionScanner(private val context: Context) {
    private val permissionManager = PermissionManager(context)
    private val TAG = "PermissionScanner"

    fun scan(manifest: ParsedManifest, isSigned: Boolean = false): PermissionScanResult {
        val declared = manifest.permissions

        val supported = permissionManager.getSupportedPermissions(declared)

        val kaiosPermNames = KaiosPermission.entries.map { it.permissionName }.toSet()
        val unsupported = declared.filter { it !in kaiosPermNames || 
            KaiosPermission.fromString(it)?.requiredTrust?.name == "SYSTEM_UNSUPPORTED" }

        val trust = permissionManager.classifyTrust(declared, isSigned)
        val requiresSignature = trust.name == "SIGNED_DEVELOPER" ||
                supported.any { it.requiredTrust.name == "SIGNED_DEVELOPER" }

        Log.d(TAG, "Permissions for ${manifest.name}: $declared")
        Log.d(TAG, "Trust level: $trust")

        return PermissionScanResult(
            declaredPermissions = declared,
            supportedPermissions = supported,
            unsupportedPermissions = unsupported,
            requiresSignature = requiresSignature,
            trustLevel = trust.name
        )
    }
}
