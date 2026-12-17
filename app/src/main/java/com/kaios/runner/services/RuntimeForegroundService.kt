package com.kaios.runner.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.kaios.runner.R

/**
 * Foreground service that keeps the KaiOS runtime process alive when the user
 * switches away from the emulator. Without this, Android can (and will) kill
 * the process after a few seconds in the background, destroying the GeckoView
 * session, the loopback server, and any running KaiOS app.
 *
 * The service holds a partial wake lock so the CPU stays active for
 * JavaScript timers, network polling, and alarm delivery.
 */
class RuntimeForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val appName = intent?.getStringExtra(EXTRA_APP_NAME) ?: "KaiOS App"
        val appId = intent?.getLongExtra(EXTRA_APP_ID, -1L) ?: -1L
        val notification = buildNotification(appName, appId)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // API 34+: must specify foreground service type
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed, running without foreground status", e)
        }

        acquireWakeLock()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "KaiOS Runtime",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps KaiOS apps running in the background"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(appName: String, appId: Long): Notification {
        // Tapping the notification returns the user directly to the running app.
        // Reuse the existing player activity instance when possible (which
        // preserves the live runtime); fall back to the launcher otherwise.
        val launchIntent = if (appId >= 0) {
            Intent().apply {
                setClassName(packageName, "com.kaios.runner.ui.player.AppPlayerActivity")
                putExtra("app_id", appId)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }
        } else {
            packageManager.getLaunchIntentForPackage(packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        }
        val pendingLaunch = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Stop action button
        val stopIntent = Intent(this, RuntimeForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_status_wifi) // reuse existing drawable
            .setContentTitle("Kai Runtime")
            .setContentText("$appName is running")
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingLaunch)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                pendingStop
            )
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$TAG::KaiOSRuntime"
        ).apply {
            // Auto-release after 4 hours to avoid battery drain if user forgets
            acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {}
        wakeLock = null
    }

    companion object {
        private const val TAG = "RuntimeFgService"
        private const val CHANNEL_ID = "kaios_runtime_channel"
        private const val NOTIFICATION_ID = 9001
        private const val ACTION_STOP = "com.kaios.runner.STOP_RUNTIME"
        private const val EXTRA_APP_NAME = "app_name"
        private const val EXTRA_APP_ID = "app_id"

        fun start(context: Context, appName: String, appId: Long = -1L) {
            val intent = Intent(context, RuntimeForegroundService::class.java).apply {
                putExtra(EXTRA_APP_NAME, appName)
                putExtra(EXTRA_APP_ID, appId)
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start foreground service", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, RuntimeForegroundService::class.java))
            } catch (_: Exception) {}
        }
    }
}
