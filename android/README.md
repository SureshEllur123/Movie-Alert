# Cinema Alert — Native Android Application

**Tagline:** Never miss the show. Never miss the seat.

## Overview
Cinema Alert monitors movie show releases and newly opened seats on **BookMyShow** and **District**. See the root README for how background alerts work and for data-source limitations.

### Architecture
- **UI:** Vite/React web UI in an Android WebView, synced to native via a JavaScript bridge (`window.CinemaAlertNative`).
- **Background Engine:** Android Jetpack `WorkManager` for battery-efficient periodic checks (15m, 30m, 60m).
- **Foreground Service:** `MonitoringForegroundService` (`FOREGROUND_SERVICE_DATA_SYNC`) with ongoing notification for continuous high-frequency checks.
- **Local Database:** Android Room (SQLite, schema v2 with non-destructive 1→2 migration) storing trackers, show/seat/page snapshots, notification dedupe and logs on-device.
- **Notifications:** Local Android notifications (not FCM/push) via `NotificationManager`, with channels for new shows, seat availability, and background status. `POST_NOTIFICATIONS` is requested at runtime on Android 13+.
- **Boot Receiver:** Restores monitoring after reboot/app update only when enabled with an active tracker.

---

## How to Build the Android APK

### Prerequisites
1. Android Studio Ladybug (or higher) / Android SDK 34+.
2. JDK 17 (AGP 8.2.x and Gradle 8.7 are tested against Java 17; newer JDKs like Java 25 can fail during Gradle/KAPT startup).
3. Node.js 22 and npm dependencies installed from the repository root.

### Building Release APK via Command Line
```bash
# 1. Install web dependencies from the repository root
npm install

# 2. Navigate to android folder
cd android

# 3. Grant execution permission to Gradle wrapper
chmod +x gradlew

# 4. Assemble Release APK (Gradle builds and bundles the web UI)
./gradlew assembleRelease

# The generated APK will be available at:
# android/app/build/outputs/apk/release/app-release-unsigned.apk
```

### Building via Android Studio
1. Open Android Studio.
2. Select **Open an Existing Project** and choose the `/android` folder.
3. Allow Gradle sync to complete.
4. Click **Build** > **Build Bundle(s) / APK(s)** > **Build APK(s)**.
5. Transfer the APK to your phone or install via ADB:
   ```bash
   adb install app/build/outputs/apk/debug/app-debug.apk
   ```

---

## Disabling Android Battery Optimization (Recommended for Timely Alerts)
To ensure Android does not defer background workers during Doze mode:
1. Go to **Phone Settings** > **Apps** > **Cinema Alert**.
2. Tap **Battery** or **App battery usage**.
3. Select **Unrestricted** (or "Don't optimize").

Via ADB:
```bash
adb shell dumpsys deviceidle whitelist +com.cinemaalert.app
```

---

## Platform Integration & Compliance Notes
- **BookMyShow**: Queries public cinema listing feeds and show indexes.
- **District (by Zomato)**: Queries cinema schedule endpoints.
- **Robots & Terms Compliance**: Respects rate-limits and access policies. If captcha or anti-bot defenses trigger, the app surfaces a manual-link notification for the user to open directly in one tap.
