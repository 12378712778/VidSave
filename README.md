<div align="center">

<img src="docs/assets/vidsave-hero-banner.svg" alt="VidSave — Flagship Open-Source Android Video Downloader & VSE3 Private Vault" width="100%" />

<br />

[简体中文](README_ZH.md) · **English**

<br />

### Uncompromising Android Video Download Engine & Hardware-Backed VSE3 Private Vault
**Multi-Channel Self-Healing Transport · Dynamic Work-Stealing · 403 Session Recovery · Zero-Temp-File Encrypted Playback · Zero Ads & Zero Trackers**

<p>
  <a href="https://github.com/12378712778/VidSave/releases/latest">
    <img src="https://img.shields.io/github/v/release/12378712778/VidSave?label=Release&color=2563EB&style=flat-square" alt="Latest Release v4.6.15" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPL--3.0-0EA5E9?style=flat-square" alt="License: GPL-3.0" />
  </a>
  <a href="https://github.com/12378712778/VidSave/actions/workflows/ci.yml">
    <img src="https://github.com/12378712778/VidSave/actions/workflows/ci.yml/badge.svg" alt="Android CI" />
  </a>
  <a href="https://kotlinlang.org/">
    <img src="https://img.shields.io/badge/Kotlin-2.3.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.3.0" />
  </a>
  <a href="https://developer.android.com/">
    <img src="https://img.shields.io/badge/Android-7.0%2B%20%28arm64--v8a%29-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 7.0+ arm64-v8a" />
  </a>
  <img src="https://img.shields.io/badge/Ads%20%26%20Trackers-Zero-10B981?style=flat-square" alt="Zero Ads and Zero Trackers" />
</p>

<p>
  <a href="#-quick-download--sha-256-verification"><strong>Download v4.6.15 APK</strong></a> ·
  <a href="#-why-vidsave">Why VidSave?</a> ·
  <a href="#-architecture-overview">Architecture</a> ·
  <a href="#-deep-dive-engineering">Deep-Dive Engineering</a> ·
  <a href="#-build-from-source">Build from Source</a>
</p>

</div>

# VidSave — Free, Ad-Free Open-Source Android Video Downloader, M3U8 Downloader, WebView Video Sniffer & Encrypted Video Vault

> **免费无广告开源安卓视频下载器（1DM 开源替代 / 网页视频嗅探器）**：支持手机网页视频下载与内置浏览器媒体抓包、`yt-dlp`（YouTube / 推特 X 视频下载）、M3U8 下载自动合并转 MP4（FFmpeg 无损转封装）、多线程后台下载与防 403 断点续传（`PagePuller` 跨通道兜底），以及基于 Android Keystore 的 **AES-256-GCM 本地加密保险箱**（真加密隐藏私密视频，与系统相册隔离，离线缓存直播，GPL-3.0 零广告零追踪）。[查看完整中文文档 →](README_ZH.md)

