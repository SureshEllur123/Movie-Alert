package com.cinemaalert.app.monitoring

import android.content.Context
import android.util.Log
import com.cinemaalert.app.data.*
import com.cinemaalert.app.notifications.NotificationHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

data class CheckOutcome(
    val trackersChecked: Int,
    val notificationsSent: Int,
    val retryableFailure: Boolean
)

/**
 * Shared monitoring engine used by WorkManager and the foreground service.
 *
 * First successful check for a tracker stores a silent baseline (existing
 * shows/seats/page signal) and sends no notifications, so creating a tracker
 * for an already-on-sale movie does not spam. Later checks notify only on
 * genuinely new shows/dates, sold-out -> bookable transitions, newly
 * available seats, or new showtime tokens on a direct booking page.
 * Every notification is deduped through the notification_log table.
 */
class NativeMonitoringEngine(private val context: Context) {

    companion object {
        private const val TAG = "NativeMonitoring"
    }

    private val db = AppDatabase.getInstance(context)
    private val notifier = NotificationHelper(context)

    suspend fun runCycle(onlyTrackerId: String? = null): CheckOutcome {
        val settings = NativeSettings.load(context)
        if (!settings.globalMonitoringEnabled) {
            return CheckOutcome(0, 0, retryableFailure = false)
        }
        val trackers = db.trackerDao().getActiveTrackers()
            .filter { onlyTrackerId == null || it.id == onlyTrackerId }
        var sent = 0
        var retryable = false
        for (tracker in trackers) {
            try {
                sent += checkTracker(tracker, settings)
            } catch (e: ProviderException) {
                Log.w(TAG, "Tracker ${tracker.id} failed: ${e.message}")
                log(tracker.id, "All", "error", 0, 0, e.message ?: "Provider error")
                if (e.retryable) retryable = true
            } catch (e: Exception) {
                Log.e(TAG, "Tracker ${tracker.id} crashed", e)
                log(tracker.id, "All", "error", 0, 0, "Check failed: ${e.message}")
            }
        }
        db.monitoringLogDao().prune()
        return CheckOutcome(trackers.size, sent, retryable)
    }

