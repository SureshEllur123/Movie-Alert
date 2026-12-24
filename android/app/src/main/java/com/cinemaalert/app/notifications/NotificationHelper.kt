package com.cinemaalert.app.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.cinemaalert.app.MainActivity

/**
 * Local Android notifications posted by background checks.
 * These are not FCM/push notifications: they are generated on-device by
 * WorkManager / the foreground service when a change is detected.
 */
class NotificationHelper(private val context: Context) {

    companion object {
        const val CHANNEL_SHOWS = "cinema_shows_channel"
        const val CHANNEL_SEATS = "cinema_seats_channel"
        const val CHANNEL_SYSTEM = "cinema_system_channel"

        fun hasPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val showsChannel = NotificationChannel(
                CHANNEL_SHOWS,
                "New Show Releases",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when newly opened shows become bookable."
                enableVibration(true)
            }
            val seatsChannel = NotificationChannel(
                CHANNEL_SEATS,
                "Seat Availability Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when previously sold-out shows/seats open up."
                enableVibration(true)
            }
            val systemChannel = NotificationChannel(
                CHANNEL_SYSTEM,
                "Background Radar Status",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ongoing status of the background monitoring radar."
            }
            notificationManager.createNotificationChannel(showsChannel)
            notificationManager.createNotificationChannel(seatsChannel)
            notificationManager.createNotificationChannel(systemChannel)
        }
    }

    /**
     * Posts an alert. [dedupeKey] gives a stable notification id so the same
     * event replaces itself instead of stacking duplicates.
     * Returns false when notification permission is missing.
     */
    fun sendAlert(
        channelId: String,
        title: String,
        body: String,
        bookingUrl: String?,
        dedupeKey: String,
        actionLabel: String = "Book now"
    ): Boolean {
        if (!hasPermission(context)) return false
        val intent = if (!bookingUrl.isNullOrEmpty()) {
            Intent(Intent.ACTION_VIEW, Uri.parse(bookingUrl))
        } else {
            Intent(context, MainActivity::class.java)
        }
        val pendingIntent = PendingIntent.getActivity(
            context, dedupeKey.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_view, actionLabel, pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(dedupeKey.hashCode(), notification)
            true
        } catch (e: SecurityException) {
            false
        }
    }

    fun sendShowReleaseAlert(title: String, body: String, bookingUrl: String?, dedupeKey: String) =
        sendAlert(CHANNEL_SHOWS, title, body, bookingUrl, dedupeKey, "View booking")

    fun sendSeatAvailabilityAlert(title: String, body: String, bookingUrl: String?, dedupeKey: String) =
        sendAlert(CHANNEL_SEATS, title, body, bookingUrl, dedupeKey, "Book now")

    fun sendTestNotification(): Boolean = sendAlert(
        CHANNEL_SYSTEM,
        "Cinema Alert test",
        "Notifications are working. Background checks will alert you here when a tracked show changes.",
        null,
        "cinema_alert_test_${System.currentTimeMillis() / 1000}",
        "Open app"
    )
}
