package com.kaios.runner.services

import android.content.Context

/** Persistent KaiOS clock that never changes Android's system clock. */
class EmulatorClock(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun now(): Long = System.currentTimeMillis() + offsetMillis()

    fun offsetMillis(): Long = prefs.getLong(OFFSET_KEY, 0L)

    fun followsDeviceTime(): Boolean = !prefs.contains(OFFSET_KEY)

    fun setTime(epochMillis: Long) {
        prefs.edit().putLong(OFFSET_KEY, epochMillis - System.currentTimeMillis()).apply()
    }

    fun reset() {
        prefs.edit().remove(OFFSET_KEY).apply()
    }

    private companion object {
        const val PREFS_NAME = "kaios_emulator_clock"
        const val OFFSET_KEY = "offset_millis"
    }
}
