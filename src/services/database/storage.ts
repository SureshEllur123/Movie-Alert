import {
  Tracker,
  DiscoveredShow,
  SeatSnapshot,
  NotificationEvent,
  MonitoringLog,
  AppStats,
} from '../../types/index.ts';
import { syncNativeState, getNativeSnapshot } from '../native/nativeBridge.ts';

const TRACKERS_KEY = 'cinema_alert_trackers_v1';
const SHOWS_KEY = 'cinema_alert_shows_v1';
const SEATS_KEY = 'cinema_alert_seats_v1';
const NOTIFICATIONS_KEY = 'cinema_alert_notifications_v1';
const LOGS_KEY = 'cinema_alert_logs_v1';
const SETTINGS_KEY = 'cinema_alert_settings_v1';

export interface UserSettings {
  globalMonitoringEnabled: boolean;
  defaultIntervalMinutes: 15 | 30 | 60 | 0;
  soundEnabled: boolean;
  systemNotificationsEnabled: boolean;
  showAndroidNotificationHud: boolean;
}

const DEFAULT_SETTINGS: UserSettings = {
  globalMonitoringEnabled: true,
  defaultIntervalMinutes: 15,
  soundEnabled: true,
  systemNotificationsEnabled: true,
  showAndroidNotificationHud: true,
};

class LocalDatabase {
  // --- TRACKERS ---
  getTrackers(): Tracker[] {
    const raw = localStorage.getItem(TRACKERS_KEY);
    if (!raw) return [];
    try {
      const parsed = JSON.parse(raw) as Tracker[];
      // Drop demo trackers seeded by older builds; they were never real alerts.
      return parsed.filter((t) => !t.id.endsWith('_demo'));
    } catch {
      return [];
    }
  }

  saveTrackers(trackers: Tracker[]): void {
    localStorage.setItem(TRACKERS_KEY, JSON.stringify(trackers));
    syncNativeState(trackers, this.getSettings());
  }

  getTracker(id: string): Tracker | undefined {
    return this.getTrackers().find((t) => t.id === id);
  }

  addTracker(tracker: Tracker): void {
    const trackers = this.getTrackers();
    trackers.unshift(tracker);
    this.saveTrackers(trackers);
  }

  updateTracker(updated: Tracker): void {
    const trackers = this.getTrackers().map((t) => (t.id === updated.id ? updated : t));
    this.saveTrackers(trackers);
  }

  deleteTracker(id: string): void {
    const trackers = this.getTrackers().filter((t) => t.id !== id);
    this.saveTrackers(trackers);

    // Also remove associated shows
    const shows = this.getShows().filter((s) => s.trackerId !== id);
    this.saveShows(shows);
  }

  // --- SHOWS ---
  getShows(): DiscoveredShow[] {
    const raw = localStorage.getItem(SHOWS_KEY);
    if (!raw) return [];
    try {
      return JSON.parse(raw);
    } catch {
      return [];
    }
  }

  saveShows(shows: DiscoveredShow[]): void {
    localStorage.setItem(SHOWS_KEY, JSON.stringify(shows));
  }

  getShowsForTracker(trackerId: string): DiscoveredShow[] {
    return this.getShows().filter((s) => s.trackerId === trackerId);
  }

  getShowById(showId: string): DiscoveredShow | undefined {
    return this.getShows().find((s) => s.id === showId);
  }

  upsertShows(showsToUpsert: DiscoveredShow[]): void {
    const all = this.getShows();
    const map = new Map<string, DiscoveredShow>();
    all.forEach((s) => map.set(s.id, s));
    showsToUpsert.forEach((s) => map.set(s.id, s));
    this.saveShows(Array.from(map.values()));
  }

  // --- SEAT SNAPSHOTS ---
  getSeatSnapshots(showId: string): SeatSnapshot[] | undefined {
    const raw = localStorage.getItem(`${SEATS_KEY}_${showId}`);
    if (!raw) return undefined;
    try {
      return JSON.parse(raw);
    } catch {
      return undefined;
    }
  }

  saveSeatSnapshots(showId: string, seats: SeatSnapshot[]): void {
    localStorage.setItem(`${SEATS_KEY}_${showId}`, JSON.stringify(seats));
  }

  // --- NOTIFICATIONS ---
  getNotifications(): NotificationEvent[] {
    const raw = localStorage.getItem(NOTIFICATIONS_KEY);
    if (!raw) return [];
    try {
      return JSON.parse(raw);
    } catch {
      return [];
    }
  }

  saveNotifications(notifications: NotificationEvent[]): void {
    localStorage.setItem(NOTIFICATIONS_KEY, JSON.stringify(notifications));
  }

  addNotification(notif: NotificationEvent): void {
    const all = this.getNotifications();
    all.unshift(notif);
    this.saveNotifications(all);
  }

  markNotificationRead(id: string): void {
    const all = this.getNotifications().map((n) => (n.id === id ? { ...n, isRead: true } : n));
    this.saveNotifications(all);
  }

  markAllNotificationsRead(): void {
    const all = this.getNotifications().map((n) => ({ ...n, isRead: true }));
    this.saveNotifications(all);
  }

  clearNotifications(): void {
    this.saveNotifications([]);
  }

  // --- MONITORING LOGS ---
  getLogs(): MonitoringLog[] {
    const raw = localStorage.getItem(LOGS_KEY);
    if (!raw) return [];
    try {
      return JSON.parse(raw);
    } catch {
      return [];
    }
  }

  saveLogs(logs: MonitoringLog[]): void {
    localStorage.setItem(LOGS_KEY, JSON.stringify(logs.slice(0, 100))); // keep latest 100
  }

