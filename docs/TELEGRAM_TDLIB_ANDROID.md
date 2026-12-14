# Telegram TDLib Android Integration

## Locked upstream source

- Upstream: https://github.com/tdlib/td
- TDLib version: 1.8.72
- Upstream commit: 13dc0eb1222c037858df722cb0141ec436bb23b2
- Android build recipe: upstream `example/android`
- JNI interface: Java (TDLib's generated `org.drinkless.tdlib` API)
- Minimum Android API: 26 (matches this app's minSdk)
- Target ABIs: `arm64-v8a`, `armeabi-v7a`, `x86`, and `x86_64`

The upstream Android example builds OpenSSL and TDLib native libraries and generates the Java binding together. Do not mix Java API sources from one TDLib revision with `.so` files built from another revision.

## CI package integration

The native build is a reusable GitHub Actions workflow. Android CI invokes it as a prerequisite, restores a cache keyed by the exact upstream TDLib commit, and receives the generated artifact in the same workflow run. The build job then stages:

- `tdlib/java` into `app/src/main/java`
- `tdlib/libs` into `app/src/main/jniLibs`

The generated bindings and native libraries are CI build inputs, not committed generated binaries. This keeps the repository free of large generated files while ensuring the Android APK is built against one pinned, verified TDLib revision. All four ABI folders are checked before Gradle runs.

## Integration rules

1. Build from the exact upstream commit above; do not use an unpinned `master` checkout.
2. Prefer the official `example/android/build-openssl.sh` and `build-tdlib.sh` scripts (or the official Dockerfile with its commit argument).
3. Keep generated Java binding sources and native libraries from the same build output.
4. Verify each packaged ABI contains `libtdjni.so`.
5. Add INTERNET permission only when the real adapter is introduced.
6. Keep one TDLib client/database/files directory per Telegram cloud account UUID. Never reuse a session directory across accounts.
7. Do not mark an account connected until TDLib reports authorization state `authorizationStateReady`.
8. Handle phone/code, QR link refresh/expiry, and two-step verification through TDLib authorization updates. Do not bypass Telegram 2FA.
9. Keep Telegram API ID/hash separate from each account's phone number, OTP, and 2FA password. Never commit user login secrets.
10. Do not merge or claim live sign-in until the JNI load, authorization-state mapping, and session-isolation tests pass.

## Required verification gates

- Native library load test on Android API 26+.
- ABI packaging inspection for all supported ABIs.
- Unit tests mapping TDLib authorization states to `TelegramAuthorizationState`.
- Two independent account sessions use different database and files directories.
- Phone + OTP flow reaches `Ready` only after TDLib reports ready.
- QR flow emits a current login link, refreshes expired links, and reaches ready only after approval.
- Two-step verification remains a supported fallback when Telegram requests it.
- Logout closes only the selected account session and does not delete remote Telegram files.

## Current implementation status

The pinned TDLib 1.8.72 native package has been built and verified for all four ABIs. This change wires the generated Java bindings and JNI libraries into Android CI so the app build compiles and packages them. The app still does not contain a concrete TDLib adapter, a login screen, or live Telegram authentication; those are the next isolated implementation stages.
