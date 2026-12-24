import { db } from '../database/storage.ts';
import { getProvider } from '../providers/index.ts';
import { detectNewShows, detectSeatAvailabilityChanges } from './changeDetection.ts';
import { notificationService } from '../notifications/notificationService.ts';
import { isAndroidApp, nativeBridge } from '../native/nativeBridge.ts';
import type {
  DiscoveredShow,
  NotificationEvent,
  MonitoringLog,
  Tracker,
} from '../../types/index.ts';

type StatusUpdateListener = () => void;

/**
 * Foreground monitoring for the web build. In the Android app, background
 * checks are owned by native WorkManager/foreground service; runCycle()
 * delegates to native and merges its results instead of using setInterval
 * inside a WebView that dies with the app.
 *
 * First check for a tracker stores a silent baseline — existing shows do
 * not trigger notifications. Later checks notify on new shows/dates and
 * seat reopenings only.
 */
class MonitoringEngine {
  private timerId: ReturnType<typeof setInterval> | null = null;
  private isRunning = false;
  private listeners = new Set<StatusUpdateListener>();

  constructor() {
    if (typeof window !== 'undefined') {
      window.addEventListener('online', () => {
        this.addLogEntry('System', 'All', 'success', 0, 0, 'Internet connection restored.');
        void this.runCycle();
      });
      window.addEventListener('offline', () => {
        this.addLogEntry('System', 'All', 'warning', 0, 0, 'Internet connection lost. Monitoring paused.');
        this.notifyListeners();
      });
    }
  }

  subscribe(listener: StatusUpdateListener): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  private notifyListeners(): void {
    this.listeners.forEach((listener) => {
      try {
        listener();
      } catch (err) {
        console.error('Listener error:', err);
      }
    });
  }

  start(): void {
    const settings = db.getSettings();
    this.stop();
    db.syncNative();
    if (!settings.globalMonitoringEnabled) return;
    if (isAndroidApp()) return; // native WorkManager owns background checks
    const intervalMinutes = settings.defaultIntervalMinutes ?? 15;
    const intervalMs = intervalMinutes === 0 ? 60_000 : intervalMinutes * 60 * 1000;
    this.timerId = setInterval(() => {
      void this.runCycle();
    }, intervalMs);
  }

  /** Call after any settings change so interval/enabled changes apply now. */
  restart(): void {
    this.start();
    this.notifyListeners();
  }

  stop(): void {
    if (this.timerId) {
      clearInterval(this.timerId);
      this.timerId = null;
    }
  }

  isCurrentlyRunning(): boolean {
    return this.isRunning;
  }

  async runCycle(
    targetTrackerId?: string
  ): Promise<{ showsFound: number; newSeatsFound: number }> {
    if (this.isRunning) return { showsFound: 0, newSeatsFound: 0 };

    const bridge = nativeBridge();
    if (bridge) {
      // Delegate to the native engine (real background-capable check),
      // then merge whatever it has recorded so far.
      bridge.checkNow(targetTrackerId ?? '');
      db.mergeNativeSnapshot();
      this.notifyListeners();
      return { showsFound: 0, newSeatsFound: 0 };
    }

    this.isRunning = true;
    this.notifyListeners();
    let totalShows = 0;
    let totalNewSeats = 0;
    try {
      const activeTrackers = db
        .getTrackers()
        .filter((t) => (targetTrackerId ? t.id === targetTrackerId : t.isActive));
      for (const tracker of activeTrackers) {
        const result = await this.checkTracker(tracker);
        totalShows += result.showsDiscovered;
        totalNewSeats += result.newSeatsDiscovered;
      }
    } catch (err) {
      console.error('Monitoring cycle failed:', err);
      this.addLogEntry(
        targetTrackerId ?? 'All', 'All', 'error', 0, 0,
        `Monitoring check failed: ${err instanceof Error ? err.message : String(err)}`
      );
    } finally {
      this.isRunning = false;
      this.notifyListeners();
    }
    return { showsFound: totalShows, newSeatsFound: totalNewSeats };
  }

