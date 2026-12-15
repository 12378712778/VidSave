## Summary

<!-- Describe what this PR changes and why. Keep it concise and concrete. -->

Fixes #(issue)

## Change Type

- [ ] Bug fix (non-breaking change that fixes an issue)
- [ ] Feature (non-breaking change that adds functionality)
- [ ] Security hardening (Vault, SSRF, CookieStore, CrashLog, or WebView isolation)
- [ ] Performance / Reliability refactor
- [ ] Build, CI, or Documentation

## Verification Checklist

- [ ] **L1 Unit Tests:** `./gradlew testDebugUnitTest --console=plain` passes locally with new or updated unit tests covering the change.
- [ ] **Build & Lint:** `./gradlew assembleDebug --console=plain` (and `./gradlew lintRelease` for release-path changes) succeeds without new warnings or lint errors.
- [ ] **R8 / ProGuard Impact:** Reviewed `app/proguard-rules.pro` for any new reflection, `@JavascriptInterface`, Jackson mappers, or classes tracked by `MAPPING_SYMBOL_PROBES` in `tools/verify_release.py`.
- [ ] **Zero Secrets & Zero Leaks:** Confirmed no hardcoded signing credentials (`keystore.properties`, `*.jks`, `*.keystore`), personal tokens, local filesystem paths, or private/non-generic domains are included in code, comments, or test fixtures.
- [ ] **L4 Release Verification Compliance:** For changes touching `app/build.gradle.kts`, native libs (`libc++_shared.so`), R8 rules, or core download/vault strings, verified compatibility with `python3 tools/verify_release.py` (arm64-v8a-only ABI, `mapping.txt` symbol probes, and DEX probes).
- [ ] **Security Invariants Preserved:** Did not weaken `NetClient` SSRF/anti-downgrade checks, `VaultStore` fail-closed VSE3 encryption, `CookieStore` `0600` temp-file handling, or `CrashLog` redaction.

## Testing Notes

<!-- Briefly list the commands run or device/emulator scenarios verified (e.g., Android 14 arm64-v8a, MockWebServer 403 cooldown test). -->
