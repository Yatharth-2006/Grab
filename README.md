# Grab

Android video downloader (`com.grab`, v5.6 / `versionCode 35`, `minSdk 29`, `targetSdk 34`).

## Build on GitHub
1. In **Settings → Secrets and variables → Actions → Secrets**, add `KEYSTORE_BASE64` and `KEYSTORE_PASSWORD`.
2. Push to `main`, or run **Build APK** from the Actions tab.
3. Download the signed `Grab-apk` artifact from the finished run (pushing a `v*` tag also creates a draft GitHub Release).

## Build locally
Set `ANDROID_JAR`, `R8_JAR`, `KOTLIN_HOME`, `KEYSTORE` and `KS_PASS`, put the Android build tools on `PATH`, then run `sh build.sh`.

## Usage counter
On launch, `GrabApp` installs a silent anonymous counter (`src/Analytics.kt`) that assigns a random UUID and logs open count, active foreground time, and inactive background time (ignoring screen rotations and in-app activity switches) to `https://grab-stats-1085889370158.asia-east1.run.app`. No links, usernames, clipboard text, or filenames are sent.