  addLog(log: MonitoringLog): void {
    const logs = this.getLogs();
    logs.unshift(log);
    this.saveLogs(logs);
  }

  clearLogs(): void {
    this.saveLogs([]);
  }

  // --- SETTINGS ---
  getSettings(): UserSettings {
    const raw = localStorage.getItem(SETTINGS_KEY);
    if (!raw) return DEFAULT_SETTINGS;
    try {
      return { ...DEFAULT_SETTINGS, ...JSON.parse(raw) };
    } catch {
      return DEFAULT_SETTINGS;
    }
  }

  saveSettings(settings: UserSettings): void {
    localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings));
    syncNativeState(this.getTrackers(), settings);
  }

  /** Push current state to native Android (no-op on web). */
  syncNative(): void {
    syncNativeState(this.getTrackers(), this.getSettings());
  }

  /**
   * Merges native background-check results (shows, notifications, logs,
   * tracker stats) into local storage so the UI reflects checks that ran
   * while the app was closed. Returns true if anything changed.
   */
  mergeNativeSnapshot(): boolean {
    const snapshot = getNativeSnapshot();
    if (!snapshot) return false;
    let changed = false;
    const nativeShows = (snapshot.shows ?? []) as DiscoveredShow[];
    if (nativeShows.length > 0) {
      const before = this.getShows().length;
      this.upsertShows(nativeShows);
      changed = changed || this.getShows().length !== before;
    }
    const nativeNotifs = (snapshot.notifications ?? []) as NotificationEvent[];
    if (nativeNotifs.length > 0) {
      const existing = this.getNotifications();
      const known = new Set(existing.map((n) => n.id));
      const fresh = nativeNotifs.filter((n) => !known.has(n.id));
      if (fresh.length > 0) {
        this.saveNotifications([...fresh, ...existing]);
        changed = true;
      }
    }
    const nativeLogs = (snapshot.logs ?? []) as MonitoringLog[];
    if (nativeLogs.length > 0) {
      const existing = this.getLogs();
      const known = new Set(existing.map((l) => l.id));
      const fresh = nativeLogs.filter((l) => !known.has(l.id));
      if (fresh.length > 0) {
        this.saveLogs([...fresh, ...existing].sort((a, b) => b.timestamp - a.timestamp));
        changed = true;
      }
    }
    if (snapshot.trackerStats) {
      const trackers = this.getTrackers();
      let statsChanged = false;
      for (const tracker of trackers) {
        const stats = snapshot.trackerStats[tracker.id];
        if (!stats) continue;
        if ((stats.lastCheckedAt ?? 0) > (tracker.lastCheckedAt ?? 0)) {
          tracker.lastCheckedAt = stats.lastCheckedAt;
          statsChanged = true;
        }
        tracker.discoveredShowsCount = Math.max(
          tracker.discoveredShowsCount || 0, stats.discoveredShowsCount || 0
        );
        tracker.newSeatsAlertsCount = Math.max(
          tracker.newSeatsAlertsCount || 0, stats.newSeatsAlertsCount || 0
        );
      }
      if (statsChanged) {
        localStorage.setItem(TRACKERS_KEY, JSON.stringify(trackers));
        changed = true;
      }
    }
    return changed;
  }

  // --- STATS ---
  getStats(): AppStats {
    const trackers = this.getTrackers();
    const active = trackers.filter((t) => t.isActive);
    const shows = this.getShows();
    const notifs = this.getNotifications();
    const logs = this.getLogs();

    const lastLog = logs[0];
    const settings = this.getSettings();

    const newShowsCount = shows.filter((s) => s.isNewRelease).length +
      notifs.filter((n) => n.eventType === 'new_show').length;

    const newSeatsCount = notifs.filter((n) => n.eventType === 'seats_released').length;

    return {
      activeTrackers: active.length,
      newShowsDiscovered: newShowsCount,
      newSeatAlerts: newSeatsCount,
      lastSuccessfulCheck: lastLog?.timestamp,
      nextScheduledCheck:
        settings.globalMonitoringEnabled && active.length > 0
          ? (lastLog?.timestamp ?? Date.now()) +
            (settings.defaultIntervalMinutes || 15) * 60 * 1000
          : undefined,
      isMonitoringActive: settings.globalMonitoringEnabled && active.length > 0,
      isNetworkConnected: typeof navigator !== 'undefined' ? navigator.onLine : true,
    };
  }

  // --- EXPORT / IMPORT ---
  exportAllData(): string {
    return JSON.stringify(
      {
        version: '1.0.0',
        exportedAt: new Date().toISOString(),
        trackers: this.getTrackers(),
        shows: this.getShows(),
        notifications: this.getNotifications(),
        settings: this.getSettings(),
      },
      null,
      2
    );
  }

  importAllData(jsonString: string): boolean {
    try {
      const data = JSON.parse(jsonString);
      if (Array.isArray(data.trackers)) {
        this.saveTrackers(data.trackers);
      }
      if (Array.isArray(data.shows)) {
        this.saveShows(data.shows);
      }
      if (Array.isArray(data.notifications)) {
        this.saveNotifications(data.notifications);
      }
      if (data.settings) {
        this.saveSettings(data.settings);
      }
      return true;
    } catch {
      return false;
    }
  }

  resetAllData(): void {
    this.saveTrackers([]);
    this.saveShows([]);
    this.saveNotifications([]);
    this.saveLogs([]);
    this.saveSettings(DEFAULT_SETTINGS);
  }
}

export const db = new LocalDatabase();
