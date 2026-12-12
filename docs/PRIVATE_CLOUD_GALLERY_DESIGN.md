# Private Cloud Gallery — Product and Security Design

## Goals
- Keep device media and cloud-backed media in separate gallery areas.
- Let users select individual files, multiple files, or chosen folder contents before upload.
- Show local photos and videos as large thumbnail grid cards, with albums/folders as navigable groupings.
- Keep all remotely stored personal files inside the existing Private Vault. Do not add a separate Cloud Gallery screen or second gallery entry point.
- Store cloud objects as client-side encrypted opaque blobs so Telegram/other provider access alone does not reveal file contents or meaningful filenames.
- Adding an item to Private Vault must trigger upload according to the saved Backup Mode: automatic mode queues it to each enabled, connected, selected destination; manual mode keeps it in the vault until the user explicitly starts upload and chooses destinations.
- A file already uploaded and verified at a destination must not be uploaded again on subsequent add/retry/automatic scans. Maintain encrypted per-file/per-destination upload records and verify remote object identity/integrity before treating a copy as already present. If a remote copy is missing or corrupt, offer or queue repair/re-upload according to the selected mode.
- The original plaintext must only be rendered/decrypted inside the unlocked Private Vault. Provider apps, provider websites, file managers, gallery apps, and generic document viewers must receive ciphertext only; never place a plaintext copy in shared storage as part of upload or preview.
- Support viewing cloud media without saving a permanent plaintext copy to device storage; explicit Save to device performs a normal decrypted export.

## Current repository findings (main)
- `DeviceGallery.kt` currently renders Photos and Videos as `LazyColumn` rows with 64dp thumbnails. Albums are also listed as rows.
- The current Gallery reads Android MediaStore media and offers preview/search/date/sort, but has no per-item selection or real upload action.
- `FoldersScreen` in `MainActivity.kt` uses Android's Storage Access Framework folder-tree picker. It browses a user-selected local device folder; it is not a cloud folder browser and does not currently represent uploaded files.
- Cloud account records and backup destination/settings repositories exist, but the personal Telegram TDLib adapter and actual cloud upload/download implementation are not yet complete.
- The current Private Vault screen must not be treated as proof of encrypted cloud storage; the secure cloud container described here is a separate feature.

## Gallery UX
1. Device Gallery: Photos, Videos, Albums and a grid/list toggle (grid is the default); use responsive 3-column thumbnails on typical phones, with selection checkmarks and a selected-count action bar.
2. Device Folders: clearly label as local device folders. Folder browsing is optional; users can select files from any accessible folder using Android's document picker.
3. Selection: tap to preview; enter Select mode to choose one or many items; provide Select All only within the current filtered view/folder. Upload action receives only explicitly selected items.
4. Private Vault: the sole gallery for private/cloud files. Display decrypted filenames, folders, media types, and previews only after the correct real or decoy vault is unlocked.
5. Upload history/status: each file has an independent task per destination, with queued/uploading/verifying/success/already-uploaded/failed/paused states, byte progress and percentage, retry, and timestamp. Before uploading, consult the encrypted vault catalogue and destination receipt; verify the remote opaque object and integrity. If already present and valid, skip transfer and show “Already uploaded” rather than uploading a duplicate. Show a Google Drive-style in-app notification/progress card for each destination; report success only after remote upload completion and integrity verification. A failure on one provider must not falsely mark the other destination copies as failed or successful.
6. Backup Settings: provide Manual Only, Automatic Only, and Manual + Automatic modes. Automatic destinations are explicitly selected from enabled, connected accounts and saved separately from account connection. In automatic mode, adding files to Private Vault queues separate encrypted uploads to all selected destinations without another prompt. In manual mode, adding files only adds them to the vault; the user starts upload and selects one, several, or all connected destinations. In combined mode, automatic destinations run on add, while manual upload remains available for other destinations. Respect Wi-Fi/mobile-data/charging conditions for automatic tasks, and persist queue state for restart/resume.
6. Folder meaning: folders/collections in Cloud Gallery are logical encrypted catalogue groupings, independent from Android's local filesystem folders.

## Private Vault — per-connected-drive file manager and live storage dashboard

