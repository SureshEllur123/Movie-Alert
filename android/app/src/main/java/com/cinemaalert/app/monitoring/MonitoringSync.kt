package com.cinemaalert.app.monitoring

import android.content.Context
import android.util.Log
import androidx.work.*
import com.cinemaalert.app.background.CinemaAlertWorker
import com.cinemaalert.app.background.MonitoringForegroundService
import com.cinemaalert.app.data.AppDatabase
import com.cinemaalert.app.data.TrackerEntity
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Single place that reconciles native state with the web UI:
 * persists trackers/settings, then schedules or cancels background work.
 */
object MonitoringSync {

    private const val TAG = "MonitoringSync"

    /**
     * Applies a full state snapshot from the web UI. Existing native-only
     * fields (baseline, lastChecked, counts) are preserved per tracker so a
     * UI edit never resets the baseline or re-notifies old shows.
     * [fromForeground] must be true when called from a visible Activity;
     * Android restricts foreground-service starts from the background.
     */
    suspend fun applyState(
        context: Context,
        trackersJson: JSONArray,
        settings: NativeSettings,
        fromForeground: Boolean
    ) {
        val db = AppDatabase.getInstance(context)
        val existing = db.trackerDao().getAllTrackers().associateBy { it.id }
        val incoming = mutableListOf<TrackerEntity>()
        for (i in 0 until trackersJson.length()) {
            val obj = trackersJson.optJSONObject(i) ?: continue
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
            val old = existing[id]
            incoming.add(
                TrackerEntity(
                    id = id,
                    movieName = obj.optString("movieName"),
                    movieIdentifier = obj.optString("movieIdentifier").takeIf { it.isNotBlank() },
                    posterUrl = obj.optString("posterUrl").takeIf { it.isNotBlank() },
                    directUrl = obj.optString("directUrl").takeIf { it.isNotBlank() },
                    selectedDatesJson = obj.optJSONArray("selectedDates")?.toString() ?: "[]",
                    timeFilterJson = obj.optJSONObject("timeFilter")?.toString() ?: """{"type":"any"}""",
                    language = obj.optString("language", "any"),
                    city = obj.optString("city"),
                    theatresJson = obj.optJSONArray("theatres")?.toString() ?: "[]",
                    theatreChainsJson = obj.optJSONArray("theatreChains")?.toString() ?: "[]",
                    platformsJson = obj.optJSONArray("platforms")?.toString() ?: "[]",
                    alertPreferencesJson = obj.optJSONObject("alertPreferences")?.toString() ?: "{}",
                    monitoringIntervalMinutes = obj.optInt(
                        "monitoringIntervalMinutes", settings.defaultIntervalMinutes
                    ),
                    isActive = obj.optBoolean("isActive", true),
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                    lastCheckedAt = old?.lastCheckedAt ?: obj.optLong("lastCheckedAt", 0L),
                    discoveredShowsCount = old?.discoveredShowsCount
                        ?: obj.optInt("discoveredShowsCount", 0),
                    newSeatsAlertsCount = old?.newSeatsAlertsCount
                        ?: obj.optInt("newSeatsAlertsCount", 0),
                    baselineEstablishedAt = old?.baselineEstablishedAt ?: 0L
                )
            )
        }
        if (incoming.isEmpty()) {
            db.trackerDao().deleteAllTrackers()
        } else {
            db.trackerDao().deleteTrackersNotIn(incoming.map { it.id })
            incoming.forEach { db.trackerDao().insertTracker(it) }
        }
        db.showDao().deleteOrphanShows()
        NativeSettings.save(context, settings)
        reconcileScheduling(context, settings, incoming, fromForeground)
    }

    /** Schedules/cancels work from already-persisted state (boot, app open). */
    suspend fun reconcileFromStoredState(context: Context, fromForeground: Boolean) {
        val db = AppDatabase.getInstance(context)
        val settings = NativeSettings.load(context)
        val trackers = db.trackerDao().getAllTrackers()
        reconcileScheduling(context, settings, trackers, fromForeground)
    }

