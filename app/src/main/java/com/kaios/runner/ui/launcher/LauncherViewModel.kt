package com.kaios.runner.ui.launcher

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kaios.runner.KaiosRunnerApp
import com.kaios.runner.data.InstalledApp
import com.kaios.runner.install.PackageImporter
import com.kaios.runner.install.PermissionScanner
import com.kaios.runner.compatibility.CompatibilityProfiles
import com.kaios.runner.compatibility.LegacyViewportDetector
import com.kaios.runner.compatibility.UserAgentMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job

class LauncherViewModel : ViewModel() {
    private var observeJob: Job? = null
    private val _apps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val apps: StateFlow<List<InstalledApp>> = _apps

    fun init(context: Context) {
        if (observeJob != null) return
        val db = (context.applicationContext as KaiosRunnerApp).database
        observeJob = viewModelScope.launch {
            db.appDao().getAllApps().collect { list ->
                _apps.value = list
            }
        }
    }

    fun importZip(context: Context, uri: Uri) {
        val importer = PackageImporter(context)
        val scanner = PermissionScanner(context)
        val db = (context.applicationContext as KaiosRunnerApp).database

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { importer.importFromZip(uri) }
            if (result.success && result.manifest != null) {
                val scan = scanner.scan(result.manifest)
                // Work out the fixed screen this package was authored against, so
                // landscape games are not squeezed into a portrait facade.
                val viewport = withContext(Dispatchers.IO) {
                    LegacyViewportDetector.resolve(
                        java.io.File(result.installPath ?: ""),
                        result.manifest.orientation,
                        result.manifest.rawJson,
                        result.manifest.permissions
                    )
                }
                val declaredAgent = UserAgentMode.fromManifest(result.manifest.rawJson)
                val app = InstalledApp(
                    name = result.manifest.name,
                    version = result.manifest.version,
                    iconPath = PackageImporter.resolveIconPath(
                        result.installPath ?: "",
                        result.manifest.icons
                    ),
                    launchPath = result.manifest.launchPath,
                    origin = result.manifest.origin,
                    orientation = result.manifest.orientation,
                    declaredPermissions = result.manifest.permissions.joinToString(","),
                    grantedPermissions = scan.supportedPermissions.joinToString(",") { it.permissionName },
                    installPath = result.installPath ?: "",
                    manifestType = result.manifest.type,
                    trustLevel = scan.trustLevel,
                    profile = CompatibilityProfiles.fromManifestType(result.manifest.type).id,
                    viewportWidth = viewport?.width,
                    viewportHeight = viewport?.height,
                    viewportSource = viewport?.source,
                    userAgentMode = declaredAgent?.first?.id,
                    userAgent = declaredAgent?.second,
                )
                withContext(Dispatchers.IO) { db.appDao().insertApp(app) }
                Toast.makeText(context, "Installed: ${result.manifest.name}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Error: ${result.error}", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun deleteApp(context: Context, app: InstalledApp) {
        val db = (context.applicationContext as KaiosRunnerApp).database
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val appDir = java.io.File(app.installPath)
                if (appDir.exists()) {
                    appDir.deleteRecursively()
                }
                db.appDao().deleteApp(app)
            }
            Toast.makeText(context, "Uninstalled ${app.name}", Toast.LENGTH_SHORT).show()
        }
    }

    fun clearAppData(context: Context, app: InstalledApp) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val appDir = java.io.File(app.installPath)
                if (appDir.exists()) {
                    val cameraDir = java.io.File(appDir, "camera")
                    if (cameraDir.exists()) cameraDir.deleteRecursively()
                }
            }
            Toast.makeText(context, "Cleared data for ${app.name}", Toast.LENGTH_SHORT).show()
        }
    }

    /** Per-app User-Agent override, set from the launcher. */
    fun updateUserAgentMode(context: Context, app: InstalledApp, mode: UserAgentMode) {
        val db = (context.applicationContext as KaiosRunnerApp).database
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                db.appDao().updateApp(app.copy(userAgentMode = mode.id, userAgent = null))
            }
            Toast.makeText(context, "${'$'}{app.name}: ${'$'}{mode.label}", Toast.LENGTH_SHORT).show()
        }
    }

    fun updateAppProfile(context: Context, app: InstalledApp, newProfileId: String) {
        val db = (context.applicationContext as KaiosRunnerApp).database
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val updated = app.copy(profile = newProfileId)
                db.appDao().updateApp(updated)
            }
            Toast.makeText(context, "Updated profile for ${app.name}", Toast.LENGTH_SHORT).show()
        }
    }
}
