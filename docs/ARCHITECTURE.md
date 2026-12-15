# VidSave Technical Architecture

> **Scope:** Grounded in VidSave `v4.6.15` (`versionCode 107`, `com.vidsave.app`, Android API 24–36, Kotlin `2.3.0`, OkHttp `4.12.0`, Media3 ExoPlayer `1.5.1`, `youtubedl-android` `0.18.1`).

VidSave is a multi-engine Android video downloader and encrypted local media player engineered to stay fast and reliable under adversarial real-world conditions: CDN per-connection throttling, HTTP 403 anti-bot rate limits, broken/non-standard HLS/TS streams, aggressive Android 14+ background limits, and hostile redirect chains.

## High-Level System Pipeline

```mermaid
flowchart LR
    A["Input: MainActivity / Share Intent / SniffActivity"] --> B["LinkParser & FastExtractors"]
    B --> C["DownloadQueue & DownloadService (Foreground + WakeLock)"]
    C --> D["DownloadEngine (Multi-Channel Router)"]
    D --> E1["DirectDownloader (HTTP/1.1 Work-Stealing)"]
    D --> E2["HlsDownloader (Multi-Pool H1/H2 + 403 Self-Heal)"]
    E2 -. "AUTH_FORBIDDEN + .hls_cache_*" .-> E3["PagePuller (WebView WebMessageListener)"]
    E3 -. "finalizeCachedSegments()" .-> E2
    D --> E4["YtDlpRunner (yt-dlp + FFmpeg 0.18.1)"]
    E1 & E2 & E4 --> F{"Destination"}
    F -- "Public" --> G1["MediaExport (MediaStore Downloads/VidSave)"]
    F -- "Private Vault" --> G2["VaultStore + VaultChunked (VSE3 AES-256-GCM)"]
    G2 --> H["VaultPlayerActivity (Media3 + VaultChunkedDataSource + Watchdog)"]
```

---

## Subsystem 1: Multi-Pool HTTP/1.1 & HTTP/2 Speed Rotation

**Key Classes:** `NetClient`, `HlsDownloader.SpeedRotationTracker`, `HlsDownloader.Http2PoolGroup`, `HlsDownloader.AdaptiveConcurrencyController`, `DirectDownloader`, `App`

### Problem

OkHttp's default `OkHttpClient` multiplexes all concurrent requests to the same host over a single HTTP/2 TCP connection. On many video CDNs and mobile proxies, per-connection rate limiting or TCP congestion-window (`cwnd`) collapse causes aggregate throughput to crater from several MB/s down to tens of KB/s, even when total bandwidth is abundant.

### Design

1. **Per-Session Isolated HTTP/1.1 Pools (`NetClient`):**
   - `NetClient.newHttp1Pool(maxIdle = 32, keepAliveSec = 45L)` and `NetClient.withHttp1Pool(...)` create isolated per-download HTTP/1.1 connection pools while sharing the global `Dispatcher` (`maxRequests = 128`, `maxRequestsPerHost = 32`), `CachingDns`, and `RedirectInterceptor`.
   - Both `HlsDownloader` and `DirectDownloader` use parallel HTTP/1.1 sockets by default, attaching `Connection: close` on retries to force fresh TCP handshakes away from degraded edge nodes.
   - Segment timeouts are tightened to `SEG_CONNECT_TIMEOUT_MS = 12_000L` and `SEG_READ_TIMEOUT_MS = 15_000L` to fail fast on zombie sockets.

2. **3-Slot HTTP/2 Multi-Pool Group (`HlsDownloader.Http2PoolGroup`):**
   - When a session transitions to HTTP/2 (e.g., to preserve browser TLS/H2 fingerprints under 403 pressure), `Http2PoolGroup` maintains `HTTP2_POOL_COUNT = 3` independent `ConnectionPool` + `OkHttpClient` slots (`NetClient.newHttp2Pool(maxIdle = 8, keepAliveSec = 60L)`).
   - Workers shard across pools via `slotFor(workerIdx) = Math.floorMod(workerIdx, size)`.
   - Reads are lock-free via `AtomicReferenceArray`; `rotateSlot(workerIdx)` and `rotateAll()` swap pools atomically under `rotateLock` and evict old pools asynchronously via `NetClient.evictPoolAsync()` (dispatched off the main thread to avoid `NetworkOnMainThreadException`).