    private suspend fun checkTracker(tracker: TrackerEntity, settings: NativeSettings): Int {
        val platforms = jsonStringList(tracker.platformsJson)
            .ifEmpty { listOf("BookMyShow", "District") }
        val prefs = JSONObject(tracker.alertPreferencesJson.ifBlank { "{}" })
        val baseline = tracker.baselineEstablishedAt == 0L
        val existingShows = db.showDao().getShowsForTracker(tracker.id)
        val existingByKey = existingShows.associateBy { it.showKey }
        val existingDates = existingShows.map { it.date }.toSet()

        var notifications = 0
        var newShowCount = 0
        var newSeatCount = 0
        var anySuccess = false
        val errors = mutableListOf<String>()

        for (platform in platforms) {
            val urls = ProviderClient.urlsFor(platform, tracker.movieName, tracker.city, tracker.directUrl)
            var result: FetchResult? = null
            var lastError: ProviderException? = null
            for (url in urls) {
                try {
                    result = ProviderClient.fetchAndParse(url, platform, tracker.movieName)
                    break
                } catch (e: ProviderException) {
                    lastError = e
                }
            }
            if (result == null) {
                errors.add("$platform: ${lastError?.message ?: "unreachable"}")
                if (lastError?.retryable == true) throw lastError
                continue
            }
            anySuccess = true
            val filtered = result.shows.filter { matchesTracker(it, tracker) }

            if (filtered.isNotEmpty()) {
                for (show in filtered) {
                    val key = show.showKey()
                    val previous = existingByKey[key]
                    val entity = show.toEntity(tracker)
                    db.showDao().upsertShows(listOf(entity))

                    if (!baseline && previous == null) {
                        newShowCount++
                        val isNewDate = show.date !in existingDates
                        val wants = prefs.optBoolean("newShowReleased", true) ||
                            (isNewDate && prefs.optBoolean("newDatesAvailable", true))
                        if (wants && settings.systemNotificationsEnabled) {
                            val title = if (isNewDate) "NEW BOOKING DATE OPENED" else "NEW SHOW DISCOVERED"
                            if (notifyOnce(
                                    dedupeKey = "show:${tracker.id}:$key",
                                    tracker = tracker, show = show, eventType = "new_show",
                                    title = title,
                                    message = "${show.movieName} · ${show.language} ${show.format}\n" +
                                        "${show.theatreName}\n${show.date} · ${show.time} on $platform",
                                    channel = NotificationHelper.CHANNEL_SHOWS
                                )
                            ) notifications++
                        }
                    } else if (!baseline && previous != null &&
                        previous.availability == "SoldOut" &&
                        show.availability in listOf("Available", "FillingFast", "AlmostFull") &&
                        prefs.optBoolean("seatsBecomeBookable", true) &&
                        settings.systemNotificationsEnabled
                    ) {
                        newSeatCount++
                        if (notifyOnce(
                                dedupeKey = "reopen:${tracker.id}:$key:${show.availability}",
                                tracker = tracker, show = show, eventType = "seats_released",
                                title = "SEATS JUST OPENED",
                                message = "${show.movieName} · ${show.format}\n${show.theatreName}\n" +
                                    "${show.date} · ${show.time} is bookable again on $platform",
                                channel = NotificationHelper.CHANNEL_SEATS
                            )
                        ) notifications++
                    }

                    // Seat-level diff, only when the provider actually exposed seats.
                    if (show.seats.isNotEmpty()) {
                        val previousSeats = db.seatDao().getSeats(entity.id)
                            .associateBy { it.seatId }
                        val newlyAvailable = if (baseline || previousSeats.isEmpty()) {
                            emptyList()
                        } else {
                            show.seats.filter { seat ->
                                seat.status == "Available" &&
                                    previousSeats[seat.seatId]?.status in
                                    listOf("Booked", "Unavailable", "TemporarilyBlocked")
                            }
                        }
                        db.seatDao().upsertSeats(show.seats.map {
                            SeatSnapshotEntity(
                                entity.id, it.seatId, it.status, it.priceTier, it.price,
                                System.currentTimeMillis()
                            )
                        })
                        if (newlyAvailable.isNotEmpty() &&
                            prefs.optBoolean("seatsBecomeBookable", true) &&
                            settings.systemNotificationsEnabled
                        ) {
                            newSeatCount += newlyAvailable.size
                            val labels = newlyAvailable.joinToString(", ") { it.seatId }
                            if (notifyOnce(
                                    dedupeKey = "seats:${tracker.id}:$key:$labels",
                                    tracker = tracker, show = show, eventType = "seats_released",
                                    title = "SEATS JUST OPENED",
                                    message = "${show.movieName}\n${show.theatreName}\n" +
                                        "${show.date} · ${show.time}\nSeats: $labels",
                                    channel = NotificationHelper.CHANNEL_SEATS
                                )
                            ) notifications++
                        }
                    }
                }
            } else if (result.shows.isEmpty()) {
                // No structured shows at all: fall back to page-signal diffing.
                // (If shows existed but filters excluded them, stay silent.)
                notifications += checkPageSignal(tracker, result, baseline, prefs, settings)
            }
        }

        if (!anySuccess) {
            throw ProviderException(errors.joinToString(" | ").ifBlank { "No provider could be checked" })
        }
        db.trackerDao().recordCheck(
            tracker.id, System.currentTimeMillis(),
            if (baseline) 0 else newShowCount,
            if (baseline) 0 else newSeatCount
        )
        log(
            tracker.id, "All", if (errors.isEmpty()) "success" else "warning",
            existingShows.size + newShowCount, newSeatCount,
            buildString {
                append(if (baseline) "Baseline stored silently. " else "Check complete. ")
                append("$newShowCount new shows, $newSeatCount seat alerts.")
                if (errors.isNotEmpty()) append(" Errors: ${errors.joinToString(" | ")}")
            }
        )
        return notifications
    }

