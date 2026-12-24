package com.cinemaalert.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.cinemaalert.app.monitoring.MonitoringSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Restores background monitoring after reboot / app update, but only when
 * monitoring is enabled and at least one tracker is active. Continuous
 * foreground mode cannot start from boot on modern Android, so WorkManager
 * covers checks until the user next opens the app.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                MonitoringSync.reconcileFromStoredState(context, fromForeground = false)
                Log.d("BootReceiver", "Background monitoring reconciled after ${intent.action}")
            } catch (e: Exception) {
                Log.e("BootReceiver", "Failed to restore monitoring", e)
            } finally {
                pending.finish()
            }
        }
    }
}