3. **Per-Worker Normalized Decay Detection (`HlsDownloader.SpeedRotationTracker`):**
   - Tracks throughput over `WINDOW_SLOT_MS = 1_500L` sliding slots and normalizes speed **per active worker** so natural concurrency drops on tail segments do not trigger false rotations.
   - Ignores initial burst spikes during `WARMUP_MS = 4_000L` and waits until `MIN_DETECT_ELAPSED_MS = 15_000L` before evaluating decay.
   - Triggers pool rotation when either:
     - Relative throughput decays below threshold (`RELATIVE_DROP_CEILING_BPS = 250_000L`) for `RELATIVE_DROP_SUSTAIN_MS = 12_000L`, **or**
     - True stall (`<= TRUE_STALL_BPS = 8_000L`) persists for `TRUE_STALL_SUSTAIN_MS = 15_000L`.
   - Applies exponential rotation cooldown (`INITIAL_COOLDOWN_MS = 20_000L` up to `MAX_COOLDOWN_MS = 120_000L`) to prevent thrashing on genuinely slow cellular links.

4. **Network Switch Eviction (`App.kt`):**
   - `ConnectivityManager.NetworkCallback` monitors active network transitions (with debounce) and invokes `NetClient.evictAllIdleAsync()` to purge stale sockets immediately on Wi-Fi/cellular handoff.

---

## Subsystem 2: 403 Session Self-Healing & PagePuller Cross-Channel `.hls_cache_*` Resume

**Key Classes:** `HlsDownloader.SessionRateLimiter`, `HlsDownloader.AdaptiveConcurrencyController`, `DownloadEngine`, `PagePuller`, `PagePuller.Bridge`, `PagePuller.ResumeCacheSpec`

### Problem

Aggressive CDN WAFs frequently return HTTP `403` or `429` mid-stream when concurrent workers pull HLS segments. Naive retries cause thundering herds, exhaust retry budgets, or drop back to an in-page WebView puller that restarts from segment `0`—creating an unrecoverable resume deadlock.

### Part A: `HlsDownloader.SessionRateLimiter` (Epoch + Serial Gate + Probe Ladder)

- **Monotonic Epoch Anti-Thundering-Herd (`epoch: AtomicLong`):** Every `403` or `429` increments `epoch`. When an in-flight worker from before the rate-limit event completes with `200 OK`, `onSuccess(reqEpoch)` checks `if (epoch.get() != reqEpoch) return false`, preventing stale successes from prematurely clearing a newly erected global cooldown barrier.
- **Tiered Global Cooldown & Serial Gate:** `rateLimitCooldownStepsMs` defaults to `3s → 8s → 15s` (monotonic clock via `System.nanoTime()`). When `needsSerialGate()` is true, workers serialize through `serialGate: Mutex` (`awaitCooldown → probe → state transition`) so only one probe hits the CDN at a time.
- **4-Stage 403 Probe Ladder (`forbiddenProbeStage`):**
  - Stage `0`: Original headers over HTTP/1.1
  - Stage `1`: Switch to `Http2PoolGroup` (`useHttp2Fallback = true`, concurrency soft-capped at `HTTP2_SOFT_MAX_CONCURRENCY = 6`)
  - Stage `2`: HTTP/2 + trimmed `Referer` (`preferTrimmedReferer = true`)
  - Stage `3`: HTTP/2 + trimmed `Referer` + dropped `Origin` (`preferDropOrigin = true`)
  - Once any stage succeeds, the winning header/protocol policy sticks for the rest of the session while resetting the circuit breaker counters.
- **Asymmetric Concurrency Floor & `.seg.tmp` Deadlock Breaking:**
  - Transient timeouts (`onSegThrottle`) step down `-1` to `MIN_THROTTLE_CONCURRENCY = 2`; `403`/`429` drops down to `MIN_ADAPTIVE_CONCURRENCY = 1` (and ramps back to `2` after 2 consecutive successes).
  - If a partial `.seg.tmp` range-resume request receives `403`, the stale fragment is deleted to break range-header rejection deadlocks before advancing the probe stage.

