package com.cinemaalert.app.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "trackers")
data class TrackerEntity(
    @PrimaryKey val id: String,
    val movieName: String,
    val movieIdentifier: String? = null,
    val posterUrl: String? = null,
    val directUrl: String? = null,
    val selectedDatesJson: String,
    val timeFilterJson: String,
    val language: String,
    val city: String,
    val theatresJson: String,
    @ColumnInfo(defaultValue = "'[]'") val theatreChainsJson: String = "[]",
    val platformsJson: String,
    val alertPreferencesJson: String,
    val monitoringIntervalMinutes: Int,
    val isActive: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val lastCheckedAt: Long = 0L,
    val discoveredShowsCount: Int = 0,
    val newSeatsAlertsCount: Int = 0,
    /** 0 until the first successful check has stored a silent baseline. */
    @ColumnInfo(defaultValue = "0") val baselineEstablishedAt: Long = 0L
)

@Entity(tableName = "shows", indices = [Index(value = ["trackerId", "showKey"], unique = true)])
data class ShowEntity(
    @PrimaryKey val id: String,
    val trackerId: String,
    @ColumnInfo(defaultValue = "''") val showKey: String = "",
    val movieName: String,
    val theatreName: String,
    val theatreChain: String? = null,
    @ColumnInfo(defaultValue = "''") val city: String = "",
    val date: String,
    val time: String,
    val time24: String,
    val language: String = "",
    val format: String = "Standard",
    val platform: String,
    val bookingUrl: String,
    val availability: String,
    val availableSeatsCount: Int = 0,
    val totalSeatsCount: Int = 0,
    val lastChecked: Long,
    @ColumnInfo(defaultValue = "0") val isNewRelease: Boolean = false
)

@Entity(tableName = "seat_snapshots", primaryKeys = ["showId", "seatId"])
data class SeatSnapshotEntity(
    val showId: String,
    val seatId: String,
    val status: String,
    val priceTier: String? = null,
    val price: Int? = null,
    val updatedAt: Long
)

/** Last-seen signal for a booking page that could not be parsed into structured shows. */
@Entity(tableName = "page_snapshots")
data class PageSnapshotEntity(
    @PrimaryKey val id: String,
    val trackerId: String,
    val platform: String,
    val url: String,
    val signalHash: String,
    val showtimeTokensJson: String,
    /** bookable | sold_out | unknown */
    val availabilitySignal: String,
    val updatedAt: Long
)

/** Doubles as the notification dedupe table: insert-or-ignore on the dedupe key. */
@Entity(tableName = "notification_log")
data class NotificationLogEntity(
    @PrimaryKey val id: String,
    val trackerId: String,
    val movieName: String,
    val theatreName: String,
    val date: String,
    val time: String,
    val platform: String,
    val eventType: String,
    val title: String,
    val message: String,
    val bookingUrl: String? = null,
    val createdAt: Long
)

@Entity(tableName = "monitoring_log")
data class MonitoringLogEntity(
    @PrimaryKey val id: String,
    val timestamp: Long,
    val trackerId: String,
    val platform: String,
    val status: String,
    val showsFound: Int,
    val newSeatsFound: Int,
    val message: String
)

@Dao
interface TrackerDao {
    @Query("SELECT * FROM trackers WHERE isActive = 1")
    suspend fun getActiveTrackers(): List<TrackerEntity>

    @Query("SELECT * FROM trackers")
    suspend fun getAllTrackers(): List<TrackerEntity>

    @Query("SELECT * FROM trackers WHERE id = :id")
    suspend fun getTrackerById(id: String): TrackerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTracker(tracker: TrackerEntity)

    @Query("DELETE FROM trackers WHERE id NOT IN (:ids)")
    suspend fun deleteTrackersNotIn(ids: List<String>)

    @Query("DELETE FROM trackers")
    suspend fun deleteAllTrackers()

    @Query("UPDATE trackers SET lastCheckedAt = :timestamp WHERE id = :id")
    suspend fun updateLastChecked(id: String, timestamp: Long)

    @Query(
        "UPDATE trackers SET lastCheckedAt = :timestamp, baselineEstablishedAt = " +
            "CASE WHEN baselineEstablishedAt = 0 THEN :timestamp ELSE baselineEstablishedAt END, " +
            "discoveredShowsCount = discoveredShowsCount + :newShows, " +
            "newSeatsAlertsCount = newSeatsAlertsCount + :newSeats WHERE id = :id"
    )
    suspend fun recordCheck(id: String, timestamp: Long, newShows: Int, newSeats: Int)

    @Delete
    suspend fun deleteTracker(tracker: TrackerEntity)
}

@Dao
interface ShowDao {
    @Query("SELECT * FROM shows WHERE trackerId = :trackerId")
    suspend fun getShowsForTracker(trackerId: String): List<ShowEntity>

