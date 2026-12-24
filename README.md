# Cinema Alert (Movie-Alert)

Track a movie on **BookMyShow** and **District** and get an Android
notification when new shows/dates open or sold-out shows/seats become
bookable again.

The app is a Vite/React web UI bundled into an Android WebView, with a
native Kotlin layer (Room + WorkManager + foreground service) that does the
actual background monitoring. It is **not** React Native and there is no
server-side push: alerts are **local Android notifications** posted by
on-device background checks (no FCM).

## How background alerts work

1. You create a tracker in the UI. Trackers and settings are synced to
   native Android (Room + SharedPreferences) on load and on every
   create/edit/delete/toggle/settings change via a JavaScript bridge.
2. Native scheduling reconciles immediately:
   - **15/30/60 min** → periodic `WorkManager` job (15 minutes is Android's
     minimum periodic interval; checks can be delayed by Doze and OEM
     battery savers).
   - **Continuous** → foreground service checking about every minute with a
     persistent notification, plus a 15-minute WorkManager safety net.
   - Disabled or no active trackers → work is cancelled.
   - After reboot/app update, monitoring is restored only if it was enabled
     with an active tracker (continuous mode resumes fully next app open).
3. Each check fetches the public BookMyShow/District page (direct booking
   URL if you provided one, otherwise constructed search/movie pages),
   parses structured data when present (JSON-LD / `__NEXT_DATA__` /
   `__INITIAL_STATE__`), and diffs it against Room snapshots.
4. **First successful check stores a silent baseline** — shows that already
   exist do not notify. Later checks notify on genuinely new shows/dates,
   sold-out → bookable transitions, newly available seats (when seat data
   is exposed), or new showtime signals on a direct page. Notifications are
   deduplicated in the database.
5. Opening the app merges native shows/notifications/logs back into the UI.

## Data-source limitations (important)

Neither BookMyShow nor District offers an official public API. Checks read
the same public HTML a browser receives and **never fabricate shows or
seats**. Consequences:

- **Paste a direct booking URL** (the movie/theatre page on
  bookmyshow.com or district.in) into each tracker — this is by far the
  most reliable setup.
- Constructed search/movie URLs are best-effort: they may redirect, omit
  structured data, or be blocked. HTTP 403/429 and bot-check pages are
  surfaced as provider errors in Activity logs; the app does not bypass
  bot checks, logins, or paywalls.
- Seat-level alerts only work when the page exposes structured seat data;
  otherwise show-level availability changes are used.
- If a provider changes its page structure, parsing may need updating.

## Permissions & battery setup

- Allow **notifications** when prompted (Android 13+ runtime permission).
  Settings → Test Notification verifies delivery.
- For timely checks: Android Settings → Apps → Cinema Alert → Battery →
  **Unrestricted**, and allow background usage. Aggressive OEM battery
  managers (Samsung, Xiaomi, OnePlus, …) can still delay WorkManager jobs.

## Development

```bash
npm install
npm run dev        # web UI + companion server (proxies public provider pages)
npm test           # node:test suites (change detection, filters, parser)
npm run typecheck
npm run build      # web bundle into dist/
```

The web build's checks go through the companion server (`server.ts`,
`GET /api/page?url=…`, restricted to bookmyshow.com/district.in) because
browsers cannot fetch those pages cross-origin. Set `VITE_API_BASE_URL` if
the companion server runs elsewhere. The Android app does not use it.

## Android build

Prerequisites: JDK 17, Android SDK 34, Node 22.

```bash
npm install
cd android
./gradlew assembleRelease   # builds web UI, bundles it, produces APK
# android/app/build/outputs/apk/release/app-release.apk (debug-signed)
```

Or use the GitHub Actions workflow **Build Android APK**, which uploads a
`cinema-alert-release-apk` artifact on pushes/PRs to `main`.

Room schema is at version 2 with a non-destructive 1→2 migration that
preserves existing trackers/shows.