  private async checkTracker(
    tracker: Tracker
  ): Promise<{ showsDiscovered: number; newSeatsDiscovered: number }> {
    const existingShows = db.getShowsForTracker(tracker.id);
    const baseline = existingShows.length === 0 && !tracker.lastCheckedAt;
    const discovered: DiscoveredShow[] = [];
    const errors: string[] = [];

    for (const platform of tracker.platforms) {
      try {
        discovered.push(...(await getProvider(platform).discoverShows(tracker)));
      } catch (err) {
        errors.push(err instanceof Error ? err.message : String(err));
      }
    }

    if (discovered.length === 0) {
      this.addLogEntry(
        tracker.id, 'All', 'warning', 0, 0,
        errors.join(' | ') || 'No shows could be read from providers.'
      );
      return { showsDiscovered: 0, newSeatsDiscovered: 0 };
    }

    const showDiff = detectNewShows(discovered, existingShows);
    let newShowsCount = 0;
    let newSeatsCount = 0;

    if (!baseline && showDiff.newShows.length > 0 && tracker.alertPreferences.newShowReleased) {
      newShowsCount = showDiff.newShows.length;
      for (const newShow of showDiff.newShows) {
        notificationService.notify({
          id: `notif_show_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
          trackerId: tracker.id,
          movieName: tracker.movieName,
          theatreName: newShow.theatreName,
          date: newShow.date,
          time: newShow.time,
          platform: newShow.platform,
          eventType: 'new_show',
          title: 'NEW SHOW DISCOVERED',
          message: `${tracker.movieName} · ${newShow.language} ${newShow.format}\n${newShow.theatreName}\n${newShow.date} · ${newShow.time}`,
          details: `Booking is now live on ${newShow.platform}.`,
          bookingUrl: newShow.bookingUrl,
          createdAt: Date.now(),
          isRead: false,
        });
      }
    }

    if (!baseline && showDiff.hasNewDates && tracker.alertPreferences.newDatesAvailable) {
      notificationService.notify({
        id: `notif_date_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
        trackerId: tracker.id,
        movieName: tracker.movieName,
        theatreName: tracker.theatres[0] || tracker.city,
        date: showDiff.newDatesFound[0],
        time: 'All Day',
        platform: tracker.platforms[0] || 'BookMyShow',
        eventType: 'new_date',
        title: 'NEW BOOKING DATE OPENED',
        message: `${tracker.movieName} is now open for booking on ${showDiff.newDatesFound.join(', ')}.`,
        bookingUrl: discovered[0]?.bookingUrl,
        createdAt: Date.now(),
        isRead: false,
      });
    }

    // Seat diffs only when a provider exposed a real seat map.
    for (const show of discovered) {
      try {
        const currentSeats = await getProvider(show.platform).getSeatAvailability(show);
        if (currentSeats.length === 0) continue;
        const previousSeats = db.getSeatSnapshots(show.id);
        const seatDiff = detectSeatAvailabilityChanges(previousSeats, currentSeats);
        if (
          !baseline &&
          seatDiff.hasNewlyAvailableSeats &&
          tracker.alertPreferences.seatsBecomeBookable
        ) {
          newSeatsCount += seatDiff.newlyAvailableSeats.length;
          const seatLabels = seatDiff.newlyAvailableSeats.map((s) => s.seatId).join(', ');
          const notif: NotificationEvent = {
            id: `notif_seat_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
            trackerId: tracker.id,
            movieName: tracker.movieName,
            theatreName: show.theatreName,
            date: show.date,
            time: show.time,
            platform: show.platform,
            eventType: 'seats_released',
            title: 'SEATS JUST OPENED',
            message: `${tracker.movieName} · ${show.format}\n${show.theatreName}\n${show.date} · ${show.time}`,
            details: `Seats: ${seatLabels}`,
            bookingUrl: show.bookingUrl,
            createdAt: Date.now(),
            isRead: false,
            newlyAvailableSeats: seatDiff.newlyAvailableSeats.map((s) => s.seatId),
          };
          notificationService.notify(notif);
        }
        db.saveSeatSnapshots(show.id, currentSeats);
      } catch (err) {
        console.error('Seat check failed for show', show.id, err);
      }
    }

    db.upsertShows(discovered);
    tracker.lastCheckedAt = Date.now();
    tracker.discoveredShowsCount = (tracker.discoveredShowsCount || 0) + newShowsCount;
    tracker.newSeatsAlertsCount = (tracker.newSeatsAlertsCount || 0) + newSeatsCount;
    db.updateTracker(tracker);

    this.addLogEntry(
      tracker.id, 'All', errors.length ? 'warning' : 'success',
      discovered.length, newSeatsCount,
      `${baseline ? 'Baseline stored silently. ' : ''}Checked ${discovered.length} shows. ` +
        `${newShowsCount} new shows, ${newSeatsCount} newly bookable seats.` +
        (errors.length ? ` Errors: ${errors.join(' | ')}` : '')
    );
    return { showsDiscovered: newShowsCount, newSeatsDiscovered: newSeatsCount };
  }

  private addLogEntry(
    trackerId: string,
    platform: 'BookMyShow' | 'District' | 'All',
    status: 'success' | 'warning' | 'error',
    showsFound: number,
    newSeatsFound: number,
    message: string
  ): void {
    const log: MonitoringLog = {
      id: `log_${Date.now()}_${Math.random().toString(36).slice(2, 5)}`,
      timestamp: Date.now(),
      trackerId,
      platform,
      status,
      showsFound,
      newSeatsFound,
      message,
    };
    db.addLog(log);
  }
}

export const monitoringEngine = new MonitoringEngine();