- The Private Vault is the only place for managing private cloud copies. Do not create a separate Cloud Gallery or another home-screen shortcut.
- Inside Private Vault, show one independently expandable section/card per currently connected and enabled destination account, in a clear vertical order. Examples: Telegram 1, Telegram 2, Google Drive 1. If three destinations are connected, show three separate sections. A disconnected, removed, or disabled account must not appear as an active file list; show it only in account settings/reconnect UI when appropriate.
- Each destination section lists only the files that actually exist at that destination, with decrypted names, previews, folder paths and media details obtained from the encrypted local catalogue after vault unlock. Do not show a file under a destination merely because it is queued or exists in another drive. Show queued/uploading/failed states separately from verified remote copies.
- Every file row/card must support destination-scoped actions: preview/download, upload or repair, retry, and delete remote copy. Deleting from Telegram 1 removes only the Telegram 1 remote object and its destination receipt; it must not silently delete the Telegram 2 or Google Drive copies, nor the local Private Vault original. A separate, clearly labelled “Delete from Vault and all destinations” destructive action may remove all copies only after explicit confirmation and a clear list of affected destinations.
- Remote deletion must call that provider's real delete API, wait for provider confirmation, then update the encrypted catalogue and live totals. If deletion fails or the provider cannot confirm it, keep the file listed and show the exact failed/pending state; never report freed space prematurely. If the provider object is already missing, reconcile the stale receipt and show that the remote copy is missing.
- Provide a live summary per destination: number of verified files and the current total bytes actually stored there. Show the current live storage capacity/usage for each destination and a vault-wide total without double-counting the same file replicated to multiple destinations. Display original file size separately from encrypted remote object size because encryption/container overhead may make them differ.
- When an encrypted upload is confirmed, immediately increase that destination's displayed stored bytes by the actual remote object size. When a remote deletion is confirmed, immediately decrease that destination's displayed stored bytes by the actual removed object size. Do not keep deletion history, deleted-MB counters, freed-space counters, or a separate deletion record for display. During deletion, leave the current total unchanged until the provider confirms success. Refresh/reconcile current usage with provider metadata on app entry, manual refresh, and after each operation.
- “Available/free provider storage” is shown only when the provider exposes a trustworthy quota value. Google Drive can show provider-reported used/available quota where its API returns it and the connected account has the required scope. Telegram personal cloud storage does not expose a general account-wide remaining-quota figure through the supported client API; do not invent a free-space number. For Telegram show app-managed stored bytes and confirmed bytes freed, with a clear label that this is the app's tracked total, not Telegram's account quota.
- All controls for the selected connected destination stay in this Private Vault view. Account connection/disconnection and enable/disable remain in account settings, but the file listing, upload, retry, delete, refresh, and per-drive totals are controlled here.
- Security: remote file names and folder structures remain encrypted in the manifest; only this unlocked app decrypts them for display. Provider requests use opaque object identifiers. Remote delete must never delete local plaintext exports outside the app's control.

## Zero-knowledge encryption model
- Encrypt on the device before any provider upload. Providers receive ciphertext only. The app uploads the encrypted container, never the original plaintext file. Other apps may download/copy the ciphertext blob but must not be able to preview or open its original contents without the vault key and this app's authenticated decrypt/view flow.
- Never use a default password such as 1234. Require a strong passphrase (prefer a memorable multi-word passphrase), check strength, and explain that a weak passphrase enables offline guessing if an attacker obtains ciphertext.
- Derive a vault key from the passphrase with a dedicated memory-hard password KDF (Argon2id), a unique random salt, and versioned parameters. Never use the password directly as an encryption key or store the password.
- Use envelope encryption: a random data-encryption key (DEK) per file, authenticated encryption (AES-256-GCM or a vetted streaming AEAD construction), and wrap each DEK under a key derived from the vault passphrase. Use unique random nonces; authenticate format/version and object identifiers as associated data.
- Encrypt filenames, MIME/type labels, dates, folder names, thumbnails, and the catalogue/manifest as well as file contents. Use opaque random remote object names. Do not upload plaintext previews, EXIF metadata, or unencrypted sidecar indexes.
- Duplicate prevention: derive a keyed content fingerprint (for example HMAC-SHA-256 with a dedicated key derived from the unlocked vault key) over the exact plaintext bytes, store it only inside the encrypted catalogue, and track a separate verified remote receipt per destination. Never use a plain SHA hash as a cloud-visible identifier. Same bytes already verified at a destination are skipped; a new destination still receives its own encrypted copy. If a remote object is deleted or fails authentication/integrity verification, it is not considered uploaded and can be repaired/re-uploaded. Avoid exposing plaintext fingerprints or filenames to providers.
- For large videos and resumable uploads, use a vetted chunked/streaming authenticated-encryption format with independent nonce derivation and per-chunk authentication. Do not invent a custom cryptographic protocol.
- Keep decrypted keys and plaintext buffers in memory only as long as required; clear temporary plaintext/cache on vault lock and logout. Avoid plaintext files in public storage and avoid sensitive logs.
- Store a separately wrapped local convenience key in Android Keystore only as an optional device unlock aid. It must not replace the passphrase-derived recovery path, because a new phone must be able to unlock the same cloud vault.
- New-phone restore: install app, reconnect provider account(s), enter vault passphrase (or separately saved recovery key), fetch encrypted manifest, decrypt it, and browse objects. If the passphrase and recovery key are both lost, encrypted data is intentionally unrecoverable.