### Part B: Cross-Channel `.hls_cache_*` Resume (`DownloadEngine` ↔ `PagePuller`)

```mermaid
sequenceDiagram
    participant DE as DownloadEngine
    participant HLS as HlsDownloader
    participant DISK as .hls_cache_<digest>/
    participant PP as PagePuller (WebView)

    DE->>HLS: download(playlistUrl)
    HLS->>DISK: Write manifest.meta + seg_0000..seg_0042
    HLS-->>DE: FailInfo(AUTH_FORBIDDEN, cacheDir)
    DE->>HLS: readManifestMeta() & listCompletedSegIndices()
    DE->>PP: pullIntoHlsCache(ResumeCacheSpec)
    Note over PP: Runs inside WebView with real browser TLS/Cookies<br/>Skips completed seg_0000..seg_0042
    PP->>DISK: Atomically write remaining segments via WebMessageListener
    PP-->>DE: CachePullResult(ok = true)
    DE->>HLS: finalizeCachedSegments(cacheDir)
    HLS-->>DE: Remuxed MP4 (FFmpeg concat / Mp4Mux)
```

- **Guardrails:** `DownloadEngine` only triggers cross-channel fallback (`fallbackToPagePuller = true`) when `FailKind` is `AUTH_FORBIDDEN` or network exhaustion—never on `FailKind.SECURITY_BLOCKED` or `FailKind.DISK_FULL`.
- **Origin-Locked IPC & Backpressure (`PagePuller`):**
  - Uses `WebViewCompat.addWebMessageListener` (main-frame + same-site origin check, with automatic rebinding on `http → https` upgrades) and sets `WebView.RENDERER_PRIORITY_IMPORTANT` to resist background throttling.
  - Enforces dual-sided backpressure: JS caps unacked flight at `MAX_UNACKED_SEGS = 8` / `JS_MAX_UNACKED_MSG_BYTES = 36 MB`, aligned with Kotlin's `MSG_QUEUE_CAPACITY = 32` / `MSG_MAX_PENDING_BYTES = 48 MB`.
  - Strips `@-1:-1` byte-range suffixes from `manifest.meta` fingerprints and defers `cacheReset` so valid cached segments are never wiped on fallback.

---

## Subsystem 3: Fail-Closed VSE3 Vault Encryption & Zero-Temp Streaming Playback

**Key Classes:** `VaultCrypto`, `VaultChunked`, `VaultChunked.MediaSource`, `VaultChunkedDataSource`, `VaultStore`, `VaultAuth`, `VaultSessionLock`

### VSE3 Binary Wire Format

| Offset / Field | Size (Bytes) | Description |
| --- | --- | --- |
| `magic` | `4` | ASCII `"VSE3"` (read-only backward compatibility for `"VSE2"` and legacy VSE1) |
| `version` | `1` | `3` |
| `chunkSize` | `4` | Plaintext chunk size (default `CHUNK_SIZE = 512 * 1024` = 512 KB, max 64 MB) |
| `plainSize` | `8` | Original plaintext byte length |
| `nameLen` + `name` | `2 + n` | Always `0` bytes in VSE3 (plaintext titles are stored only in `.vault_index.enc`) |
| `wrappedDekIv` | `12` | GCM IV generated by Keystore KEK when wrapping the DEK |
| `wrappedDekCiphertext` | `48` | `32B` random 256-bit DEK + `16B` GCM authentication tag |
| `fileId` | `16` | Cryptographically random per-file identifier |
| `ivLen` | `1` | Per-chunk IV length (`12`) |
| `iv[0..N-1]` | `N * 12` | Contiguous IV table enabling $O(1)$ random seek calculation |
| `chunks[0..N-1]` | `plainSize + N * 16` | Sequential AES-256-GCM ciphertexts, each followed by its 16-byte GCM tag |

### Cryptographic & Performance Properties

