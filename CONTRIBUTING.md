# Contributing to VidSave

Thank you for your interest in contributing to VidSave. This guide covers local environment setup, reproducible NDK packaging, unit testing, and the L1–L4 release verification workflow so your changes land cleanly on the first review.

## Prerequisites & Toolchain

| Requirement | Version / Details |
| --- | --- |
| **JDK** | JDK 17 (Temurin recommended; matches CI and `JvmTarget.JVM_17`) |
| **Android Gradle Plugin** | `8.13.2` (managed via Gradle wrapper `./gradlew`) |
| **Kotlin** | `2.3.0` (`kotlin.code.style=official`) |
| **Android SDK** | `compileSdk = 36`, `targetSdk = 36`, `minSdk = 24`, plus `build-tools` (for `apksigner`) |
| **Android NDK** | Required for Release builds (`prepareNdkLibCppShared` extracts `arm64-v8a/libc++_shared.so`) |
| **Python** | Python 3.10+ (for `tools/verify_release.py` and `tools/test_js_e2e.py`) |

## Reproducible Build & NDK `prepareNdkLibCppShared`

VidSave ships `youtubedl-android` (`library` + `ffmpeg` `0.18.1`) with `useLegacyPackaging = true` and strictly targets `arm64-v8a` for release APKs. To guarantee reproducible packaging of `lib/arm64-v8a/libc++_shared.so` without checking binary blobs into Git, `app/build.gradle.kts` registers the `prepareNdkLibCppShared` task and hooks it into all `merge*JniLibFolders` tasks.

### How `prepareNdkLibCppShared` Resolves the NDK

The task searches for `toolchains/llvm/prebuilt/*/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so` in the following deterministic order:

1. `ANDROID_NDK_HOME` environment variable
2. `ANDROID_NDK_ROOT` environment variable
3. `ndk.dir` in root `local.properties`
4. Highest semantic version under `<SDK>/ndk/` using `ANDROID_HOME`, `ANDROID_SDK_ROOT`, or `sdk.dir` in `local.properties`

When found, it copies `libc++_shared.so` into `app/build/generated/ndkJniLibs/arm64-v8a/libc++_shared.so` (wired into `main.jniLibs`).

- **Debug builds:** If no NDK is installed locally, `prepareNdkLibCppShared` logs a warning and skips copying so contributors can compile and run JVM unit tests without downloading the NDK.
- **Release builds:** Missing `libc++_shared.so` causes a **fail-fast `GradleException`** to prevent shipping a broken binary.

## Building Locally

```bash
# Make Gradle wrapper executable (Linux/macOS)
chmod +x gradlew

# 1. Debug APK (arm64-v8a — matches release ABI)
./gradlew assembleDebug --console=plain

# 2. Debug APK for local x86_64 Android Emulator (never leaks into release)
./gradlew assembleDebug -Pvidsave.emu=true --console=plain

# 3. Release APK (requires formal signing configuration — fail-fast if missing)
./gradlew assembleRelease --console=plain
```

### Release Signing Configuration

Release packaging tasks (`assembleRelease`, `bundleRelease`, `packageRelease`, `signRelease`, `installRelease`, `publishRelease`) refuse to fall back to the debug keystore. Provide signing credentials via either:

- A git-ignored `keystore.properties` in the repository root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`), **or**
- Environment variables: `VS_STORE_FILE`, `VS_STORE_PASSWORD`, `VS_KEY_ALIAS`, `VS_KEY_PASSWORD`.

> Non-signing release verification tasks (`lintRelease`, `lintVital*`, `compileRelease*`) run without signing credentials.

## Testing & Verification Pipeline (L1–L4)

VidSave enforces a four-level verification hierarchy:

### L1: JVM Unit Tests (Required for Every PR)

Runs JUnit 4, Robolectric `4.14.1` (with real resources/manifest), and OkHttp `MockWebServer` across 21 test suites (`NetClientTest`, `HlsDownloaderTest`, `DirectDownloaderTest`, `PagePullerBridgeTest`, `VaultChunkedTest`, `VaultSecurityTest`, `StoresTest`, `YtDlpRunnerTest`, etc.):

```bash
./gradlew testDebugUnitTest --console=plain
```

To run a single test class during development:

```bash
./gradlew testDebugUnitTest --tests "com.vidsave.app.HlsDownloaderTest" --console=plain
```

### L2: Static Analysis & JS Bridge E2E

```bash
# Android Lint (abortOnError = true, checkReleaseBuilds = true)
./gradlew lintRelease --console=plain