## Cloud viewing without permanent download
- A remote object must still transfer encrypted bytes over the network to display it; literal zero-download viewing is impossible.
- The app can fetch/decrypt image bytes in bounded memory or a short-lived encrypted/private cache and render them without creating a permanent user-visible file.
- For video preview, use authenticated encrypted range/chunk streaming where supported; otherwise a temporary private cache may be required. Explicit Save/Export decrypts and writes the original to a user-selected location.
- Never expose decrypted previews through public MediaStore or another gallery app unless the user explicitly exports/shares them. Explicit export is the only flow that intentionally creates a plaintext copy outside the vault; show a warning and require the user to choose the destination.

## Threat model and limits
- If a Telegram/Drive account is compromised, an attacker may see, copy, delete, or corrupt opaque ciphertext and may learn approximate object sizes/timing and upload activity. They should not be able to identify or decrypt file contents, filenames, folders, or previews without the vault secret. Downloading the ciphertext with another app does not reveal the original file.
- Encryption cannot stop a compromised provider account from deleting or withholding ciphertext. Use mirrored encrypted copies and integrity verification for availability.
- A weak password (for example 1234), a compromised/unlocked phone, malware while the vault is unlocked, screenshots, or a user explicitly exporting/sharing plaintext can still expose data. The app cannot prevent a provider from deleting/withholding ciphertext, and cannot promise absolute protection against a compromised device.
- Never claim data is impossible to recover or absolutely unhackable. The goal is strong client-side confidentiality and authenticated integrity.

## Implementation sequence
1. Device Gallery grid and multi-select UX; clarify/rename local Folders behavior.
2. Define and test encrypted vault format, KDF/key lifecycle, encrypted catalogue, recovery flow, and version migration before connecting cloud upload.
3. Implement the Private Vault repository and encrypted upload/download pipeline with integrity verification and per-destination status. Gallery selection must support adding one or many selected items directly to the Private Vault.
4. Integrate Telegram TDLib as the first provider; add other providers later using the same ciphertext objects.
5. Add offline/online viewing, streaming preview, explicit export, restore-on-new-device, and security regression tests.
7. Run unit/instrumentation/security tests and standard debug CI. Build a signed release APK only at the final release stage.


## App-entry lock (separate from Private Vault passwords)

- The entire Habib Storage application is protected by a separate app-entry password, distinct from the real vault password and decoy/fake vault password.
- On first launch, require the user to create and confirm the app-entry password before showing any app screen.
- On every subsequent launch, require that password before showing Home, Gallery, Folders, Backup, Settings, cloud-account details, upload status, or any private content.
- When the device locks and the activity leaves the foreground, lock the app. Returning to Habib Storage after unlocking the device must show the app-entry password gate again. Also re-lock after the app is sent to background.
- Store no plaintext password. Derive a verifier with the existing versioned Argon2id KDF and a fresh random salt; compare verifiers in constant time. Clear temporary password/key byte arrays where possible.
- App-entry lock is not the vault encryption key and does not replace real/fake vault authentication. A correct app-entry password only opens the application shell; Private Vault still requires its own real or fake password.
- If the app-entry password is forgotten, do not silently bypass the lock. A future recovery/reset flow must be explicitly designed and must not expose encrypted vault contents.
