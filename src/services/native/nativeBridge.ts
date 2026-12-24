import type { Tracker } from '../../types/index.ts';
import type { UserSettings } from '../database/storage.ts';

interface CinemaAlertNative {
  syncState(json: string): void;
  requestNotificationPermission(): boolean;
  hasNotificationPermission(): boolean;
  sendTestNotification(): boolean;
  notify(title: string, message: string, bookingUrl: string): boolean;
  checkNow(trackerId: string): void;
  getNativeSnapshot(): string;
  getStatus(): string;
  openNotificationSettings(): void;
}

declare global {
  interface Window {
    CinemaAlertNative?: CinemaAlertNative;
  }
}

export function nativeBridge(): CinemaAlertNative | null {
  if (typeof window === 'undefined') return null;
  return window.CinemaAlertNative ?? null;
}

export function isAndroidApp(): boolean {
  return nativeBridge() !== null;
}

let syncTimer: ReturnType<typeof setTimeout> | null = null;

/**
 * Pushes the full tracker/settings state to native Android (Room +
 * WorkManager/foreground-service scheduling). Debounced; no-op on web.
 * Callers pass state explicitly to avoid a storage<->bridge import cycle
 * at module-init time.
 */
export function syncNativeState(trackers: Tracker[], settings: UserSettings): void {
  const bridge = nativeBridge();
  if (!bridge) return;
  if (syncTimer) clearTimeout(syncTimer);
  syncTimer = setTimeout(() => {
    try {
      bridge.syncState(JSON.stringify({ trackers, settings }));
    } catch (err) {
      console.error('Native sync failed:', err);
    }
  }, 150);
}

export interface NativeSnapshot {
  shows?: unknown[];
  notifications?: unknown[];
  logs?: unknown[];
  trackerStats?: Record<
    string,
    { lastCheckedAt?: number; discoveredShowsCount?: number; newSeatsAlertsCount?: number }
  >;
}

export function getNativeSnapshot(): NativeSnapshot | null {
  const bridge = nativeBridge();
  if (!bridge) return null;
  try {
    return JSON.parse(bridge.getNativeSnapshot()) as NativeSnapshot;
  } catch {
    return null;
  }
}
