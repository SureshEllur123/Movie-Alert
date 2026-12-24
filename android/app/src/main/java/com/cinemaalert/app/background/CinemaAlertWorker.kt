package com.cinemaalert.app.background

import android.content.Context
import android.util.Log
import androidx.work.*
import com.cinemaalert.app.monitoring.NativeMonitoringEngine
import java.util.concurrent.TimeUnit

/**
 * Periodic background checks via WorkManager. Android enforces a 15-minute
 * minimum interval; the actual fetch/diff/notify work lives in
 * [NativeMonitoringEngine], shared with the foreground service.
 */
class CinemaAlertWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    companion object {
        const val TAG = "CinemaAlertWorker"
        const val UNIQUE_WORK_NAME = "cinema_alert_periodic_work"
        const val UNIQUE_ONETIME_NAME = "cinema_alert_onetime_work"
        const val KEY_TRACKER_ID = "tracker_id"

        fun schedule(context: Context, intervalMinutes: Long = 15) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val periodicRequest = PeriodicWorkRequestBuilder<CinemaAlertWorker>(
                intervalMinutes.coerceAtLeast(15), TimeUnit.MINUTES,
                5, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                periodicRequest
            )
            Log.d(TAG, "Scheduled periodic checks every ${intervalMinutes.coerceAtLeast(15)} minutes")
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_ONETIME_NAME)
            Log.d(TAG, "Cancelled background monitoring")
        }
    }

    override suspend fun doWork(): Result {
        val trackerId = inputData.getString(KEY_TRACKER_ID)
        Log.d(TAG, "Running cinema check (tracker=${trackerId ?: "all"})")
        val outcome = NativeMonitoringEngine(applicationContext).runCycle(trackerId)
        Log.d(
            TAG,
            "Checked ${outcome.trackersChecked} trackers, sent ${outcome.notificationsSent} notifications"
        )
        return if (outcome.retryableFailure && runAttemptCount < 3) Result.retry() else Result.success()
    }
}
