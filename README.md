# Habib Storage

A modern Android cloud-storage app concept with a blue-and-white interface and English-only UI.

## Design preview build

This first milestone focuses on the installable UI preview:
- Home dashboard and storage overview
- Gallery, folder browser and file organization screens
- Cloud Accounts screen for two Telegram account slots plus Google Drive, Dropbox and OneDrive
- Backup settings and destination selection
- Upload Manager preview
- Private Vault preview
- Settings and Habib Storage launcher icon

## Build

The GitHub Actions workflow builds a debug APK on pushes and pull requests to `main`, and can also be started manually from the Actions tab.

APK output: `app/build/outputs/apk/debug/app-debug.apk`

## Important

This milestone is a UI prototype only. Cloud account connections, real uploads, automatic backup, restore, encryption and PIN security are not implemented yet. The storage figures and upload progress shown in the preview are sample UI data, not real account information.

## App details

- Application ID: `com.habib.storage`
- Minimum Android version: Android 8.0 (API 26)
- UI: Kotlin + Jetpack Compose
- Language: English only