# WebView / PagePuller JS bridge end-to-end verification
python3 tools/test_js_e2e.py
```

### L3: On-Device / Emulator Instrumentation

```bash
./gradlew connectedDebugAndroidTest -Pvidsave.emu=true
```

### L4: Byte-Level Release APK Verification (`tools/verify_release.py`)

Before publishing or after modifying build/R8/native/core-engine code, run the L4 binary gate against the built Release APK:

```bash
python3 tools/verify_release.py
```

Optional flags and environment variables:

```bash
# Pin expected signing certificate SHA-256 fingerprint (or set VS_EXPECTED_CERT_SHA256)
python3 tools/verify_release.py 4.6.15 \
  --mapping app/build/outputs/mapping/release/mapping.txt \
  --expected-cert-sha256 <SHA256_HEX>
```

`tools/verify_release.py` verifies every release artifact byte-for-byte:

1. **Metadata parity:** `output-metadata.json` `versionCode` and `versionName` match `app/build.gradle.kts`.
2. **ABI & NDK gate:** `lib/` contains **only** `arm64-v8a` (rejects `x86_64` / `armeabi-v7a`) and includes a non-empty `lib/arm64-v8a/libc++_shared.so`.
3. **Fail-closed signature check:** Runs `apksigner verify --verbose --print-certs` (fails if `apksigner` is missing) and optionally enforces SHA-256 certificate pinning.
4. **R8 mapping & DEX probes:** Reads `app/build/outputs/mapping/release/mapping.txt` to verify all 6 core classes (`DownloadService`, `DownloadEngine`, `HlsDownloader`, `FastExtractors`, `VaultChunked`, `VaultChunkedDataSource`) exist in `classes*.dex`, plus 20 critical runtime string probes.
5. **Verified export:** Computes SHA-256, copies the verified APK to `VidSave-<version>-arm64.apk`, and re-hashes the copy to guarantee bit-for-bit parity.

## Code & Engineering Standards

- **Kotlin & Architecture:** Follow official Kotlin formatting (`kotlin.code.style=official`), use ViewBinding, prefer explicit `CancellationException` propagation in coroutines, and avoid blocking the main thread on network/disk I/O.
- **Security Invariants:**
  - Never bypass `NetClient.CachingDns` or `NetClient.RedirectInterceptor` for external requests.
  - Never fall back to plaintext storage in `VaultStore` / `VaultChunked` when Android Keystore fails.
  - Never weaken `CrashLog.sanitize()` or `CookieStore` `0600` temp-file permissions.
- **R8 Awareness:** Release builds run full R8 shrinking and obfuscation (`isMinifyEnabled = true`, `isShrinkResources = true`). If you add reflection targets, `@JavascriptInterface` methods, or new L4-probed classes, update `app/proguard-rules.pro` and verify with `tools/verify_release.py`.
- **Clean Commits & Zero Leaks:** Never commit `keystore.properties`, `*.jks`, `*.keystore`, `*.p12`, local paths, personal tokens, or non-generic private domains.

## Submitting a Pull Request

1. Fork the repository and create a topic branch from `main`.
2. Implement your change with focused unit tests in `app/src/test/java/com/vidsave/app/`.
3. Verify `./gradlew testDebugUnitTest --console=plain` and `./gradlew assembleDebug --console=plain` pass locally (matching `.github/workflows/ci.yml`).
4. Open a PR using the repository's `.github/PULL_REQUEST_TEMPLATE.md` checklist.