    private suspend fun checkPageSignal(
        tracker: TrackerEntity,
        result: FetchResult,
        baseline: Boolean,
        prefs: JSONObject,
        settings: NativeSettings
    ): Int {
        val signal = result.signal
        val snapshotId = sha256("${tracker.id}|${result.platform}|${result.url}")
        val previous = db.pageSnapshotDao().get(snapshotId)
        db.pageSnapshotDao().upsert(
            PageSnapshotEntity(
                id = snapshotId,
                trackerId = tracker.id,
                platform = result.platform,
                url = result.url,
                signalHash = signal.signalHash,
                showtimeTokensJson = JSONArray(signal.showtimeTokens).toString(),
                availabilitySignal = signal.availabilitySignal,
                updatedAt = System.currentTimeMillis()
            )
        )
        if (baseline || previous == null || !settings.systemNotificationsEnabled) return 0

        val previousTokens = jsonStringList(previous.showtimeTokensJson).toSet()
        val newTokens = signal.showtimeTokens.filter { it !in previousTokens }
        val becameBookable = previous.availabilitySignal != "bookable" &&
            signal.availabilitySignal == "bookable" && signal.mentionsMovie

        var sent = 0
        if (newTokens.isNotEmpty() && prefs.optBoolean("newShowReleased", true)) {
            val dedupe = "page:${tracker.id}:${result.platform}:${newTokens.joinToString(",")}"
            if (notifyPageOnce(
                    dedupe, tracker, result,
                    "NEW SHOWTIMES FOUND",
                    "${tracker.movieName} has new showtime(s) ${newTokens.joinToString(", ")} " +
                        "on ${result.platform}. Tap to check booking."
                )
            ) sent++
        } else if (becameBookable && prefs.optBoolean("seatsBecomeBookable", true)) {
            val dedupe = "page-bookable:${tracker.id}:${result.platform}:${signal.signalHash}"
            if (notifyPageOnce(
                    dedupe, tracker, result,
                    "BOOKING LOOKS OPEN",
                    "${tracker.movieName} now looks bookable on ${result.platform}. Tap to check seats."
                )
            ) sent++
        }
        return sent
    }

    private suspend fun notifyOnce(
        dedupeKey: String,
        tracker: TrackerEntity,
        show: ParsedShow,
        eventType: String,
        title: String,
        message: String,
        channel: String
    ): Boolean {
        val inserted = db.notificationLogDao().insertIgnore(
            NotificationLogEntity(
                id = dedupeKey, trackerId = tracker.id, movieName = show.movieName,
                theatreName = show.theatreName, date = show.date, time = show.time,
                platform = show.platform, eventType = eventType, title = title,
                message = message, bookingUrl = show.bookingUrl,
                createdAt = System.currentTimeMillis()
            )
        )
        if (inserted == -1L) return false
        return notifier.sendAlert(channel, title, message, show.bookingUrl, dedupeKey)
    }

    private suspend fun notifyPageOnce(
        dedupeKey: String,
        tracker: TrackerEntity,
        result: FetchResult,
        title: String,
        message: String
    ): Boolean {
        val inserted = db.notificationLogDao().insertIgnore(
            NotificationLogEntity(
                id = dedupeKey, trackerId = tracker.id, movieName = tracker.movieName,
                theatreName = "See booking page",
                date = tracker.selectedDatesJson.let { jsonStringList(it).firstOrNull() ?: "" },
                time = result.signal.showtimeTokens.firstOrNull() ?: "",
                platform = result.platform, eventType = "new_show", title = title,
                message = message, bookingUrl = result.url,
                createdAt = System.currentTimeMillis()
            )
        )
        if (inserted == -1L) return false
        return notifier.sendAlert(
            NotificationHelper.CHANNEL_SHOWS, title, message, result.url, dedupeKey, "View booking"
        )
    }