- **Single Keystore IPC Per File:** `VaultCrypto.obtainKey()` caches the `AndroidKeyStore` KEK (`vidsave_vault_v1`). `VaultChunked.createVse3Envelope()` wraps the per-file 256-bit DEK once with AAD `"VSE3" || 3 || fileId` and immediately zeroes `dekBytes`.
- **Parallel User-Space Chunk Encryption:** `encryptParallelV3()` encrypts 512 KB chunks across `min(MAX_PARALLEL_WORKERS = 4, cores, chunkCount)` daemon threads with `ThreadLocal<Cipher>`. Each chunk authenticates `buildChunkAad(fileId, chunkIndex, chunkCount, chunkSize, plainSize)`, cryptographically preventing block reordering, truncation, or cross-file substitution.
- **Zero-Rebuild Media3 Streaming (`VaultChunkedDataSource.Factory`):** ExoPlayer opens and closes `DataSource` instances repeatedly during `moov` probing and seeking. `VaultChunkedDataSource.Factory` shares a single thread-safe `VaultChunked.MediaSource` (holding the unwrapped DEK, LRU plaintext chunk cache, and background prefetch pool) across all `open()` calls until `release()`.
- **Concurrency-Safe Zeroization:** `VaultChunked.MediaSource` copies plaintext bytes into caller buffers strictly inside `cacheLock`, zeroing evicted/replaced cache slots and `close()` buffers via `Arrays.fill(..., 0)`.
- **Fail-Closed Storage & Index Guard:** `VaultStore` aborts ingestion if Keystore is unavailable (never writes plaintext) and guards `.vault_index.enc` (`VSI1`) via `checkIndexWritableLocked()` so a Keystore error or corrupted index never overwrites existing metadata with an empty list.

---

## Subsystem 4: Media3/ExoPlayer Freeze-Recovery Watchdog

**Key Classes:** `VaultPlayerActivity`, `AspectSurfaceView`, `DefaultExtractorsFactory`

### Problem

Scraped web HLS/TS streams frequently contain malformed AAC audio frames, discontinuous audio PTS, or missing IDR markers. In ExoPlayer, a stalled audio renderer freezes the audio-driven master media clock—locking video playback at `00:00`, freezing mid-stream, or triggering a premature `Player.STATE_ENDED` within the first second.

### Design (Zero Additional UI Controls)

1. **Tolerant Extractor Configuration (`VaultPlayerActivity`):**
   - Configures `DefaultExtractorsFactory` with:
     - `DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or FLAG_DETECT_ACCESS_UNITS`
     - `setConstantBitrateSeekingEnabled(true)`
     - `setTsExtractorTimestampSearchBytes(600 * 1024)`

2. **Stuck-Frame Watchdog (`stuckWatchdogRunnable` / `runStuckWatchdog()`):**
   - Runs every `WATCHDOG_INTERVAL_MS = 400L` ms whenever `!audioMutedForStuck && playWhenReady && state != STATE_IDLE && state != STATE_ENDED`.
   - Tracks `lastWatchdogPosMs` against monotonic `SystemClock.elapsedRealtime()`.
   - Triggers automatic recovery under two conditions:
     - **Position Stall:** Playback position remains unchanged (`pos == lastWatchdogPosMs`) while an audio track is selected (`currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)`) for `>= STUCK_RESCUE_THRESHOLD_MS = 1_800L` ms.
     - **Premature End:** `onPlaybackStateChanged(Player.STATE_ENDED)` fires with `hasAudio && dur > 5_000L && pos < 1_000L`.

3. **Seamless Muted Rescue (`rescueStuckAudio()`):**
   - Sets `audioMutedForStuck = true`, stops the watchdog, disables `C.TRACK_TYPE_AUDIO` via `trackSelectionParameters`, seeks back to the stalled position (or `0L` for premature `STATE_ENDED`), resumes playback, and displays a transient toast/hint without blocking the user.

---

## Subsystem 5: Network SSRF, Transition-Mechanism & Anti-Downgrade Defense

**Key Classes:** `NetClient`, `NetClient.CachingDns`, `NetClient.RedirectInterceptor`, `HlsDownloader.SecurityBlockedException`, `CookieStore`, `CrashLog`

### Defense-in-Depth Layers

