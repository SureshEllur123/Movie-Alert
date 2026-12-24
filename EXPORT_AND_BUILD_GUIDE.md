# Cinema Alert — Build Guide

See [README.md](README.md) for architecture, background-alert flow,
permissions/battery setup, and data-source limitations.

## Option A: GitHub Actions (no local Android toolchain)

The **Build Android APK** workflow (`.github/workflows/build-apk.yml`) runs
on pushes and pull requests to `main`, and can be started manually from the
Actions tab. It builds the web UI, assembles the release APK, and uploads a
`cinema-alert-release-apk` artifact (kept 30 days). Download and unzip it to
get `app-release.apk` (debug-signed, installable for personal use).

## Option B: Local build

Prerequisites: JDK 17, Android SDK 34, Node 22.

```bash
npm install
cd android
./gradlew assembleRelease
# APK: android/app/build/outputs/apk/release/app-release.apk
```

`./gradlew assembleDebug` produces a debuggable build with application id
suffix `.debug`.