    private fun reconcileScheduling(
        context: Context,
        settings: NativeSettings,
        trackers: List<TrackerEntity>,
        fromForeground: Boolean
    ) {
        val hasActive = trackers.any { it.isActive }
        if (!settings.globalMonitoringEnabled || !hasActive) {
            CinemaAlertWorker.cancel(context)
            MonitoringForegroundService.stop(context)
            Log.d(TAG, "Monitoring off (enabled=${settings.globalMonitoringEnabled}, active=$hasActive)")
            return
        }
        if (settings.defaultIntervalMinutes == 0) {
            // Continuous mode: foreground service does the frequent checks;
            // WorkManager stays as a 15-minute safety net.
            CinemaAlertWorker.schedule(context, 15)
            if (fromForeground) {
                MonitoringForegroundService.start(context)
            } else {
                Log.d(TAG, "Continuous mode requested from background; WorkManager safety net only")
            }
        } else {
            MonitoringForegroundService.stop(context)
            CinemaAlertWorker.schedule(context, settings.workManagerIntervalMinutes())
        }
    }

    /** Enqueues an immediate one-off check (Check now / tracker created). */
    fun checkNow(context: Context, trackerId: String? = null) {
        val request = OneTimeWorkRequestBuilder<CinemaAlertWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(
                Data.Builder()
                    .apply { if (trackerId != null) putString(CinemaAlertWorker.KEY_TRACKER_ID, trackerId) }
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(CinemaAlertWorker.TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            CinemaAlertWorker.UNIQUE_ONETIME_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    /** Snapshot for the web UI: native shows, notifications, logs, tracker stats. */
    suspend fun nativeSnapshotJson(context: Context): String {
        val db = AppDatabase.getInstance(context)
        val shows = JSONArray()
        for (show in db.showDao().getAllShows()) {
            shows.put(
                JSONObject()
                    .put("id", show.id)
                    .put("trackerId", show.trackerId)
                    .put("movieName", show.movieName)
                    .put("theatreName", show.theatreName)
                    .put("theatreChain", show.theatreChain ?: JSONObject.NULL)
                    .put("city", show.city)
                    .put("date", show.date)
                    .put("time", show.time)
                    .put("time24", show.time24)
                    .put("language", show.language)
                    .put("format", show.format)
                    .put("platform", show.platform)
                    .put("bookingUrl", show.bookingUrl)
                    .put("availability", show.availability)
                    .put("availableSeatsCount", show.availableSeatsCount)
                    .put("totalSeatsCount", show.totalSeatsCount)
                    .put("lastChecked", show.lastChecked)
                    .put("isNewRelease", show.isNewRelease)
            )
        }
        val notifications = JSONArray()
        for (entry in db.notificationLogDao().recent()) {
            notifications.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("trackerId", entry.trackerId)
                    .put("movieName", entry.movieName)
                    .put("theatreName", entry.theatreName)
                    .put("date", entry.date)
                    .put("time", entry.time)
                    .put("platform", entry.platform)
                    .put("eventType", entry.eventType)
                    .put("title", entry.title)
                    .put("message", entry.message)
                    .put("bookingUrl", entry.bookingUrl ?: JSONObject.NULL)
                    .put("createdAt", entry.createdAt)
                    .put("isRead", false)
            )
        }
        val logs = JSONArray()
        for (entry in db.monitoringLogDao().recent()) {
            logs.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("timestamp", entry.timestamp)
                    .put("trackerId", entry.trackerId)
                    .put("platform", entry.platform)
                    .put("status", entry.status)
                    .put("showsFound", entry.showsFound)
                    .put("newSeatsFound", entry.newSeatsFound)
                    .put("message", entry.message)
            )
        }
        val trackerStats = JSONObject()
        for (tracker in db.trackerDao().getAllTrackers()) {
            trackerStats.put(
                tracker.id,
                JSONObject()
                    .put("lastCheckedAt", tracker.lastCheckedAt)
                    .put("discoveredShowsCount", tracker.discoveredShowsCount)
                    .put("newSeatsAlertsCount", tracker.newSeatsAlertsCount)
            )
        }
        return JSONObject()
            .put("shows", shows)
            .put("notifications", notifications)
            .put("logs", logs)
            .put("trackerStats", trackerStats)
            .toString()
    }
}
