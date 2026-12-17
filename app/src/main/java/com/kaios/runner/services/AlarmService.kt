package com.kaios.runner.services

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.kaios.runner.runtime.LoopbackServer
import org.json.JSONObject

class AlarmService(private val context: Context) {

    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun setAlarm(id: String, delayMs: Long, dataJson: String? = null) {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra("alarm_id", id)
            if (dataJson != null) putExtra("alarm_data", dataJson)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, id.hashCode(), intent, flags
        )

        val triggerAtMs = System.currentTimeMillis() + delayMs
        alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
    }

    fun clearAlarm(id: String) {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra("alarm_id", id)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, id.hashCode(), intent, flags
        )
        alarmManager.cancel(pendingIntent)
    }

    class AlarmReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val safeContext = context ?: return
            val alarmId = intent?.getStringExtra("alarm_id") ?: return
            val alarmData = intent?.getStringExtra("alarm_data")

            // Deliver system message to the active LoopbackServer (if page is alive)
            val server = LoopbackServer.activeServer
            if (server != null) {
                val data = mutableMapOf<String, Any>("id" to alarmId)
                if (alarmData != null) {
                    runCatching { JSONObject(alarmData) }.getOrNull()?.let { json ->
                        json.keys().forEach { key -> data[key] = json.get(key) }
                    }
                }
                server.sendSystemMessage("alarm", data)
            }

            // Show a notification as fallback
            val notificationService = NotificationService(safeContext)
            notificationService.show("Alarm", "Alarm $alarmId triggered")
        }
    }
}