    private fun matchesTracker(show: ParsedShow, tracker: TrackerEntity): Boolean {
        val dates = jsonStringList(tracker.selectedDatesJson)
        if (dates.isNotEmpty() && show.date !in dates) return false
        if (tracker.language.isNotBlank() && tracker.language != "any" &&
            show.language != "Original" &&
            !show.language.contains(tracker.language, ignoreCase = true)
        ) return false
        val theatres = jsonStringList(tracker.theatresJson)
        val chains = jsonStringList(tracker.theatreChainsJson)
        val wanted = theatres + chains
        if (wanted.isNotEmpty() && show.theatreName != "See booking page") {
            val theatre = show.theatreName.lowercase()
            if (wanted.none { theatre.contains(it.lowercase()) || it.lowercase().contains(theatre) }) {
                return false
            }
        }
        // Movie title guard: at least one significant token must overlap,
        // unless the user gave a direct URL (then the page is authoritative).
        if (tracker.directUrl.isNullOrBlank()) {
            val wantedTokens = tracker.movieName.lowercase()
                .split(Regex("[^a-z0-9]+")).filter { it.length > 2 }.toSet()
            val showTokens = show.movieName.lowercase()
                .split(Regex("[^a-z0-9]+")).filter { it.length > 2 }.toSet()
            if (wantedTokens.isNotEmpty() && wantedTokens.intersect(showTokens).isEmpty()) return false
        }
        return matchesTimeFilter(show.time24, tracker.timeFilterJson)
    }

    private fun matchesTimeFilter(time24: String, timeFilterJson: String): Boolean {
        val filter = runCatching { JSONObject(timeFilterJson) }.getOrNull() ?: return true
        val hour = time24.substringBefore(":").toIntOrNull() ?: return true
        return when (filter.optString("type", "any")) {
            "morning" -> hour in 5..11
            "afternoon" -> hour in 12..16
            "evening" -> hour in 17..20
            "night" -> hour >= 21 || hour < 5
            "custom" -> {
                val start = filter.optString("customStart")
                val end = filter.optString("customEnd")
                if (start.isBlank() || end.isBlank()) true
                else if (start <= end) time24 in start..end
                else time24 >= start || time24 <= end
            }
            else -> true
        }
    }

    private suspend fun log(
        trackerId: String, platform: String, status: String,
        showsFound: Int, newSeats: Int, message: String
    ) {
        db.monitoringLogDao().insert(
            MonitoringLogEntity(
                id = "log_${System.currentTimeMillis()}_${(0..99999).random()}",
                timestamp = System.currentTimeMillis(), trackerId = trackerId,
                platform = platform, status = status, showsFound = showsFound,
                newSeatsFound = newSeats, message = message
            )
        )
    }

    private fun ParsedShow.toEntity(tracker: TrackerEntity): ShowEntity {
        val key = showKey()
        return ShowEntity(
            id = "${tracker.id}_${sha256(key).take(24)}",
            trackerId = tracker.id,
            showKey = key,
            movieName = movieName,
            theatreName = theatreName,
            city = tracker.city,
            date = date,
            time = time,
            time24 = time24,
            language = language,
            format = format,
            platform = platform,
            bookingUrl = bookingUrl,
            availability = availability,
            availableSeatsCount = availableSeatsCount,
            totalSeatsCount = totalSeatsCount,
            lastChecked = System.currentTimeMillis(),
            isNewRelease = false
        )
    }

    private fun jsonStringList(json: String): List<String> = try {
        val array = JSONArray(json)
        (0 until array.length()).mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
    } catch (e: Exception) {
        emptyList()
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
