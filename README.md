# Habib Storage

Habib Storage is an Android application for organizing device media and managing encrypted personal Telegram Cloud uploads and a separate Private Vault. The app uses an English-only, blue-and-white interface.

## Current implementation

- Multiple independently managed Telegram personal accounts.
- Encrypted Telegram Cloud uploads with duplicate checks, upload queue recovery, and a separate Cloud Storage password.
- Device Gallery browsing for photos, videos, and audio, including album browsing, selection, favorites, and recycle-bin actions.
- Original and Fake Private Vault separation, encrypted catalogue and file storage, and Vault recovery flows.
- App Lock and Private Vault authentication are separate.
- In-app media preview and video playback controls.
- Backup settings for the currently implemented Private Vault backup workflow.

## People and app export boundaries

- People & Faces uses on-device ML Kit face detection for user-selected photos. It supports user-assigned local group labels; it does not automatically recognize or match the same person across different photos.
- Installed App Backup exports user-selected installed APKs and version metadata into a ZIP that can be added to the Vault Apps folder. It cannot read another app's private sandbox. User-exported data from individual apps can be added separately through the Vault file picker.

## Provider support

Telegram personal accounts are the currently implemented cloud upload destination. The account's Standard/Premium file-size plan is selected by the user in Upload Manager because Premium status is not currently verified through the app's TDLib account abstraction. Google Drive, Dropbox, and OneDrive account entries are not yet full OAuth-backed storage integrations. Do not treat their connection labels or storage values as proof of a connected provider or available quota.

Telegram does not expose a general account storage-quota value through the app's current integration. The app must not invent used/free capacity. Per-file upload limits are enforced separately from any total account quota.

## Privacy and Android platform limits

- Private Vault files are encrypted locally before supported cloud backup.
- Face analysis, where enabled, must run on-device and must not upload face data.
- Android does not allow ordinary apps to read another installed app's private sandbox. The Apps Vault workflow can retain app identity/metadata, APKs where Android permits access, and files explicitly exported or selected by the user. It cannot make a full backup of another app's private databases or credentials.
- Android 13 and later require runtime notification permission for ordinary notifications. Foreground-service notifications remain subject to Android system requirements.

## Build and verification

The GitHub Actions workflow:
1. Integrates the verified TDLib native package and Java bindings.
2. Runs JVM unit tests.
3. Runs Android Lint.
4. Validates release R8 shrinking.
5. Builds and publishes a debug APK artifact.
6. Runs an app-entry screenshot smoke test on two emulator display profiles and uploads the captures.

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`.

## App details

- Application ID: `com.habib.storage`
- Minimum Android version: Android 8.0 (API 26)
- Target SDK: 35
- UI: Kotlin + Jetpack Compose
- Language: English only

## Validation notes

A successful CI build and JVM test suite do not prove that every screen fits every physical phone. Real-device checks are still required for OEM-specific media permissions, notification settings, large-screen layouts, and Android version differences.
