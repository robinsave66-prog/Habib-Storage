# Habib Storage

Habib Storage is an Android application for organizing device media and managing encrypted personal Telegram Cloud uploads and a separate Private Vault. The app uses an English-only, blue-and-white interface.

## Current implementation

- Multiple independently managed Telegram personal accounts.
- Encrypted Telegram Cloud uploads with duplicate checks, upload queue recovery, and a separate Cloud Storage password.
- Device Gallery browsing for photos, videos, and audio, including album browsing, selection, favorites, and recycle-bin actions.
- Original and Fake Private Vault separation, encrypted catalogue and file storage, and Vault recovery flows.
- App Lock and Private Vault authentication are separate.
- In-app media preview and video playback controls, including five-second double-tap seeking.
- Backup settings for the currently implemented Private Vault backup workflow.
- Installed App Backup can export user-selected installed APKs and version metadata into a ZIP for the Vault Apps folder. It cannot read another app's private sandbox; user-exported data must be selected separately.

## Features intentionally not included

People & Faces / face grouping and face recognition are not part of the current app. The former feature has been removed and must not be described as available.

## Provider support and limits

Telegram personal accounts are the currently implemented cloud upload destination. The account's Standard/Premium file-size plan is selected by the user in Upload Manager because Premium status is not currently verified through the app's TDLib account abstraction. The applicable per-file limits are enforced separately from any total account quota.

Google Drive, Dropbox, and OneDrive account entries are not yet full OAuth-backed storage integrations. Do not treat their connection labels or storage values as proof of a connected provider or available quota.

Telegram does not expose a general account storage-quota value through the app's current integration. The app must not invent used/free capacity.

## Privacy and Android platform limits

- Private Vault files are encrypted locally before supported cloud backup.
- Android does not allow ordinary apps to read another installed app's private sandbox. The Apps Vault workflow can retain app identity/metadata, APKs where Android permits access, and files explicitly exported or selected by the user. It cannot make a full backup of another app's private databases or credentials.
- Removing original media from shared device storage is subject to Android's media permissions and user confirmation. Unsupported document-provider sources may remain in their original location.
- Android 13 and later require runtime notification permission for ordinary notifications. Foreground-service notifications remain subject to Android system requirements.

## Build and verification

### Regular CI (debug build)

The `.github/workflows/android-build.yml` workflow runs for pushes to `main`, pull requests targeting `main`, and manual dispatch. It:

1. Integrates the verified TDLib native package and Java bindings.
2. Runs JVM unit tests.
3. Runs Android Lint.
4. Validates release R8 shrinking.
5. Builds and publishes a **debug APK** artifact.
6. Uploads unit-test diagnostics.

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`.

A normal push or pull-request CI run does **not** create a signed release APK.

### Signed release APK (manual only)

The `.github/workflows/signed-release.yml` workflow is separate and is triggered manually from GitHub Actions using **Run workflow**. Select the source branch (default: `main`). It restores the signing keystore from GitHub Actions secrets, runs JVM unit tests, builds the release APK, verifies its signature, and uploads the artifact named `Habib-Storage-signed-release`.

The workflow requires these repository Actions secrets to be configured:

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`
- `TELEGRAM_API_ID`
- `TELEGRAM_API_HASH`

Never put keystore files, passwords, API hashes, or other secrets in the repository or README. A signed APK is produced only when this manual workflow is deliberately started; it is not part of every CI cycle.

## App details

- Application ID: `com.habib.storage`
- Current version: `2.0.15` (`versionCode 59`)
- Minimum Android version: Android 8.0 (API 26)
- Target SDK: 35
- UI: Kotlin + Jetpack Compose
- Language: English only

Update the version information above whenever `versionName` or `versionCode` changes in `app/build.gradle.kts`.

## Validation notes

A successful CI build and JVM test suite do not prove that every screen fits every physical phone or that all cloud flows work end-to-end. Real-device checks are still required for Telegram login and account switching, large-file upload and retry, Vault recovery and deletion permissions, OEM-specific media permissions, notification settings, video playback, and Android version differences.
