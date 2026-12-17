package com.kaios.runner

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.kaios.runner.data.AppDatabase
import com.kaios.runner.install.BuiltinAppSeeder
import com.kaios.runner.runtime.GeckoViewRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

class KaiosRunnerApp : Application() {
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
    val geckoRuntime: GeckoRuntime by lazy {
        val settings = GeckoRuntimeSettings.Builder()
            .remoteDebuggingEnabled(false)
            .consoleOutput(true)
            // Performance tuning: the emulated KaiOS apps are tiny local web
            // apps that do not benefit from Gecko's heavier desktop-oriented
            // features. Turning these off keeps the runtime lean so apps open
            // faster and use less memory, without changing how pages look.
            .javaScriptEnabled(true)
            .webManifest(false)
            .aboutConfigEnabled(false)
            .forceUserScalableEnabled(false)
            .build()
        GeckoRuntime.create(this, settings)
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        // Android creates this Application in every GeckoView child process
        // (for example :tab0 and :gpu), not just in the app's main process.
        // Those services initialize GeckoThread themselves. Starting our shared
        // runtime there as well races that initialization and crashes with
        // "GeckoThread already launched" / "Failed to initialize GeckoRuntime".
        if (!isMainProcess()) {
            Log.d(TAG, "Skipping main-process initialization in ${currentProcessName()}")
            return
        }

        // Seed built-in apps on first launch: the glyph utilities (Calendar,
        // Notes, Alarm, Calculator) and the packaged apps (Opera Browser, Kai
        // YouTube). BuiltinAppSeeder is idempotent — safe to call every startup.
        appScope.launch {
            BuiltinAppSeeder.seed(applicationContext, database)
        }
        // Warm up the GeckoRuntime in the background right after launch. The
        // runtime is otherwise created lazily on the first app open, which added
        // several seconds to that first launch (Gecko lib load + chrome startup).
        // Pre-warming here moves that cost off the critical path so tapping an
        // app opens noticeably faster.
        warmUpRuntime()
    }

    private fun warmUpRuntime() {
        Handler(Looper.getMainLooper()).post {
            // Touching the lazy val triggers GeckoRuntime.create() and the
            // one-time native library load ahead of the first app launch.
            geckoRuntime
        }
    }

    private fun isMainProcess(): Boolean = currentProcessName() == packageName

    private fun currentProcessName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return getProcessName()
        }
        val activityManager = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
        return activityManager?.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }
            ?.processName
    }

    /**
     * Application-scoped holder for the currently running KaiOS app runtime.
     *
     * The runtime lives here (not on the Activity) so that pressing Home or
     * switching apps (which may destroy [ui.player.AppPlayerActivity]) does NOT
     * tear down the GeckoSession / loopback server. The runtime is only
     * destroyed when the user explicitly exits the app.
     */
    @Volatile
    var activeRuntime: GeckoViewRuntime? = null

    /** Id of the app whose [activeRuntime] is currently held, or -1 if none. */
    @Volatile
    var activeAppId: Long = -1L

    /** Tears down and clears the persistent runtime. Safe to call repeatedly. */
    fun clearActiveRuntime() {
        activeRuntime?.destroy()
        activeRuntime = null
        activeAppId = -1L
    }

    private companion object {
        const val TAG = "KaiosRunnerApp"
    }
}
