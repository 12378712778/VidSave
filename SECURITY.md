# Security Policy

VidSave is built with defense-in-depth engineering across cryptographic storage, network egress, WebView isolation, credential handling, and crash telemetry. This document describes supported versions, how to report vulnerabilities responsibly, and the concrete security controls implemented in the codebase.

## Supported Versions

| Version | Supported | Notes |
| --- | --- | --- |
| `4.6.x` (current: `v4.6.15`) | Yes | Active security hardening, VSE3 envelope encryption, SSRF/NAT64 blocking, independent CookieStore key |
| `4.5.x` | Security fixes only via upgrade | Upgrade to latest `4.6.x` release |
| `< 4.5.0` | No | Legacy storage/network models; upgrade required |

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues, pull requests, or discussions.**

Use GitHub's private vulnerability reporting channel:

- **Preferred Channel:** [Report a Security Advisory privately on GitHub](https://github.com/12378712778/VidSave/security/advisories/new)

### What to Include

1. Affected VidSave version (`versionName` / `versionCode`) and Android API level.
2. Affected component or class (e.g., `VaultChunked`, `NetClient`, `CookieStore`, `PagePuller`, `WebViewExtractor`).
3. Clear reproduction steps or a minimal proof-of-concept (redact any personal cookies, tokens, or private media).
4. Impact assessment (e.g., SSRF bypass, credential leak, cryptographic downgrade, or unauthorized vault access).

### Disclosure Process

- **Acknowledgment:** Within 72 hours of submission.
- **Triage & Remediation:** Confirmed vulnerabilities are prioritized for the next release with regression unit tests (`VaultSecurityTest`, `NetClientTest`, `StoresTest`) and L4 verification checks (`tools/verify_release.py`).
- **Coordinated Disclosure:** Please allow reasonable time to ship a signed patch before public disclosure. Credit will be given in the release notes unless you prefer to remain anonymous.

## Security Architecture & Implemented Controls

Every control below corresponds directly to production code in `app/src/main/java/com/vidsave/app/`:

### 1. Fail-Closed VSE3 Envelope Encryption (`VaultCrypto`, `VaultChunked`, `VaultStore`)

- **Hardware-Backed Keystore KEK:** `VaultCrypto` provisions a non-exportable 256-bit AES-GCM master key in `AndroidKeyStore` under alias `vidsave_vault_v1` with `setRandomizedEncryptionRequired(true)`.
- **Per-File Envelope Encryption (VSE3):** `VaultChunked` generates a unique cryptographically random 256-bit Data Encryption Key (DEK) and 16-byte `fileId` per file via `SecureRandom`. The Keystore KEK wraps only the 32-byte DEK once per file (bound with AAD `"VSE3" || version || fileId`), and `dekBytes` are immediately zeroed (`Arrays.fill(dekBytes, 0)`) in `finally` blocks.
- **Authenticated Chunked Payload:** Media payloads are encrypted in 512 KB chunks (`CHUNK_SIZE = 512 * 1024`) using `AES/GCM/NoPadding` (128-bit authentication tag). Every chunk binds structured AAD (`"VSE3" || version || fileId || chunkIndex || chunkCount || chunkSize || plainSize`) to prevent chunk reordering, truncation, or cross-file splicing.
- **Zero-Metadata File Headers & UUID Storage:** Vault files are stored in app-private `filesDir/vault/` (with `.nomedia`) under random UUID filenames (`${id}.vse`). VSE3 headers intentionally write an empty filename (`safeName = ByteArray(0)`); original titles live exclusively inside the encrypted metadata index `.vault_index.enc` (`VSI1` magic, AES-256-GCM).
- **Strict Fail-Closed Policy:** In production builds (`testKeyProvider == null`), if Android Keystore is unavailable or encryption fails, ingestion aborts and deletes all temporary files—never falling back to plaintext on disk. If `.vault_index.enc` fails decryption, `VaultStore.checkIndexWritableLocked()` throws `IOException` and refuses writes to prevent overwriting existing metadata.
- **Memory Hygiene During Streaming Playback:** `VaultChunkedDataSource` streams decrypted chunks directly into Media3 ExoPlayer with zero temporary plaintext files. `VaultChunked.MediaSource` performs copies inside `cacheLock` and zeroes evicted/replaced LRU plaintext buffers via `Arrays.fill(..., 0)` to eliminate use-after-zero races; GCM tag failures strictly throw `IOException` and never masquerade as EOF.

### 2. Vault Access Control & Surface Isolation (`VaultAuth`, `VaultSessionLock`, `file_paths.xml`)

- **PBKDF2-HMAC-SHA256 & Anti-Tamper Cooldown:** `VaultAuth` derives password verifiers with 120,000 iterations (`PBKDF2WithHmacSHA256` on API 26+, automatic migration from `PBKDF2WithHmacSHA1` on upgrade), 16-byte random salt, and constant-time comparison. Consecutive failures trigger tiered lockouts (5 failures → 30s, 10 failures → 5m) anchored to monotonic uptime (`SystemClock.elapsedRealtime()`) and `Settings.Global.BOOT_COUNT`, preventing wall-clock rollback bypasses.
- **Session Locking & Screen Capture Protection:** `VaultSessionLock` enforces automatic background locking. An independent `FLAG_SECURE` toggle (off by default, usable without a password) protects `VaultActivity`, `VaultPlayerActivity` (including `SurfaceView.setSecure`), and `HistoryActivity`.
- **Minimal FileProvider Exposure:** `app/src/main/res/xml/file_paths.xml` restricts `FileProvider` strictly to `cache/vault_handoff/` (ephemeral subtitle/external handoff wiped on foreground return or timeout) and `Download/VidSave/`. Internal `vault/` and `vault_tmp/` directories are never exported.

### 3. Independent CookieStore Keystore Key & `0600` Temp Cookies (`CookieStore`, `VaultCrypto`)

- **Decoupled Keystore Alias:** `CookieStore` encrypts `cookies.enc` using a dedicated Android Keystore alias `vidsave_cookie_v1` (`VaultCrypto.obtainCookieKey()`) with `AES/GCM/NoPadding` and AAD `"VSC1"`. Wiping the Private Vault (`VaultCrypto.destroyKey()`) destroys only `vidsave_vault_v1` and never invalidates saved login sessions.
- **Transient Error Protection:** `CookieStore` distinguishes `AEADBadTagException` (confirmed corruption) from `KeyStoreException` / `GeneralSecurityException` / `ProviderException` (transient Keystore errors), refusing to delete or overwrite valid `cookies.enc` during transient errors.
- **Owner-Only (`0600`) Ephemeral Handoff:** When `yt-dlp` requires a Netscape cookie file, `CookieStore.withTempCookieFile()` creates a temporary file under `cacheDir/cookie_tmp/`, locks POSIX permissions to owner-only read/write (`setReadable(false, false)` + `setReadable(true, true)`, `setWritable(false, false)` + `setWritable(true, true)`) **before** writing content, deletes it in `finally`, and sweeps any crash residue on startup via `cleanTempCookieFiles()`.
- **Line/Column Injection Prevention:** `CookieStore.sanitizeField()` strips `\t`, `\r`, `\n`, and `\u0000` before serializing Netscape records.

### 4. Network SSRF, IPv6 Transition-Mechanism & HTTPS Anti-Downgrade Defense (`NetClient`, `HlsDownloader`, `WebViewExtractor`)

- **Zero-DNS Host Literal Guard:** `NetClient.isPrivateOrLocalHost()` and `parseIpv6Bytes()` reject `localhost`, `.localhost`, `.local`, `0.0.0.0`, `::`, `::1`, RFC 1918, CGNAT (`100.64.0.0/10`), link-local, multicast, ULA (`fc00::/7`), and obfuscated IPv4 literals (short-form, octal, hexadecimal) prior to DNS resolution.
- **DNS-Layer Fail-Closed SSRF Guard (`CachingDns`):** Every `InetAddress` returned by `Dns.SYSTEM` is validated by `NetClient.isPublicAddress()` before returning to OkHttp, closing DNS rebinding TOCTOU windows. Blocked ranges include:
  - IPv4 private/loopback/link-local/CGNAT/reserved (`0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16`, `172.16.0.0/12`, `192.0.0.0/24`, `192.168.0.0/16`, `224.0.0.0/4+`)
  - IPv6 transition & tunneling bypass vectors: **IPv4-mapped** (`::ffff:0:0/96`), **IPv4-compatible** (`::/96`), **IPv4-translated** (`::ffff:0:0:0/96`), **NAT64** (`64:ff9b::/96` and `64:ff9b:1::/48`), **6to4** (`2002::/16`), and **Teredo** (`2001:0000::/32`)
  - **Intentional Proxy Allowlist:** Only `198.18.0.0/15` (RFC 2544) and `fc00::/18` are allowlisted for Clash / Sing-box / Mihomo Fake-IP TUN environments.
- **HTTPS Anti-Downgrade & Cross-Origin Credential Stripping (`RedirectInterceptor`):** OkHttp automatic redirects are disabled (`followRedirects(false)`, `followSslRedirects(false)`). `NetClient.RedirectInterceptor` (max 10 hops) permits `HTTP → HTTPS` upgrades, strictly rejects `HTTPS → HTTP` downgrades, re-validates every cross-host redirect target against public-IP rules, and strips `Cookie`, `Authorization`, `Proxy-Authorization`, `Origin`, and `Referer` whenever host or port changes.
- **No Blind Fallback on Security Blocks:** `HlsDownloader.SecurityBlockedException` propagates to `DownloadEngine` and immediately halts fallback to `PagePuller` or `YtDlpRunner`.

### 5. Automated Crash Log Redaction (`CrashLog`)

Before persisting uncaught or handled exceptions to `filesDir/last_crash.txt` (capped at 8,000 characters and deleted immediately upon `CrashLog.take()`), `CrashLog.sanitize()` redacts:

- URL credentials (`userinfo@`) and sensitive query parameters (`FormatUtil.redactUrl()`)
- Sensitive HTTP headers (`Cookie`, `Set-Cookie`, `Authorization`, `Proxy-Authorization`, `X-Auth-Token`, `X-Csrf-Token`)
- JSON and key-value secrets (`auth_token`, `ct0`, `password`, `access_token`, `refresh_token`, `id_token`, `token`, `api_key`, `secret`, `session`, `cookie`, `authorization`, `sign`, `sig`)
- Private Vault directory paths (`/vault/`, `/vault_tmp/`, `/vault_handoff/`, `/vault_thumbs/`, `/handoff/`) and `.vse` / `.vse.tmp` filenames (replaced with `[vault-redacted]`)

### 6. Release Binary Integrity (`app/build.gradle.kts`, `tools/verify_release.py`)

- Release builds fail fast if formal signing credentials are missing (silent fallback to the debug keystore is prohibited).
- `tools/verify_release.py` enforces fail-closed cryptographic signature verification via `apksigner` (with optional SHA-256 certificate pinning via `VS_EXPECTED_CERT_SHA256`), `arm64-v8a`-only ABI enforcement, and verified `SHA256SUMS.txt` checksums for every public release.