| Layer | Component | Enforcement |
| --- | --- | --- |
| **1. Pre-DNS Literal Check** | `NetClient.isPrivateOrLocalHost()` & `parseIpv6Bytes()` | Zero-DNS validation blocking `localhost`, `.local`, `0.0.0.0`, `::`, `::1`, RFC 1918, CGNAT, ULA, and obfuscated IPv4 (octal/hex/short-form). |
| **2. DNS Resolution Gate** | `NetClient.CachingDns` | 5-minute TTL, 256-entry LRU cache. Validates **every** resolved `InetAddress` via `isPublicAddress()` before returning to OkHttp—eliminating DNS rebinding TOCTOU. Blocks IPv4-mapped/compatible/translated IPv6, **NAT64** (`64:ff9b::/96`, `64:ff9b:1::/48`), **6to4** (`2002::/16`), and **Teredo** (`2001:0000::/32`). Allowlists proxy Fake-IP (`198.18.0.0/15`, `fc00::/18`). |
| **3. Redirect Enforcement** | `NetClient.RedirectInterceptor` | Replaces OkHttp auto-redirects (max 10 hops). Allows `HTTP → HTTPS` upgrades, blocks `HTTPS → HTTP` downgrades, re-checks public IP on cross-host hops, and strips `Cookie`, `Authorization`, `Proxy-Authorization`, `Origin`, and `Referer` whenever host/port changes. |
| **4. Pipeline Circuit-Break** | `HlsDownloader.SecurityBlockedException` | Immediately halts `DownloadEngine` retries and prevents blind fallback to `PagePuller` or `YtDlpRunner`. |
| **5. Credential & Log Hygiene** | `CookieStore` & `CrashLog` | Dedicated `vidsave_cookie_v1` Keystore key; `0600` temp cookie files deleted in `finally`; `CrashLog.sanitize()` scrubs URL tokens, auth headers, JSON/KV secrets, and `/vault/`/`.vse` paths before disk write. |

---

## Subsystem 6: L1–L4 Release Verification Pipeline

**Key Files:** `app/build.gradle.kts`, `app/proguard-rules.pro`, `.github/workflows/ci.yml`, `tools/test_js_e2e.py`, `tools/verify_release.py`

VidSave treats release packaging as a verifiable engineering pipeline rather than a manual build step:

| Level | Gate | Command / Implementation | What It Proves |
| --- | --- | --- | --- |
| **L1** | JVM Unit & Security Tests | `./gradlew testDebugUnitTest --console=plain` | 21 JUnit 4 + Robolectric `4.14.1` + OkHttp `MockWebServer` suites covering SSRF/NAT64, `SpeedRotationTracker`, `SessionRateLimiter` epoch/403 ladder, `VaultChunked` VSE3 AAD/tamper detection, `CookieStore` key migration, `YtDlpRunner` CLI whitelist, and queue persistence. Runs on every push/PR in GitHub Actions (`.github/workflows/ci.yml`). |
| **L2** | Static Lint & JS Bridge E2E | `./gradlew lintRelease` + `python3 tools/test_js_e2e.py` | Enforces `abortOnError = true`, `checkReleaseBuilds = true`, and verifies `PagePuller` / `WebViewExtractor` `WebMessageListener` JS-to-Kotlin contracts. |
| **L3** | On-Device Instrumentation | `./gradlew connectedDebugAndroidTest` | Real Android Runtime / ExoPlayer / Keystore / Foreground Service validation (`-Pvidsave.emu=true` enables `x86_64` for Debug only). |
| **L4** | Byte-Level Binary Gate | `python3 tools/verify_release.py` | Inspects the signed Release APK byte-for-byte: (1) `output-metadata.json` matches `app/build.gradle.kts`; (2) `lib/` contains **only** `arm64-v8a` and non-empty `lib/arm64-v8a/libc++_shared.so` (reproducibly staged by `prepareNdkLibCppShared`); (3) fail-closed `apksigner verify` + optional `VS_EXPECTED_CERT_SHA256` certificate pinning; (4) R8 `mapping.txt` verifies all 6 core classes (`MAPPING_SYMBOL_PROBES`) are present in `classes*.dex`; (5) 20 runtime feature string probes (`PROBES`) exist in DEX; (6) SHA-256 verified export to `VidSave-<version>-arm64.apk`. |
