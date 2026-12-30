# Grab

![Downloads](https://img.shields.io/github/downloads/Yatharth-2006/Grab/total?label=downloads)
![Latest Release](https://img.shields.io/github/v/release/Yatharth-2006/Grab?label=release)
![APK Size](https://img.shields.io/badge/APK-765%20KB-0B57D0)
![Min Android](https://img.shields.io/badge/Android-10%2B-3DDC84)

Most video downloaders feel worse than the problem they solve. They are heavy, ad-supported, fragile, and wrapped in libraries that do far more than fetch bytes from a URL.

Grab is an attempt to make the simplest version of the tool that actually works well.

The current release is **5.6** (`versionCode 35`). It is written in plain Kotlin with no Gradle, no FFmpeg, and no third-party runtime dependencies. The signed APK is **765 KB**.

## Download

For Android 10 or newer:

- **Latest release:** https://github.com/Yatharth-2006/Grab/releases/latest
- **Direct APK:** https://github.com/Yatharth-2006/Grab/releases/latest/download/Grab-v5.6.apk

Android will ask you to allow installs from your browser or file manager the first time. That is normal for sideloaded APKs.

Signing certificate SHA-256 (`CN=Grab`, APK Signature Scheme v3):

```text
157ffc6fc05e5649cfbd63f6704c495d5ef24416a824c93b09da9317b2c4c82c
```

## Why it is built this way

Software tends to accumulate weight because adding a dependency is easier than thinking carefully. Over time, a file fetcher becomes a 100 MB bundle.

Grab takes the opposite bet: use the platform primitives Android already ships. `MediaExtractor` and `MediaMuxer` can merge DASH tracks and trim MP4s losslessly. `MediaCodec` and OpenGL ES 2.0 can compress video on the GPU. `HttpURLConnection` with keep-alive pooling and byte-range requests can pull large files reliably without another HTTP client. `XmlPullParser` can read a DASH manifest in 47 lines.

The result is small, fast to open, easy to audit, and trivial to build.

## What it does

Paste a link or share one directly into Grab from another app. It resolves public, non-DRM media from four platforms:

- **Instagram** — Reels, posts, TV links, carousels, audio, and cover images.
- **YouTube** — Shorts and long-form videos via adaptive MP4+M4A pairs, progressive MP4 fallback, or HLS manifests.
- **Facebook** — Reels, Watch, `/share/` and `fb.watch` redirects, progressive HD/SD, and DASH manifests with M4A audio.
- **X** — Short clips, long videos, GIFs, multi-media posts, quote-tweet media, and photos.

Beyond downloading, Grab includes a small on-device **Video Studio** (`src/MediaTools.kt`):

- **Compress** any downloaded or local device video using hardware `MediaCodec` and EGL14 / OpenGL ES 2.0 (`Original`, `1080p`, `720p`, `480p`, or `Target Size (MB)` presets, with HEVC/H.265 auto-detection and lossless audio pass-through).
- **Split or trim** without re-encoding, using keyframe-aligned stream copy (by max MB per part, segment duration, equal parts, or start/end seconds).
- **Extract audio** losslessly to `.m4a` from either a remote stream or a local video file.

Files save to `Download/Grab` using atomic `MediaStore` `IS_PENDING` commits so interrupted downloads do not leave broken entries in your gallery.

Grab also ships a built-in player (`PlayerActivity`) with playback speed (`0.75x`, `1x`, `1.5x`, `2x`), looping, and sharing; link history; search and filter chips; swipe-to-delete; light, dark, and system themes; and a procedural 60fps canvas animation (`src/HandGrabView.kt`) that shows when a link is being resolved, grabbed, or saved.

## How it works

The pipeline tries the fastest, lightest path first and only opens a WebView when it has to.

1. **Fast HTTP extraction (`src/Platforms.kt`)**
   - Instagram scans embedded Polaris/GraphQL JSON scripts and falls back to `/embed/captioned/`.
   - X tries FxTwitter, then VxTwitter, then the official syndication JSON endpoint with a base-36 token.
   - Facebook resolves short/share redirects, parses Relay JSON and `dash_manifest` XML, and falls back to `plugins/video.php`.
   - YouTube tries public InnerTube player profiles (`ANDROID_VR`, `VISIONOS`, `TVHTML5_SIMPLY_EMBEDDED_PLAYER`, `WEB_EMBEDDED_PLAYER`) and falls back to `ytInitialPlayerResponse`, running a 1-byte `Range` pre-flight check to verify the stream is actually reachable.
2. **Hidden WebView fallback (`src/Screens.kt`, `assets/*.js`)**
   - Only when direct HTTP fails or returns partial data, Grab opens a temporary `1×1` `WebView` with strict host allowlists, blocks images, CSS, fonts, and MP4 payloads, runs the platform script (`extract.js`, `extract_fb.js`, `extract_x.js`, `extract_yt.js`), and sniffs reachable stream URLs.
   - File access, content access, multiple windows, and mixed content are disabled.
3. **Native stream engine (`src/StreamDownloader.kt`)**
   - 8-socket HTTP keep-alive pool.
   - Chunked `Range` downloads with exponential backoff and a 200-vs-206 corruption guard.
   - Concurrent 2-track DASH fetching (video and audio in parallel).
   - 4-worker parallel HLS (`.m3u8`) segment fetching with ordered assembly.
   - PTS-interleaved `MediaExtractor` + `MediaMuxer` muxing into MP4.
   - Live throughput (`MB/s`) and ETA updates.
   - `DownloadKeepService` runs a `dataSync` foreground service with a bounded `PARTIAL_WAKE_LOCK` so long downloads keep running with the screen off.

## What it does not do

- It does not bypass DRM, logins, private accounts, or paywalls.
- It will break sometimes. Platforms change their logged-out endpoints often; when that happens, `src/Platforms.kt` and `assets/*.js` are the places that need updating.
- It is not guaranteed to work for every YouTube video or every network; availability depends on what the platform serves publicly.

## Permissions and privacy

Permissions declared in `AndroidManifest.xml`:

- `INTERNET` — fetch pages and media streams.
- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC` — keep long downloads alive in the background.
- `POST_NOTIFICATIONS` — show the ongoing download notification.
- `WAKE_LOCK` — keep the CPU awake during active transfers (bounded inside `DownloadKeepService`).

There are no ads, no third-party SDKs, and no accounts.

**Usage counter (`src/GrabApp.kt`, `src/Analytics.kt`):** On launch, Grab generates a random UUID and posts basic session telemetry to its stats endpoint on app open and backgrounding: the UUID, app version, Android SDK level, open count, active foreground milliseconds, and inactive background milliseconds (rotation and in-app activity switches are not double-counted). It runs automatically with no prompt. It does not send links, usernames, clipboard text, file names, or device identifiers. Cloud Run request logs record IP addresses as part of standard HTTP handling.

## Building it

There is no Gradle project. `build.sh` compiles with `kotlinc 2.1.0` against Android API 34, strips `META-INF/versions/*` from `kotlin-stdlib.jar`, desugars with official Google `D8` (`--release --min-api 29`), packages with `aapt`, aligns with `zipalign`, and signs with `apksigner`.

### On GitHub Actions

1. In **Settings → Secrets and variables → Actions → Secrets**, add `KEYSTORE_BASE64` and `KEYSTORE_PASSWORD`.
2. Push to `main`, or trigger **Build APK** manually in the Actions tab.
3. Download the signed `Grab-apk` artifact from the finished run.
4. Push a `v*` tag (for example `v5.6`) to generate a draft GitHub Release with the verified APK attached.

### Locally

Set `ANDROID_JAR`, `R8_JAR`, `KOTLIN_HOME`, `KEYSTORE`, and `KS_PASS`, put Android build tools (`aapt`, `zipalign`, `apksigner`) on `PATH`, and run:

```sh
sh build.sh
```

The signed APK is written to `build/Grab.apk`.

## Repository layout

```text
AndroidManifest.xml          permissions, activities, foreground service
build.sh                     kotlinc 2.1.0 + D8 + aapt + zipalign + apksigner
.github/workflows/build.yml  signed APK build, cert check, draft tag releases
assets/
  extract.js                 Instagram WebView fallback
  extract_fb.js              Facebook WebView fallback
  extract_x.js               X WebView fallback
  extract_yt.js              YouTube WebView fallback
res/                         adaptive icon and light/dark styles
src/
  GrabApp.kt                 Application entry point
  Analytics.kt               anonymous UUID open/active/inactive counter
  Core.kt                    link parsing, HTTP helpers, unified Post model
  Platforms.kt               IG, FB, X, YT extraction and DASH XML parser
  StreamDownloader.kt        keep-alive Range, DASH, HLS, MediaMuxer engine
  DownloadKeepService.kt     foreground service and wake lock for long jobs
  MediaTools.kt              GPU compressor, lossless splitter, M4A extractor
  Screens.kt                 WebView fallback extractor and PlayerActivity
  HandGrabView.kt            procedural 60fps canvas animation
  DesignSystem.kt            light/dark tokens, surfaces, spring transitions
  MainActivity.kt            main screen, sheets, library, tool dialogs
```

## Notes

The small things compound. Keep the binary tiny, keep the abstractions honest, and fix what breaks when platforms move.

Built by [Yatharth-2006](https://github.com/Yatharth-2006).
