package com.kaios.runner.runtime

import android.content.Context
import com.kaios.runner.data.AppDatabase
import com.kaios.runner.data.InstalledApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AppLifecycleManager(context: Context) {
    private val db = AppDatabase.getInstance(context)

    /**
     * Scope for the small "last opened" / delete writes below.
     *
     * [SupervisorJob] matters here: without it a single failed DB write cancels the scope
     * for good, and every later write from this instance is silently dropped. It is cancelled
     * from [shutdown] so in-flight work does not outlive the activity that owns it.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var currentAppId: Long? = null
    private var currentRuntime: GeckoViewRuntime? = null

    fun launchApp(app: InstalledApp, runtime: GeckoViewRuntime) {
        currentRuntime?.destroy()
        currentRuntime = runtime

        currentAppId = app.id

        runtime.loadApp(app.installPath, app.launchPath, app.orientation)

        scope.launch {
            db.appDao().updateLastOpened(app.id, System.currentTimeMillis())
        }
    }

    /**
     * Adopts an already-running [runtime] for [app] WITHOUT reloading it.
     * Used when returning to an app whose runtime was kept alive across
     * Home/minimize, so the running session is preserved.
     */
    fun adopt(app: InstalledApp, runtime: GeckoViewRuntime) {
        currentRuntime = runtime
        currentAppId = app.id
        scope.launch {
            db.appDao().updateLastOpened(app.id, System.currentTimeMillis())
        }
    }

    fun reloadCurrent() {
        currentRuntime?.reload()
    }

    fun stopCurrent() {
        currentRuntime?.stopLoading()
    }

    fun destroyRuntime() {
        currentRuntime?.destroy()
        currentRuntime = null
        currentAppId = null
    }

    fun clearAppData(app: InstalledApp) {
        val appDir = java.io.File(app.installPath)
        if (appDir.exists()) {
            appDir.deleteRecursively()
            appDir.mkdirs()
        }
    }

    fun deleteApp(app: InstalledApp) {
        clearAppData(app)
        scope.launch {
            db.appDao().deleteApp(app)
        }
    }

    fun getCurrentAppId(): Long? = currentAppId
    fun getCurrentRuntime(): GeckoViewRuntime? = currentRuntime

    /**
     * Cancels [scope] so the IO coroutines started here cannot outlive the activity that owns
     * this manager. Deliberately does *not* touch the runtime: on Home/minimize the runtime is
     * parked on purpose so audio keeps playing, and the activity decides that separately.
     */
    fun shutdown() {
        currentRuntime = null
        currentAppId = null
        scope.cancel()
    }
}
