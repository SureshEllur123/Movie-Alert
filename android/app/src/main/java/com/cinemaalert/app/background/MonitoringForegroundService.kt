package com.cinemaalert.app.background

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.cinemaalert.app.MainActivity
import com.cinemaalert.app.monitoring.NativeMonitoringEngine
import com.cinemaalert.app.monitoring.NativeSettings
import com.cinemaalert.app.notifications.NotificationHelper
import kotlinx.coroutines.*

/**
 * Continuous monitoring mode: an ongoing notification plus a real check
 * every ~60 seconds through the shared [NativeMonitoringEngine].
 * WorkManager remains scheduled as a safety net if this service is killed.
 */
class MonitoringForegroundService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var isRunning = false

    companion object {
        const val NOTIFICATION_ID = 9001
        const val ACTION_START = "ACTION_START_FOREGROUND_MONITORING"
        const val ACTION_STOP = "ACTION_STOP_FOREGROUND_MONITORING"
        private const val CHECK_INTERVAL_MS = 60_000L

        fun start(context: Context) {
            val intent = Intent(context, MonitoringForegroundService::class.java).apply {
                action = ACTION_START
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                // Foreground-service start restrictions (background start on
                // Android 12+). WorkManager safety net still covers checks.
                Log.w("ForegroundService", "Could not start foreground service: ${e.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MonitoringForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w("ForegroundService", "Could not stop foreground service: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundMonitoring()
            return START_NOT_STICKY
        }
        val notification = createOngoingNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        startContinuousCheckLoop()
        return START_STICKY
    }

    private fun startContinuousCheckLoop() {
        if (isRunning) return
        isRunning = true
        serviceScope.launch {
            val engine = NativeMonitoringEngine(applicationContext)
            while (isActive && isRunning) {
                try {
                    val settings = NativeSettings.load(applicationContext)
                    if (!settings.globalMonitoringEnabled || settings.defaultIntervalMinutes != 0) {
                        Log.d("ForegroundService", "Continuous mode no longer selected; stopping")
                        withContext(Dispatchers.Main) { stopForegroundMonitoring() }
                        break
                    }
                    val outcome = engine.runCycle()
                    Log.d(
                        "ForegroundService",
                        "Cycle done: ${outcome.trackersChecked} trackers, " +
                            "${outcome.notificationsSent} notifications"
                    )
                } catch (e: CancellationException) {
                    break
                } catch (e: Exception) {
                    Log.e("ForegroundService", "Cycle error: ${e.message}", e)
                }
                delay(CHECK_INTERVAL_MS)
            }
        }
    }

    private fun stopForegroundMonitoring() {
        isRunning = false
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createOngoingNotification(): Notification {
        NotificationHelper(applicationContext) // ensure channels exist
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, NotificationHelper.CHANNEL_SYSTEM)
            .setContentTitle("Cinema Radar Active")
            .setContentText("Checking BookMyShow & District about every minute. Tap to open.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        super.onDestroy()
    }
}
