package com.cinemaalert.app.monitoring

import android.content.Context
import org.json.JSONObject

data class NativeSettings(
    val globalMonitoringEnabled: Boolean = true,
    /** 15/30/60 periodic, 0 = continuous foreground service. */
    val defaultIntervalMinutes: Int = 15,
    val systemNotificationsEnabled: Boolean = true,
    val soundEnabled: Boolean = true
) {
    companion object {
        private const val PREFS = "cinema_alert_native_settings"

        fun load(context: Context): NativeSettings {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return NativeSettings(
                globalMonitoringEnabled = prefs.getBoolean("globalMonitoringEnabled", true),
                defaultIntervalMinutes = prefs.getInt("defaultIntervalMinutes", 15),
                systemNotificationsEnabled = prefs.getBoolean("systemNotificationsEnabled", true),
                soundEnabled = prefs.getBoolean("soundEnabled", true)
            )
        }

        fun save(context: Context, settings: NativeSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("globalMonitoringEnabled", settings.globalMonitoringEnabled)
                .putInt("defaultIntervalMinutes", settings.defaultIntervalMinutes)
                .putBoolean("systemNotificationsEnabled", settings.systemNotificationsEnabled)
                .putBoolean("soundEnabled", settings.soundEnabled)
                .apply()
        }

        fun fromJson(json: JSONObject?): NativeSettings {
            if (json == null) return NativeSettings()
            return NativeSettings(
                globalMonitoringEnabled = json.optBoolean("globalMonitoringEnabled", true),
                defaultIntervalMinutes = json.optInt("defaultIntervalMinutes", 15),
                systemNotificationsEnabled = json.optBoolean("systemNotificationsEnabled", true),
                soundEnabled = json.optBoolean("soundEnabled", true)
            )
        }
    }

    /** WorkManager cannot run more often than every 15 minutes. */
    fun workManagerIntervalMinutes(): Long =
        if (defaultIntervalMinutes <= 0) 15L else defaultIntervalMinutes.toLong().coerceAtLeast(15L)
}