[![Get it on Obtainium](https://img.shields.io/badge/Obtainium-1--Click%20Install-7C3AED?style=for-the-badge)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.vidsave.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2F12378712778%2FVidSave%22%2C%22author%22%3A%2212378712778%22%2C%22name%22%3A%22VidSave%22%7D)
[![Official Site](https://img.shields.io/badge/Website-12378712778.github.io%2FVidSave-0F766E?style=for-the-badge)](https://12378712778.github.io/VidSave/)



> **Latest Release:** `v4.6.15` (`versionCode 107` · `2026-12-15`) · `VidSave-4.6.15-arm64.apk` (~54.5 MB / 57,122,014 B) · **100% Open Source (GPL-3.0)**
>
> A free, **no-ads** Android **browser video downloader**, **HLS downloader**, **M3U8 downloader**, and **video saver** built on [yt-dlp](https://github.com/yt-dlp/yt-dlp) & [youtubedl-android](https://github.com/yausername/youtubedl-android) (`0.18.1` + `ffmpeg 0.18.1`)—supporting YouTube, X (Twitter) videos with Cookie manager, and 1,800+ social media sites. Supercharged with a multi-thread background download engine, lossless **M3U8 to MP4 / TS to MP4** FFmpeg remux, custom OkHttp multi-pool HTTP/1.1 & HTTP/2 speed-drop rotation, cross-channel in-page WebView `PagePuller` stream sniffer fallback, a strictly **Fail-Closed** Android Keystore + AES-256-GCM **VSE3** **privacy vault** to hide private videos locally, and a **Media3 ExoPlayer** offline player with freeze-recovery watchdog.

---

## 🔥 Why VidSave?

Most Android video downloaders are built for sunny-day demos and fall apart the moment they hit real-world CDNs and hostile mobile networks:

- **Fragile single-path wrappers**: Wrapping `yt-dlp` in a thin UI collapses when CDNs throttle single HTTP/2 streams to a crawl, dies outright on burst 403 rate limits, fails on `Origin`/`Cookie`-locked web HLS streams, and cannot even paginate Telegram public channel histories.
- **Closed-source adware**: Bloated APKs packed with ad SDKs, telemetry trackers, and paywalls whose "private folders" merely rename files or drop a `.nomedia` tag—leaving plaintext videos exposed on shared storage.

**VidSave takes a systems-engineering approach: desktop-grade transport resilience, hardware-backed envelope cryptography, and a 4-layer automated verification pipeline inside a clean 54.5 MB `arm64-v8a` open-source APK.**

1. **Multi-channel resilience, zero single-point failure**: Work-stealing direct HTTP, native concurrent HLS, authenticated X GraphQL fast paths, Telegram `t.me/s/` channel pagination, DOM-visible background `WindowSniffer`, in-page `PagePuller` JS bridge, and `yt-dlp` for 1,800+ sites—working as one coordinated pipeline.
2. **Self-healing under throttling & 403 storms**: Per-session isolated HTTP/1.1 pools + 3-pool HTTP/2 fallback + per-worker normalized `SpeedRotationTracker` automatically rotate degraded pools. When CDNs throw 403s, an `epoch`-guarded session coordinator runs a 4-tier probe ladder without thundering-herd retries—and if direct pulling is still blocked, `PagePuller` takes over while **sharing the exact same `.hls_cache_*` segment directory** so zero progress is lost.
3. **Real encryption, not security theater**: The Private Vault uses **VSE3 Chunked Envelope Encryption**—a hardware-backed Android Keystore KEK wraps a unique random 256-bit DEK per file, and the payload is authenticated-encrypted in 512 KB AES-256-GCM chunks. Production builds are strictly **Fail-Closed** (never falling back to plaintext on disk), and **Media3 ExoPlayer** streams directly through `VaultChunkedDataSource` with zero temp files and arbitrary-position seeking.
4. **Hardened end to end**: SSRF private-IP blocking with Clash/Sing-box/Mihomo Fake-IP allowlisting, strict anti HTTPS→HTTP downgrade, cross-host `Cookie`/`Authorization` stripping, full R8 obfuscation, reproducible NDK `libc++_shared.so` packaging, and L1–L4 automated verification.

---

## 🔗 Companion App: SubNova-Android

VidSave pairs with [**SubNova-Android**](https://github.com/12378712778/SubNova-Android) (`MIT` code · `CC-BY-NC-SA-4.0` model weights) so any saved video can become a bilingual Japanese → Chinese hardsub entirely on-device:

1. Download or save the video in VidSave.
2. Tap **Share** → choose **SubNova** (it registers an `ACTION_SEND` receiver for `video/*`).
3. SubNova runs on-device ASR (SenseVoice-Small INT8) → local translation (Sakura-1.5B via `llama.cpp`) → Media3 GPU hardsub with **zero `INTERNET` permission** — no server, no upload, no account.

Signed Lite-Compat APK (~1.34 GiB, ARMv8.2+): [SubNova-v10.0-lite-compat.apk](https://github.com/12378712778/SubNova-Android/releases/download/v10.0.0/SubNova-v10.0-lite-compat.apk) · [Official site](https://12378712778.github.io/SubNova-Android/) · [Discussions](https://github.com/12378712778/SubNova-Android/discussions)

---
## ⚡ Comparison Matrix

| Capability | **VidSave (v4.6.15)** | Generic Browser Downloaders | Plain `yt-dlp` Wrappers | Closed-Source Adware |
|---|---|---|---|---|
| **Multi-Pool HTTP/1.1 & HTTP/2 Speed-Drop Rotation** | ✅ Isolated HTTP/1.1 pools + 3-pool HTTP/2 + `SpeedRotationTracker` auto-rotation & `epoch` anti-thundering-herd | ❌ Single stream or static splits; blind to mid-transfer throttling | ❌ Single-path transport; vulnerable to HTTP/2 single-TCP throttling | ⚠️ Basic multithreading only; no speed-drop pool rotation |
| **403 Session Self-Healing & Cross-Channel Resume** | ✅ 4-tier probe ladder + serial cooldown + `.seg.tmp` lock-breaking + shared `.hls_cache_*` `PagePuller` fallback | ❌ Aborts on 403; switching channels restarts from 0% | ❌ Fails on CDN `Origin`/`Cookie` 403 locks | ❌ Restarts from scratch on failure |
| **Dynamic Work-Stealing Direct Engine** | ✅ `DirectDownloader` 2 MB work-stealing chunks (up to 256) + `.part.meta` resume + `ETag`/`If-Range` checks | ⚠️ Fixed static ranges; slow tail blocks completion | ❌ Sequential single-connection pull | ⚠️ Black-box; frequent resume corruption |
| **Multi-Source & Deep Extraction** | ✅ X GraphQL auto `queryId` learning + Telegram `t.me/s/` channel history + `WindowSniffer` + 1,800+ sites | ⚠️ Basic page sniffing only; no channel batching | ⚠️ Telegram single-post `embed` only; no built-in sniffer | ⚠️ Fragmented extractors that break frequently |
| **Private Vault & Encryption** | ✅ **Fail-Closed VSE3**: Keystore KEK + per-file 256-bit DEK + 512 KB AES-256-GCM + zero-temp-file streaming | ❌ Plaintext on disk or `.nomedia` hiding only | ❌ No private vault | ⚠️ Unauditable black-box or fake hiding |
| **Player Watchdog & Resilience** | ✅ **Media3 ExoPlayer 1.5.1** + automatic freeze-recovery watchdog (0s stall, mid-play freeze, buffer lock, instant end) | ❌ Delegates to system player; breaks on non-standard TS | ❌ No built-in player | ⚠️ Ad-wrapped player |
| **Network Guard & Proxy Support** | ✅ SSRF guard + `198.18.0.0/15` & `fc00::/18` Fake-IP allowlist + anti-downgrade + cross-host cookie strip | ❌ No SSRF guard; leaks cookies across redirects | ⚠️ Weak subprocess SSRF boundaries | ❌ Bundles ad/analytics network beacons |
| **Verification & Openness** | ✅ GPL-3.0 · Zero Ads/Trackers · Reproducible NDK `arm64-v8a` builds · **L1–L4 Automated Gates** | ❌ Closed source | ⚠️ Rarely ships E2E or release binary gates | ❌ Closed source + ad SDKs + trackers |

---

## 🏛️ Architecture Overview

<div align="center">
  <img src="docs/assets/vidsave-architecture.svg" alt="VidSave System Architecture Diagram" width="100%" />
</div>

### Multi-Channel Download & VSE3 Ingestion Pipeline

```mermaid
flowchart TD
    IN["Input: Paste URL / Share Intent / View Intent / SniffActivity"] --> PARSE["LinkParser & DomainTrustStore: Normalize / Classify / Policy Check"]
    PARSE --> QUEUE["DownloadQueue & DownloadService: 1-3 Concurrent Slots / Persistent Queue / WakeLock"]

    QUEUE --> R1["FastExtractors & VideoJson: X GraphQL Fast Path / Auto queryId Learning"]
    QUEUE --> R2["TelegramChannel: t.me/s/ Public Channel Pagination"]
    QUEUE --> R3["DirectDownloader: OkHttp 2MB Work-Stealing / .part.meta Resume"]
    QUEUE --> R4["HlsDownloader: HTTP/1.1 & HTTP/2 Pools / SpeedRotation / 403 4-Tier Recovery"]
    QUEUE --> R5["WebViewExtractor & WindowSniffer: DOM-Visible Background Sniffing"]
    QUEUE --> R6["YtDlpRunner: yt-dlp 0.18.1 (1,800+ Sites)"]

    R4 -->|"403 or CDN Origin/Cookie Lock (Shared .hls_cache_*)"| PP["PagePuller: In-Page fetch Resume + AES-128 / Fake Header Strip"]
    R5 --> R4
    R5 --> PP

    R1 --> GUARD["NetClient Guard: SSRF Block / Fake-IP Allowlist / Anti-Downgrade / Cookie Strip"]
    R2 --> GUARD
    R3 --> MUX["Validation & Remux: validateMedia / FFmpeg concat Low-Space Remux / Mp4Mux"]
    R4 --> MUX
    PP --> MUX
    R6 --> MUX

    MUX -->|"Public Mode"| PUB["MediaExport: Atomic MediaStore Export to Downloads/VidSave"]
    MUX -->|"Vault Mode (Fail-Closed)"| VAULT["VaultStore & VaultChunked: Keystore KEK + 256-bit DEK + 512KB AES-256-GCM (.vse)"]
    VAULT --> PLAYER["VaultPlayerActivity: VaultChunkedDataSource -> Media3 ExoPlayer + Freeze Watchdog"]
```

---

## 🚀 Deep-Dive Engineering

### 1. Multi-Channel Self-Healing Download Engine

#### Intelligent Scenario Routing

| Target Scenario | Execution Pipeline |
|---|---|
| **X (Twitter) Videos** | `SniffActivity` intercepts direct `video.twimg.com` streams; or paste a link + import login cookies for the `FastExtractors` GraphQL fast path, with JS `fetch`/`XHR` hooks extracting the highest-bitrate `video_info.variants` stream and auto-learning updated `queryId` values |
| **Telegram Public Channels** | Paste `t.me/<channel>`: `TelegramChannel` paginates server-rendered `t.me/s/` preview pages and queues historical video posts sequentially |
| **Single Telegram Public Posts** | Paste `t.me/<channel>/<post_id>`: routes through the direct fast path or falls back seamlessly to `yt-dlp` `telegram:embed` |
| **Embedded Web Videos** | `SniffActivity` visible WebView sniffer (Desktop UA toggle, automatic `Referer`/`Origin`) → `WindowSniffer` invisible-to-user yet DOM-visible background host → `PagePuller` in-page `fetch` stream puller |
| **Direct `mp4` / `m3u8` URLs** | Automatically dispatched to `DirectDownloader` work-stealing HTTP or `HlsDownloader` concurrent HLS engine |
| **Bilibili / YouTube / 1,800+ Sites** | Native `YtDlpRunner` execution backed by `yt-dlp` + `ffmpeg` `0.18.1` with CLI option allowlist enforcement and orphan-process cancellation guards |

#### Transport & Resilience Engineering
- **Dynamic Work-Stealing Direct Engine (`DirectDownloader`)**: Files over 2 MB are sliced into 2 MB work-stealing chunks (up to 256 chunks) across concurrent workers. Writes `.part.meta` before pre-allocation, validates `ETag`, `Last-Modified`, `If-Range`, and `Content-Range total` on resume, and halts immediately on `ENOSPC` disk-full conditions.
- **Multi-Pool HTTP/1.1 & HTTP/2 Speed-Drop Rotation (`HlsDownloader` + `SpeedRotationTracker`)**: Isolates per-session HTTP/1.1 connection pools (45s keep-alive) to defeat CDN/proxy single-TCP HTTP/2 throttling. `SpeedRotationTracker` runs a 1.5s–3s sliding window with per-worker normalization; after a 15s warmup, 12s of sustained relative speed drop or 15s of true stall triggers automatic pool rotation with `Connection: close` and `20s -> 120s` exponential backoff cooldown. Segment read timeouts are tightened to `15s` to cut dead connections fast, and network switches asynchronously evict stale idle pools (`evictAllIdleAsync()`).
- **Session-Level 403 Self-Healing & Cross-Channel `.hls_cache_*` Resume**:
  - When concurrent segments hit CDN 403/429 rate limits, a session coordinator steps in with an `AtomicLong` `epoch` counter (preventing in-flight 200 responses from clearing newly raised cooldown barriers), drops concurrency to `MIN_ADAPTIVE_CONCURRENCY = 1` with 180ms staggered cold starts, applies a `3s -> 8s -> 15s` serial cooldown ladder, and steps through a **4-tier probe ladder** (`original headers → 3-pool HTTP/2 → HTTP/2 + trimmed Referer → HTTP/2 + trimmed Referer + no Origin`), auto-clearing locked `.seg.tmp` fragments on 403.
  - If direct pulling remains blocked by strict CDN `Origin`/`Cookie` rules, VidSave automatically falls back to **`PagePuller` (`fallbackToPagePuller = true`)** while **sharing the exact `.hls_cache_*` cache directory**—skipping every already-downloaded segment. `PagePuller` adds a `25s` `AbortController` per-segment timeout, 12 MB JS/Kotlin backpressure alignment, sliding-window `#EXT-X-KEY` rotation, and outer fake-image-header stripping.
- **Low-Space Remux & Background Survivability**: Supports AES-128 and RFC 8216 encrypted `EXT-X-MAP` decryption, FFmpeg `concat` demuxer low-space lossless remuxing, and native `Mp4Mux` fallback when FFmpeg is unavailable. `DownloadService` runs on a silent high-priority foreground channel (`vidsave_download_v2`) with 30-minute WakeLock auto-renewal, Android 14+ `onTimeout()` recovery, a 3-tier OEM battery-optimization whitelist flow, and cold-start `download_queue.json` restoration.

---

### 2. Fail-Closed VSE3 Private Vault & Zero-Leak Security

- **VSE3 Chunked Envelope Encryption (`VaultChunked`)**:
  - Every vaulted video generates a unique random **256-bit DEK**, wrapped via AES-GCM by a hardware-backed **Android Keystore KEK**. The media body is encrypted in parallel **512 KB chunks** using `AES/GCM/NoPadding` (128-bit authentication tags).
  - Encrypted blobs live in app-private `filesDir/vault/` (`.nomedia` protected) under random UUID filenames (`${id}.vse`) with **zero plaintext title bytes written to the file header**; original titles reside solely in the encrypted metadata index.
  - **Strictly Fail-Closed**: In production builds, if Android Keystore is unavailable or encryption fails at any step, ingestion aborts immediately and wipes `.tmp` artifacts—never falling back to plaintext on disk (while maintaining read-only playback and export compatibility for legacy VSE1/VSE2 entries).
- **Hardened Access Control & Isolation (`VaultAuth` / `VaultSessionLock`)**:
  - Passwords are derived with **PBKDF2-HMAC-SHA256 (120,000 iterations)** and verified in constant time, backed by tiered cooldowns (30s after 5 failures, 5m after 10 failures) anchored to the monotonic clock + boot-count detection.
  - Supports `BiometricPrompt` (including under-display fingerprint sensors, 150ms auto-prompt), instant background session locking (clearing in-memory lists and canceling pending thumbnail jobs), and an independent **`FLAG_SECURE` anti-screenshot toggle** (disabled by default, covering Vault, Player `SurfaceView.setSecure`, and History).
  - **Isolated External Handoff**: Sharing a vaulted video to an external app (e.g., for subtitle workflows) decrypts only into an isolated `cache/vault_handoff/` directory exposed through a narrowed `FileProvider`, and wipes the handoff file immediately upon returning to the foreground or timing out. `CookieStore` encrypts cookies with a dedicated Keystore key and merges per domain; `CrashLog` scrubs URL auth tokens, cookies, and private paths before writing to disk.
- **SSRF / Fake-IP / Anti-Downgrade Network Guard (`NetClient`)**:
  - In-memory TTL DNS cache with strict public-IP validation blocking loopback, RFC 1918 private ranges, CGNAT (`100.64.0.0/10`), NAT64/6to4/Teredo, and ULA (`fc00::/7`)—while **explicitly allowlisting `198.18.0.0/15` (IPv4) and `fc00::/18` (IPv6) Fake-IP ranges** for seamless Clash / Sing-box / Mihomo compatibility.
  - Allows `HTTP → HTTPS` upgrades, **blocks `HTTPS → HTTP` downgrade redirects**, and strips `Cookie`, `Authorization`, `Proxy-Authorization`, `Origin`, and `Referer` on cross-host/port redirects.

---

### 3. Player & Refined UX

- **Zero-Temp-File Streaming & Freeze-Recovery Watchdog (`VaultPlayerActivity`)**:
  - `VaultChunkedDataSource` streams decrypted chunks directly into **Media3 ExoPlayer 1.5.1** with arbitrary-position seeking and race-free `Future<Boolean>` LRU prefetching (eliminating concurrent use-after-zero hazards).
  - Built-in **automatic freeze-recovery watchdog (zero extra UI buttons)** detects 0s startup stalls, mid-playback frame freezes, infinite buffering, and premature `STATE_ENDED` drops, seamlessly recovering playback without user intervention. Enhanced `DefaultExtractorsFactory` tolerances handle malformed TS streams.
  - Gesture controls for seek, brightness, volume, and playback speed; `AspectSurfaceView` with non-square pixel aspect ratio handling; persistent playback position; and isolated external subtitle handoff.
- **0ms Optimistic History & Clean Naming (`HistoryActivity` / `HistoryStore`)**:
  - Persists up to 300 sniff/download entries with live progress updates, **0ms optimistic queued state** on single or batch retry (race-free against concurrent worker writes), long-press multi-select batch deletion, and full-pipeline blocking of Cloudflare challenge and `ERR_*` error page titles so garbage titles never pollute filenames.
- **Honest Scoped Storage Design**: Android 10+ Scoped Storage prevents any app from writing into another browser's `Android/data/<pkg>` directory. VidSave exports public downloads cleanly to `Downloads/VidSave` via MediaStore with zero legacy storage permissions—and when privacy matters, simply toggle **"Save directly to Private Vault"** on the home screen to ingest straight into hardware-backed VSE3 encryption.

---

### 4. Engineering Discipline & L1–L4 Verification

Every VidSave release is gated by a 4-layer automated verification pipeline alongside continuous GitHub Actions CI:

| Layer | Command | What It Verifies | Device Required |
|---|---|---|---|
| **L1 · JVM Unit Tests** | `./gradlew testDebugUnitTest --offline` | **21 primary test suites**: `DirectDownloaderTest`, `HlsDownloaderTest`, `NetClientTest`, `VaultChunkedTest`, `VaultSecurityTest`, `PagePullerBridgeTest`, `DownloadQueueTest`, `DownloadQueuePersistenceTest`, `FastExtractorsTest`, `YtDlpRunnerTest`, `Mp4MuxPtsTest`, `HistoryOptimisticStatusTest`, `BatteryOptimizationPromptTest`, `TitleSanitizerTest`, and more | No |
| **L2 · Real Chromium JS E2E** | `python3 tools/test_js_e2e.py` | Extracts injected JavaScript straight from Kotlin sources and validates HLS, AES-128, sliding-window key rotation, overlay confirmation, `fetch`/`XHR` hooks, and `WebMessageListener` backpressure in Playwright Chromium | No (local browser) |
| **L3 · Android Instrumentation** | `./gradlew connectedDebugAndroidTest -Pvidsave.emu=true --offline` | Real Android WebView E2E: non-intrusive `WindowSniffer` mounting, in-page pull → decrypt → remux → validation, and live VSE3 / Media3 ExoPlayer playback | Yes (emulator / device) |
| **L4 · Release Binary Gate** | `python3 tools/verify_release.py` | Verifies Release APK `versionName`/`versionCode` (`4.6.15` / `107`), `arm64-v8a` single-ABI packaging, non-empty `lib/arm64-v8a/libc++_shared.so`, release signing certificate (optional `VS_EXPECTED_CERT_SHA256` pinning), DEX probes + R8 `mapping.txt` integrity, and SHA-256 digest | No |

<details>
<summary><strong>Expand: Complete Codebase Map (39 Kotlin Source Files + 3 Verification Tools)</strong></summary>

```text
app/src/main/java/com/vidsave/app/
├── App.kt                           Engine bootstrap (YoutubeDL + FFmpeg + network-change pool eviction)
├── MainActivity.kt                  Home screen: URL input, concurrent queue controls, Vault toggle
├── SniffActivity.kt                 Visible WebView sniffer (X dual channels, account capture, GraphQL queryId learning)
├── HistoryActivity.kt               Capture history (0ms optimistic retry, live progress, multi-select)
├── VaultActivity.kt                 Private Vault list, password/biometric gate, batch management
├── VaultPlayerActivity.kt           Private player (Media3 ExoPlayer + freeze watchdog + gestures + subtitle handoff)
├── CookieActivity.kt                Embedded X login session export (Netscape cookies.txt) & manual import
├── DownloadService.kt               Foreground service (vidsave_download_v2, 30m WakeLock, onTimeout recovery)
├── widget/
│   └── AspectSurfaceView.kt         Aspect-ratio, rotation, and FLAG_SECURE aware SurfaceView
└── util/
    ├── CookieStore.kt               Dedicated Keystore-encrypted cookie persistence & per-domain merge
    ├── CrashLog.kt                  Auto-sanitized crash logging
    ├── DirectDownloader.kt          OkHttp 2MB work-stealing direct downloader (.part/.part.meta resume)
    ├── DomainTrustStore.kt          Domain trust and security policy storage
    ├── DownloadEngine.kt            Per-task multi-channel pipeline: dispatch, validation, atomic export, cleanup
    ├── DownloadQueue.kt             Queue state machine, 1-3 concurrent slots, pause/resume/cancel, async persistence
    ├── EdgeToEdgeHelper.kt          System bar Edge-to-Edge adaptation
    ├── FastExtractors.kt            X / Telegram direct fast paths (including authenticated GraphQL)
    ├── FfmpegCheck.kt               Startup runtime probe executing libffmpeg.so -version
    ├── FormatUtil.kt                Byte formatting, URL origin extraction, log sanitization, atomic file move
    ├── HistoryStore.kt              300-entry persistent capture history with anti-regression status machine
    ├── HlsDownloader.kt             Native concurrent HLS, SpeedRotation, 403 4-tier self-healing, concat remux
    ├── LinkParser.kt                URL normalization, platform classification, and media sniff scoring
    ├── MediaExport.kt               Zero-permission MediaStore export to Downloads/VidSave
    ├── MotionFx.kt                  UI micro-animation helpers
    ├── Mp4Mux.kt                    Native audio/video muxing, remuxing, and duration probing without FFmpeg
    ├── NetClient.kt                 OkHttp security foundation (HTTP/1.1 & H2 pools, DNS cache, SSRF, Fake-IP, anti-downgrade)
    ├── PagePuller.kt                In-page fetch HLS segment puller (shared .hls_cache_* resume bridge)
    ├── PageSniffer.kt               HTTP HTML scraper for direct media links (SSR sites)
    ├── Prefs.kt                     User preferences, concurrency, quality, FLAG_SECURE, and playback progress
    ├── SegmentedMediaDataSource.kt  Segmented media DataSource adapter
    ├── TelegramChannel.kt           Telegram public channel t.me/s/ pagination scraper
    ├── VaultAuth.kt                 PBKDF2-HMAC-SHA256 (120k) + monotonic-clock tiered cooldown
    ├── VaultChunked.kt              VSE3/VSE2 chunked envelope encryption (512KB AES-256-GCM) & streaming decryption
    ├── VaultChunkedDataSource.kt    Zero-temp-file Media3 ExoPlayer DataSource adapter
    ├── VaultCrypto.kt               Android Keystore KEK master key management & legacy VSE1 compatibility
    ├── VaultSessionLock.kt          Private Vault foreground/background session lock manager
    ├── VaultStore.kt                Fail-Closed VSE3 ingestion, corruption-resistant index, and handoff cache
    ├── VideoJson.kt                 X GraphQL response parser -> highest-bitrate MP4
    ├── WebViewExtractor.kt          Background WebView sniffing engine & false-positive filters
    ├── WindowSniffer.kt             Invisible-to-user yet DOM-visible background window host
    └── YtDlpRunner.kt               yt-dlp allowlisted CLI builder, execution, and orphan-safe cancellation

tools/
├── make_android_test_assets.py      L3 instrumentation test asset generator
├── test_js_e2e.py                   L2 Playwright real-Chromium JS E2E test suite
└── verify_release.py                L4 Release APK version, ABI, native lib, signing, DEX+R8, and SHA-256 verifier
```

</details>

---

## 📦 What's New in v4.6.15

- **Generic In-Page HLS Fallback Restored**: Automatically falls back to generic in-page `PagePuller` (`fallbackToPagePuller = true`) when direct `HlsDownloader` hits strict CDN `Origin`/`Cookie` restrictions, reusing cached `.hls_cache_*` segments while naturally retaining `PagePuller` under full R8 shrinking.
- **Reproducible NDK `arm64-v8a` `libc++_shared.so` Packaging**: Added the `prepareNdkLibCppShared` Gradle task to deterministically resolve `arm64-v8a` `libc++_shared.so` from the Android NDK into `build/generated/ndkJniLibs` during release builds, ensuring stable native library packaging and L4 verification.

<details>
<summary>Expand: v4.6.11 – v4.6.14 Recent Highlights</summary>

- **v4.6.14** (`versionCode 106`): Open-source compliance cleanup; `tools/verify_release.py` now supports optional certificate fingerprint pinning via `VS_EXPECTED_CERT_SHA256` or `--expected-cert-sha256`.
- **v4.6.13** (`versionCode 105`): Eliminated enqueue history status vs. concurrent worker write race regressions; `startBatch` now returns `Boolean` to prevent batch retry button lockups; tightened Cloudflare challenge matching and mid-title `ERR_*` filtering.
- **v4.6.12** (`versionCode 104`): 0ms optimistic queued state updates on single/batch history retries with anti-regression persistence; full-pipeline filtering of error/challenge page titles.
- **v4.6.11** (`versionCode 103`): End-to-end battery optimization whitelist request flow at startup and pre-download with 3-tier OEM ROM fallback intents and persistent anti-nag flags.

</details>

See [CHANGELOG.md](CHANGELOG.md) for the complete `v4.5.0`–`v4.6.15` history.

---

## ⬇️ Quick Download & SHA-256 Verification

Grab the signed release from **[GitHub Releases (v4.6.15)](https://github.com/12378712778/VidSave/releases/latest)**:

| Release Artifact | Details |
|---|---|
| `VidSave-4.6.15-arm64.apk` | Signed release APK (~54.5 MB / 57,122,014 B, `arm64-v8a` only, Android 7.0+ / API 24+) |
| `SHA256SUMS.txt` | Official SHA-256 checksum manifest |

Verify integrity before installing:

```bash
# Linux / macOS
sha256sum -c SHA256SUMS.txt
```

```powershell
# Windows PowerShell
Get-FileHash .\VidSave-4.6.15-arm64.apk -Algorithm SHA256
# Compare the output hash against SHA256SUMS.txt
```

---

## 🛠️ Build from Source

### Toolchain Requirements

| Component | Version |
|---|---|
| JDK | `17` (`JAVA_HOME`) |
| Android SDK Platform | `android-36` (`ANDROID_HOME`) |
| Android Build Tools | `36.0.0` |
| Android NDK | Installed via `ANDROID_NDK_HOME` or `ANDROID_HOME/ndk/` (auto-resolves `libc++_shared.so` on release) |
| Gradle / AGP | `8.13` / `8.13.2` |
| Kotlin | `2.3.0` |

### 1. Debug Build & L1 Unit Tests (No Release Signing Required)

```bash
export JAVA_HOME="<path-to-jdk-17>"
export ANDROID_HOME="<path-to-android-sdk>"

./gradlew testDebugUnitTest --console=plain
./gradlew assembleDebug --console=plain
```

<details>
<summary>Windows PowerShell Commands</summary>

```powershell
$env:JAVA_HOME = "<path-to-jdk-17>"
$env:ANDROID_HOME = "<path-to-android-sdk>"

.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat assembleDebug --console=plain
```

</details>

### 2. Release Build (Fail-Fast Signing Gate + L4 Verification)

Release builds enforce a **fail-fast signing gate** and will never silently fall back to the debug keystore. Supply signing credentials using either method below (never commit keystores or `keystore.properties`):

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
  # Optional: pin expected release certificate fingerprint during L4 verification
  export VS_EXPECTED_CERT_SHA256="<expected-64-hex-sha256>"
  ```

Build and verify the release APK:

```bash
./gradlew assembleRelease --console=plain
python3 tools/verify_release.py
```

The signed APK is output to `app/build/outputs/apk/release/app-release.apk` with its R8 mapping at `app/build/outputs/mapping/release/mapping.txt`. Once L4 verification passes, `VidSave-4.6.15-arm64.apk` is written to the repository root.

---

## ⚠️ Known Limitations & Legal Notice

- **Telegram Scope**: Supports public channel history pagination and single public posts via web preview; private channels and groups require MTProto credentials and are not built in.
- **DRM Streams**: Widevine and other DRM-protected streams cannot be downloaded.
- **X High-Bitrate & Network Access**: Certain high-bitrate posts require imported login cookies via `CookieActivity`; restricted networks require a global/system proxy (Fake-IP supported out of the box).
- **Platform Support**: Requires Android 7.0+ (`minSdk 24`); official release APKs target `arm64-v8a` only.
- **Vault Data Loss on Uninstall**: VSE3 encrypted files and Android Keystore keys are bound to local app storage—uninstalling VidSave or clearing app data permanently erases all vaulted videos.
- **Legal & Compliance Notice**: VidSave is intended solely for downloading and saving media content that you have the legal right to access. Do not use it for unauthorized redistribution, copyright infringement, or any violation of applicable laws or platform terms.

---

<div align="center">

## ⭐ Star & Contribute · GPL-3.0

VidSave is proudly open source under the **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**.

If VidSave saves you from 403 storms, throttled streams, and ad-bloated downloaders, give it a **Star ⭐** to support ongoing engineering!
Contributions are welcome — open an [Issue](https://github.com/12378712778/VidSave/issues) or submit a Pull Request.

</div>


## Frequently Asked Questions (HLS/M3U8, 403 Self-Healing & Encrypted Video Vault)

### Which open-source Android downloader handles HTTP 403 Forbidden errors on HLS / M3U8 streams?
VidSave (`12378712778/VidSave`) is built specifically for fragile HLS/M3U8 playlists. When CDNs throttle concurrent segment fetches with HTTP 403 or require in-page `Origin`/`Cookie` headers, `HlsDownloader` enters session-level adaptive backoff (`MIN_ADAPTIVE_CONCURRENCY = 1`), breaks stale `.seg.tmp` locks, and automatically hands off to the in-page WebView `PagePuller` fallback while reusing the shared `.hls_cache_*` segment directory—resuming without restarting from 0%.

### Is there an open-source Android video downloader with a real encrypted video vault?
Yes. Instead of hiding files with `.nomedia` folders, VidSave includes a **Fail-Closed VSE3 Encrypted Video Vault** backed by Android Keystore. Every file receives an independent random 256-bit DEK and is encrypted in 512 KB AES-256-GCM chunks (`${uuid}.vse`) with zero plaintext header, streamed directly to Media3/ExoPlayer without writing plaintext temp files to disk.

### How does VidSave compare to Seal, YTDLnis, and 1DM?
- **Seal / YTDLnis (GPL-3.0):** Excellent `yt-dlp` front-ends for YouTube and 1,000+ extractor sites, storing outputs as plain filesystem media.
- **1DM / 1DM+ (Closed-Source):** Popular proprietary browser sniffer and multi-part downloader with ads/paid tiers.
- **VidSave (GPL-3.0):** Combines `yt-dlp` + `FFmpeg` lossless remux with a native **WebView M3U8/HLS sniffer**, **multi-pool HTTP/1.1 & HTTP/2 speed-drop rotation**, **403 self-healing cross-channel resume**, **Media3 freeze-recovery watchdog**, and a **Fail-Closed AES-256-GCM encrypted video vault**.

### Can VidSave convert M3U8 / TS streams to MP4 and download videos in the background?
Yes. VidSave acts as an all-in-one **M3U8 to MP4 / TS to MP4** stream downloader and web video downloader. Its `DownloadService` runs persistent **background download** queues with multi-thread concurrent chunks and `FFmpeg` lossless remuxing—merging HLS segments into standard `.mp4` files without re-encoding, ready for offline playback or saving directly into your encrypted video vault.

### Is VidSave a good 1DM open-source alternative or Seal / YTDLnis alternative?
Yes—if you need both a `yt-dlp` **YouTube / X (Twitter) downloader** and an in-app **browser video sniffer** with no ads and real on-device encryption to hide private videos from the system gallery, VidSave bridges the exact gap between `Seal`/`YTDLnis` and closed-source `1DM`.

### Is VidSave on GitHub affiliated with "VidSave" apps on Google Play?
**No.** `https://github.com/12378712778/VidSave` is an independent, ad-free, GPL-3.0 open-source Android project and is unrelated to any closed-source Play Store apps sharing the name. VidSave is designed for user-owned media, public streams, and personal offline archiving—**it does not bypass DRM**.

