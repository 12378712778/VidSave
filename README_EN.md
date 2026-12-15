# VidSave · Android Video Downloader

[![Latest Release](https://img.shields.io/github/v/release/12378712778/VidSave)](https://github.com/12378712778/VidSave/releases/latest)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Android 7.0+ (API 24)](https://img.shields.io/badge/Android-7.0%2B%20%28API%2024%29-3DDC84.svg?logo=android&logoColor=white)](https://developer.android.com/)
[![Kotlin 2.3.0](https://img.shields.io/badge/Kotlin-2.3.0-7F52FF.svg?logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![CI](https://github.com/12378712778/VidSave/actions/workflows/ci.yml/badge.svg)](https://github.com/12378712778/VidSave/actions/workflows/ci.yml)

[简体中文](README.md) | English

> **Current Release:** `v4.6.15` (`versionCode 107`)
>
> An open-source Android video downloader and private media player powered by [yt-dlp](https://github.com/yt-dlp/yt-dlp) and [youtubedl-android](https://github.com/yausername/youtubedl-android) (`io.github.junkfood02.youtubedl-android:library` and `ffmpeg` `0.18.1`), combined with a custom OkHttp multi-connection dynamic work-stealing direct downloader, native concurrent HLS engine, in-page WebView stream puller, and a VSE3 envelope-encrypted Private Vault.

## Quick Download

Download the latest signed `arm64-v8a` APK (`VidSave-4.6.15-arm64.apk`) directly from GitHub Releases:

- **[Download Latest Release (v4.6.15)](https://github.com/12378712778/VidSave/releases/latest)**
- **Requirements:** Android 7.0+ (API 24), `arm64-v8a` device.
- **Integrity Verification:** Download `SHA256SUMS.txt` alongside the APK and verify the SHA-256 checksum before installing:
  ```bash
  sha256sum -c SHA256SUMS.txt
  ```

## What It Solves

| Scenario | Download Pipeline |
|---|---|
| X (Twitter) videos | Built-in WebView sniffer (captures direct `video.twimg.com` streams), or paste a link + import login cookies for the GraphQL fast path |
| Telegram public channels | Paste `t.me/<channel>`: scrapes `t.me/s/` to list historical video posts and queues them sequentially |
| Single Telegram public posts | Paste `t.me/<channel>/<post_id>`: uses the direct fast path or `yt-dlp` `telegram:embed` |
| Embedded web videos | Built-in WebView sniffer / non-intrusive background visible-window sniffer / in-page `fetch` segmented stream puller |
| Direct `m3u8` / `mp4` URLs | Paste into the home input bar to automatically route through `DirectDownloader` multi-connection or `HlsDownloader` concurrent segment pulling |
| Bilibili / YouTube / 1,800+ sites | Paste on the home screen; natively supported via `yt-dlp` |

**Why not rely on a single open-source tool?** `yt-dlp`'s built-in Telegram extractor only implements `telegram:embed` for single public `t.me` posts. VidSave paginates server-rendered `t.me/s/<channel>` preview pages to enqueue public channel history item by item. Private channels and groups require MTProto API credentials and are not built in.

## Highlights in v4.6.15

- **Generic In-Page HLS Fallback Restored**: Restored the generic in-page HLS `PagePuller` fallback (`fallbackToPagePuller = true`) when direct `HlsDownloader` fails due to CDN `Origin`/`Cookie` restrictions, naturally retaining `PagePuller` under R8 shrinking.
- **Reproducible `libc++_shared.so` Packaging**: Resolved `arm64-v8a` `libc++_shared.so` reproducibly from the Android NDK into `build/generated/ndkJniLibs` during release builds; bumped version to `4.6.15` (`versionCode = 107`).

See [Full Changelog (CHANGELOG.md)](CHANGELOG.md) for complete release history.

## Core Features

### 1. Link Downloader & Concurrent Queue
- Paste any URL on the home screen to automatically route X, Telegram, web pages, or direct streams to the foreground `DownloadService` (configurable 1–3 concurrent slots).
- Accepts Android Share intents (auto-extracts URLs from shared text) and `http`/`https` `VIEW` intents.
- Independent per-task **Pause / Resume / Cancel**: pausing preserves `.part` resume checkpoints, resuming continues where it left off, and cancelling cleans up temporary fragments.
- Public downloads are exported to `Downloads/VidSave` via Android MediaStore without requiring legacy storage permissions.

### 2. Built-in WebView Sniffer & Account History Capture
- `SniffActivity` intercepts live media requests via `WebViewClient.shouldInterceptRequest`, supports toggling a Desktop User-Agent, and automatically forwards `Referer` and `Origin` headers.
- Account history capture injects JavaScript hooks into `fetch` and `XMLHttpRequest` to extract the highest-bitrate direct stream from X GraphQL `video_info.variants` while automatically learning updated `queryId` values.

### 3. Capture History & X Cookie Manager
- `HistoryStore` persists sniffed and downloaded entries (up to 300 items) with real-time progress updates, one-tap retry, batch retry, and long-press multi-select deletion.
- `CookieActivity` provides an embedded WebView for signing in to X and exporting Netscape-format `cookies.txt` in one tap, or pasting/importing cookies manually. Cookies are merged per domain and encrypted at rest with a dedicated Android Keystore key.

### 4. Private Vault (VSE3 Envelope Encryption & Media3 ExoPlayer)
VidSave includes a self-contained private media vault with zero third-party browser dependencies:

- **VSE3 Chunked Envelope Encryption (`VaultChunked`)**:
  - Vaulted videos are stored in app-private `filesDir/vault/` (protected with `.nomedia`) under random UUID filenames (`${id}.vse`); original titles are stored solely in the encrypted metadata index.
  - Each file generates a unique random 256-bit DEK wrapped by a hardware-backed Android Keystore master key, with the media payload encrypted in chunks using AES-256-GCM.
  - `VaultChunkedDataSource` plugs directly into **Media3 ExoPlayer** for zero-temp-file streaming decryption and arbitrary-position seeking, paired with gesture controls and an automatic frame-stall recovery watchdog.
- **Strict Fail-Closed Design**:
  - In production builds, if Android Keystore is unavailable or encryption fails, ingestion aborts immediately and cleans up partial files—never falling back to plaintext on disk. Read-only playback and export remain compatible with legacy VSE1/VSE2 and older plaintext entries.
- **Isolated External Handoff**:
  - Sharing a vaulted file to an external app (e.g., SubNova for subtitle workflows) decrypts only into an isolated `cache/vault_handoff/` directory granted through a narrowed `FileProvider`, and wipes the handoff copy immediately upon returning to the foreground or timing out.
- **Access Control & Screen Protection**:
  - Password/PIN authentication uses PBKDF2-HMAC-SHA256 (120,000 iterations) with constant-time comparison and tiered cooldown backoff after 5 and 10 consecutive failed attempts (backed by monotonic clock + reboot detection).
  - Supports system `BiometricPrompt` unlock, automatic background session locking (`VaultSessionLock`), and an independent `FLAG_SECURE` anti-screenshot toggle (disabled by default).

## Architecture & Code Structure

```text
app/src/main/java/com/vidsave/app/
├── App.kt                           Engine initialization (YoutubeDL + FFmpeg + global coroutine scope)
├── MainActivity.kt                  Home screen: link input, concurrent queue (pause/resume/cancel), Vault toggle
├── SniffActivity.kt                 Visible WebView sniffer (dual X channels, account capture, GraphQL queryId learning)
├── HistoryActivity.kt               Capture history with live progress subscription and batch actions
├── VaultActivity.kt                 Private Vault list, authentication gate, and batch management
├── VaultPlayerActivity.kt           Private player (Media3 ExoPlayer, gestures, subtitle handoff)
├── CookieActivity.kt                X login session export and manual cookie import
├── DownloadService.kt               Foreground service: lifecycle, notifications, WakeLock, timeout recovery, scheduling
├── widget/
│   └── AspectSurfaceView.kt         Aspect-ratio and rotation-aware SurfaceView
└── util/
    ├── CookieStore.kt               Netscape cookies.txt persistence, per-domain merge, and dedicated Keystore key migration
    ├── CrashLog.kt                  Sanitized crash logging
    ├── DirectDownloader.kt          OkHttp multi-connection dynamic work-stealing direct engine (.part/.part.meta resume)
    ├── DomainTrustStore.kt          Domain trust and security policy storage
    ├── DownloadEngine.kt            Per-task pipeline: multi-channel dispatch, validation, export, and cleanup
    ├── DownloadQueue.kt             Queue state machine, concurrency slots, and per-task pause/resume/cancel
    ├── EdgeToEdgeHelper.kt          System bar Edge-to-Edge adaptation
    ├── FastExtractors.kt            X / Telegram direct fast paths (including authenticated GraphQL)
    ├── FfmpegCheck.kt               Startup runtime probe executing libffmpeg.so -version
    ├── FormatUtil.kt                Byte formatting, URL origin extraction, log sanitization, and atomic file move
    ├── HistoryStore.kt              Capture history persistence
    ├── HlsDownloader.kt             Native concurrent HLS segment downloader, AES-128 decryption, and low-space concat remux
    ├── LinkParser.kt                URL normalization, classification, and media sniff scoring
    ├── MediaExport.kt               MediaStore export to Downloads/VidSave
    ├── MotionFx.kt                  UI micro-animation helpers
    ├── Mp4Mux.kt                    Native audio/video muxing, remuxing, and duration probing without FFmpeg
    ├── NetClient.kt                 Global OkHttp foundation (connection pools, DNS cache, Fake-IP allowlist, safe redirects)
    ├── PagePuller.kt                In-page fetch HLS segment puller (JS bridge fallback)
    ├── PageSniffer.kt               HTTP HTML scraper for direct media links (SSR sites)
    ├── Prefs.kt                     User preferences, concurrency, quality, and playback position persistence
    ├── SegmentedMediaDataSource.kt  Segmented media DataSource adapter
    ├── TelegramChannel.kt           Telegram public channel history scraper
    ├── VaultAuth.kt                 PBKDF2 password derivation and cooldown backoff verification
    ├── VaultChunked.kt              VSE2/VSE3 chunked envelope encryption and streaming decryption
    ├── VaultChunkedDataSource.kt    Media3 DataSource adapter for ExoPlayer streaming decryption
    ├── VaultCrypto.kt               Android Keystore master key management and legacy VSE1 compatibility
    ├── VaultSessionLock.kt          Private Vault foreground/background session lock manager
    ├── VaultStore.kt                Vault metadata index, fail-closed VSE3 ingestion, corruption guard, and handoff cache
    ├── VideoJson.kt                 X GraphQL response parser -> highest-bitrate MP4
    ├── WebViewExtractor.kt          Background WebView sniffing engine
    ├── WindowSniffer.kt             Invisible yet DOM-visible background window host
    └── YtDlpRunner.kt               yt-dlp command builder, execution, and process cancellation manager

tools/
├── make_android_test_assets.py      L3 instrumentation test asset generator
├── test_js_e2e.py                   L2 Playwright real-Chromium JS end-to-end test suite
└── verify_release.py                L4 Release APK version, ABI, native library, signing, DEX/R8, and hash verifier
```

## Build & Signing

### Toolchain Requirements

Configure `JAVA_HOME` and `ANDROID_HOME` with the following versions:

| Component | Version |
|---|---|
| JDK | 17 |
| Android SDK Platform | `android-36` |
| Build Tools | `36.0.0` |
| Gradle | `8.13` |
| Android Gradle Plugin (AGP) | `8.13.2` |
| Kotlin | `2.3.0` |

### 1. Debug Build & Unit Tests (No Release Signing Required)

Linux / macOS:

```bash
export JAVA_HOME="<path-to-jdk-17>"
export ANDROID_HOME="<path-to-android-sdk>"

./gradlew testDebugUnitTest --console=plain
./gradlew assembleDebug --console=plain
```

Windows PowerShell:

```powershell
$env:JAVA_HOME = "<path-to-jdk-17>"
$env:ANDROID_HOME = "<path-to-android-sdk>"

.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat assembleDebug --console=plain
```

### 2. Release Build (Fail-Fast Signing)

Release builds enforce a **fail-fast signing gate** and will never silently fall back to the debug keystore. Provide release signing credentials using either method below (never commit keystores or `keystore.properties` to version control):

- **Option A — `keystore.properties` in the repository root:**
  ```properties
  storeFile=/path/to/release.keystore
  storePassword=your_store_password
  keyAlias=your_key_alias
  keyPassword=your_key_password
  ```
- **Option B — Environment variables:**
  ```bash
  export VS_STORE_FILE="/path/to/release.keystore"
  export VS_STORE_PASSWORD="your_store_password"
  export VS_KEY_ALIAS="your_key_alias"
  export VS_KEY_PASSWORD="your_key_password"
  ```

Then build and verify the release APK:

```bash
./gradlew assembleRelease --console=plain
python3 tools/verify_release.py
```

The signed APK is written to `app/build/outputs/apk/release/app-release.apk` with its R8 mapping at `app/build/outputs/mapping/release/mapping.txt`. Once `tools/verify_release.py` passes, it writes the verified release artifact `VidSave-4.6.15-arm64.apk` to the repository root. You can optionally pin an expected signing certificate fingerprint via `VS_EXPECTED_CERT_SHA256` or `--expected-cert-sha256`.

## 4-Layer Verification

| Layer | Command | Coverage | Device Required |
|---|---|---|---|
| **L1** | `./gradlew testDebugUnitTest --offline` | 21 primary JVM unit test suites: `AppNetworkCallbackTest`, `BatteryOptimizationPromptTest`, `DirectDownloaderTest`, `DownloadQueuePersistenceTest`, `DownloadQueueTest`, `FastExtractorsTest`, `HistoryOptimisticStatusTest`, `HlsDownloaderTest`, `LinkClassifierTest`, `LinkParserTest`, `Mp4MuxPtsTest`, `NetClientTest`, `PagePullerBridgeTest`, `PageSnifferTest`, `StoresTest`, `TelegramChannelTest`, `TitleSanitizerTest`, `VaultChunkedTest`, `VaultSecurityTest`, `VideoJsonTest`, `YtDlpRunnerTest` | No |
| **L2** | `python3 tools/test_js_e2e.py` | Extracts injected JavaScript directly from Kotlin sources and runs real-Chromium (Playwright) E2E tests covering HLS, AES-128, sliding-window key rotation, overlay confirmation, and `fetch`/`XHR` hooks | No (local browser) |
| **L3** | `./gradlew connectedDebugAndroidTest -Pvidsave.emu=true --offline` | Real Android WebView E2E: non-intrusive background mounting, in-page pull → decrypt → remux → media validation, and VSE3 / ExoPlayer playback | Yes (emulator or device) |
| **L4** | `python3 tools/verify_release.py` | Verifies Release APK `versionName`/`versionCode` (`4.6.15` / `107`), `arm64-v8a` single-ABI packaging, non-empty `lib/arm64-v8a/libc++_shared.so`, release certificate check (with optional `VS_EXPECTED_CERT_SHA256` pinning), DEX probes + R8 `mapping.txt` verification, and SHA-256 digest | No |

## Known Limitations

- **Telegram**: Public channels and single public posts are fetched via the web preview channel; private channels and groups require MTProto credentials and are not supported.
- **DRM-Protected Streams**: Widevine and other DRM-encrypted streams cannot be downloaded.
- **X High-Bitrate & Network Access**: Certain high-bitrate X posts require imported login cookies; restricted network environments require a global/system proxy.
- **Platform Support**: Requires `minSdk 24` (Android 7.0+); official release APKs bundle `arm64-v8a` only.
- **Private Vault Data Loss on Uninstall**: Encrypted vault files and Android Keystore keys are bound to local app storage—uninstalling VidSave or clearing app data permanently erases all vaulted videos.
- **Third-Party Browser Vaults (Scoped Storage)**: Android 10+ Scoped Storage blocks apps from writing into another app's `Android/data/<pkg>` directory (and third-party vaults maintain independent encryption indexes). Enable **"Save directly to Private Vault"** on VidSave's home screen instead to keep downloads hidden from system galleries and file managers.

## Legal & Compliance Notice

VidSave is intended solely for downloading and saving media content that you have the legal right to access. Do not use this application for unauthorized redistribution, copyright infringement, or any violation of applicable laws or platform terms.

## License

This project is licensed under the **GNU General Public License v3.0** — see the [LICENSE](LICENSE) file for details.
