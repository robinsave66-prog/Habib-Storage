# Android release signing

The release APK is signed with the repository's permanent Android signing key.

GitHub Actions reads these repository Actions secrets:

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

Never commit the keystore, passwords, or Base64 keystore content to this repository. Keep a secure offline backup of the `.jks` file and its credentials. Future app updates must retain the same application ID (`com.habib.storage`) and signing key, and increment `versionCode`.

Run the **Android Build** workflow to produce the signed release APK after configuring all four secrets.