    @Query("SELECT * FROM shows ORDER BY date, time24")
    suspend fun getAllShows(): List<ShowEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertShows(shows: List<ShowEntity>)

    @Query("DELETE FROM shows WHERE trackerId NOT IN (SELECT id FROM trackers)")
    suspend fun deleteOrphanShows()
}

@Dao
interface SeatDao {
    @Query("SELECT * FROM seat_snapshots WHERE showId = :showId")
    suspend fun getSeats(showId: String): List<SeatSnapshotEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSeats(seats: List<SeatSnapshotEntity>)
}

@Dao
interface PageSnapshotDao {
    @Query("SELECT * FROM page_snapshots WHERE id = :id")
    suspend fun get(id: String): PageSnapshotEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(snapshot: PageSnapshotEntity)
}

@Dao
interface NotificationLogDao {
    /** Returns -1 when the dedupe key already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entry: NotificationLogEntity): Long

    @Query("SELECT * FROM notification_log ORDER BY createdAt DESC LIMIT 100")
    suspend fun recent(): List<NotificationLogEntity>
}

@Dao
interface MonitoringLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: MonitoringLogEntity)

    @Query("SELECT * FROM monitoring_log ORDER BY timestamp DESC LIMIT 100")
    suspend fun recent(): List<MonitoringLogEntity>

    @Query(
        "DELETE FROM monitoring_log WHERE id NOT IN " +
            "(SELECT id FROM monitoring_log ORDER BY timestamp DESC LIMIT 200)"
    )
    suspend fun prune()
}

@Database(
    entities = [
        TrackerEntity::class, ShowEntity::class, SeatSnapshotEntity::class,
        PageSnapshotEntity::class, NotificationLogEntity::class, MonitoringLogEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun trackerDao(): TrackerDao
    abstract fun showDao(): ShowDao
    abstract fun seatDao(): SeatDao
    abstract fun pageSnapshotDao(): PageSnapshotDao
    abstract fun notificationLogDao(): NotificationLogDao
    abstract fun monitoringLogDao(): MonitoringLogDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * v1 -> v2 adds bridge/monitoring columns and tables without dropping
         * trackers or shows, so existing user data survives the upgrade.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE trackers ADD COLUMN movieIdentifier TEXT")
                db.execSQL("ALTER TABLE trackers ADD COLUMN posterUrl TEXT")
                db.execSQL("ALTER TABLE trackers ADD COLUMN directUrl TEXT")
                db.execSQL("ALTER TABLE trackers ADD COLUMN theatreChainsJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE trackers ADD COLUMN baselineEstablishedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE shows ADD COLUMN showKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE shows ADD COLUMN theatreChain TEXT")
                db.execSQL("ALTER TABLE shows ADD COLUMN city TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE shows ADD COLUMN isNewRelease INTEGER NOT NULL DEFAULT 0")
                // Backfill so pre-existing rows don't collide on (trackerId, '')
                db.execSQL("UPDATE shows SET showKey = id WHERE showKey = ''")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_shows_trackerId_showKey " +
                        "ON shows (trackerId, showKey)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS seat_snapshots (" +
                        "showId TEXT NOT NULL, seatId TEXT NOT NULL, status TEXT NOT NULL, " +
                        "priceTier TEXT, price INTEGER, updatedAt INTEGER NOT NULL, " +
                        "PRIMARY KEY(showId, seatId))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS page_snapshots (" +
                        "id TEXT NOT NULL PRIMARY KEY, trackerId TEXT NOT NULL, platform TEXT NOT NULL, " +
                        "url TEXT NOT NULL, signalHash TEXT NOT NULL, showtimeTokensJson TEXT NOT NULL, " +
                        "availabilitySignal TEXT NOT NULL, updatedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS notification_log (" +
                        "id TEXT NOT NULL PRIMARY KEY, trackerId TEXT NOT NULL, movieName TEXT NOT NULL, " +
                        "theatreName TEXT NOT NULL, date TEXT NOT NULL, time TEXT NOT NULL, " +
                        "platform TEXT NOT NULL, eventType TEXT NOT NULL, title TEXT NOT NULL, " +
                        "message TEXT NOT NULL, bookingUrl TEXT, createdAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS monitoring_log (" +
                        "id TEXT NOT NULL PRIMARY KEY, timestamp INTEGER NOT NULL, trackerId TEXT NOT NULL, " +
                        "platform TEXT NOT NULL, status TEXT NOT NULL, showsFound INTEGER NOT NULL, " +
                        "newSeatsFound INTEGER NOT NULL, message TEXT NOT NULL)"
                )
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "cinema_alert_database.db"
                ).addMigrations(MIGRATION_1_2).build()
                INSTANCE = instance
                instance
            }
        }
    }
}
