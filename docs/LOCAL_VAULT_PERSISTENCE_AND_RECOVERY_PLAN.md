# Local Vault Persistence and Recovery Plan

Status: design/audit only. No application code or existing Vault data is changed by this document.

Baseline:
- Main commit audited: 5f96e4827dbc20c4574cbdddec5b0a79aaead1b6
- Safety branch: safety/baseline-main-5f96e48
- Package: com.habib.storage
- Minimum SDK: 26; target SDK: 35

## 1. Findings from the current implementation

1. `AndroidVaultImportServiceFactory.privateRoot()` places the Vault root under `Context.noBackupFilesDir`.
2. `VaultEncryptedStagedFileStore` explicitly documents and enforces an app-private directory contract. Original and Fake Vault staged objects are stored in separate subdirectories beneath that root.
3. `EncryptedVaultCatalogStore` persists each encrypted catalogue as a file under the same root.
4. The preview pipeline decrypts previews into `cacheDir`, which is appropriate for disposable preview material and must remain temporary.
5. `VaultFileCrypto` already uses a fresh random per-file DEK, Argon2id-derived passphrase wrapping, and chunked AES-256-GCM authenticated encryption. This is a useful cryptographic base; the storage-location change must not weaken or silently replace this format.
6. Original/Fake password managers and migration journals also receive the current private root. Their complete file dependencies must be migrated together, not just the catalogue and staged objects.
7. The Android manifest currently has `allowBackup=false`. This is helpful but does not protect app-private data from Android Settings > Clear storage or uninstall.
8. Cloud account metadata supports multiple accounts/providers (Telegram, Google Drive, Dropbox, OneDrive); provider credentials are stored separately. This is groundwork, not evidence that every provider already implements full remote browsing/file operations.

## 2. Required storage layout

Use a user-selected, app-owned directory named `HabibStorage` in shared storage, obtained through Android Storage Access Framework (SAF) tree selection. Do not use an app-specific external-files directory: Android may remove that directory on uninstall.

Suggested logical layout (all contents remain encrypted):
- `HabibStorage/OriginalVault/`
  - encrypted catalogue
  - encrypted staged objects
  - password-change/recovery transaction metadata
- `HabibStorage/FakeVault/`
  - encrypted catalogue
  - encrypted staged objects
  - Fake Vault recovery envelope/transaction metadata
- `HabibStorage/format-version` (non-secret format marker only)

No plaintext media, original filenames, plaintext thumbnails, or decrypted previews may be written to this tree. Previews remain short-lived in app-private cache and are deleted on close/recovery.

The app must keep a persisted SAF tree URI while installed. After Clear storage or reinstall, Android may revoke the persisted URI permission; the user must reselect the existing `HabibStorage` folder. The app must never silently create a new empty Vault when an existing folder is not selected or is temporarily unavailable.

## 3. Important security boundary and device binding

The existing password-based file format can decrypt on any device that has the encrypted object and correct password. To meet the requested local-only policy, a device-binding factor must also be authenticated before decrypting local objects.

A hardware-backed Android Keystore key is not, by itself, compatible with password-only recovery after app uninstall: uninstall can remove the app's Keystore alias. Therefore the implementation must not claim that a Keystore-only design supports reinstall recovery.

Proposed compatibility design for evaluation:
- Keep Argon2id + AES-256-GCM file encryption and separate Original/Fake namespaces.
- Add a versioned local-device binding field to the encrypted container/key-wrapping context. Use a stable per-device Android app-scoped identifier as a binding check, combined with the Vault password. Treat this identifier as a binding signal, NOT as a cryptographic secret.
- Evaluate Android ID behavior across app data clear, uninstall/reinstall, signing identity, Android user/profile, OS restore, and factory reset on supported API levels.
- Do not claim absolute protection against rooted devices, identifier spoofing, forensic extraction, or a deliberately modified client. A non-exportable Keystore secret provides stronger resistance but conflicts with the user's requirement to recover after uninstall using only the password unless a separate recovery factor is retained.
- Factory reset/device loss is intentionally not recoverable for Local Vault. Important files should be uploaded to Cloud independently.

Before implementation, decide and document the exact threat model. The product requirement is: same physical phone, after Clear storage/uninstall/reinstall, password-only recovery; a copied Local Vault folder on another phone must fail normal recovery. This is best-effort device binding, not a guarantee against a privileged attacker.

## 4. Migration protocol — no destructive cutover

Migration must be copy-verify-switch, never move-first:
1. Detect the existing private Original/Fake Vault roots and migration journals.
2. Request selection of the existing shared `HabibStorage` directory.
3. Copy one encrypted object at a time, preserving bytes and IDs; copy encrypted catalogues, recovery envelopes, and all migration metadata.
4. Re-open copied catalogues with the relevant password and verify every referenced encrypted object by decrypting to a bounded temporary sink and checking authenticated completion, size, and keyed fingerprint where available.
5. Verify Original and Fake namespaces independently; never cross-link them.
6. Persist a migration manifest with counts, sizes, and per-object verification state (no plaintext names or secrets).
7. Only after every object and catalogue is verified, atomically switch the active storage locator.
8. Keep the old app-private copy until a later explicit cleanup phase after successful user validation. Never auto-delete the old copy in the same migration transaction.
9. On interruption, resume or roll back using the journal. Do not overwrite a valid destination with an incomplete copy.

## 5. Clear-data and reinstall recovery flow

- First launch with no valid saved tree URI: show “Find existing HabibStorage folder” / “Create new Vault” as distinct actions.
- When the existing tree is selected, validate the format marker and encrypted catalogues before showing a password prompt.
- Prompt for the relevant Vault password; verify device binding and authenticated decryption.
- Rebuild only disposable app state and preview caches. Do not regenerate or overwrite a missing catalogue.
- If the selected folder is wrong, inaccessible, or incomplete, stop with a clear recovery error and preserve all files.

## 6. Required tests before merge

Unit/integration:
- Existing encrypted format backward compatibility.
- Original and Fake Vault isolation.
- Password change and Fake recovery re-encrypt all catalogue and object data.
- SAF provider errors, revoked URI grants, read-only tree, full storage, interrupted copy, duplicate retry, and rename/move behavior.
- Tamper/truncation/wrong-password/wrong-device binding all fail closed.
- Migration idempotency and rollback; source files remain untouched.
- Preview plaintext never appears in shared storage and is removed after close.
- Cloud destination metadata and local object references remain intact.

Device acceptance matrix (real Android device required):
- Existing installation -> migration -> unlock both Vaults.
- Clear storage -> reselect same tree -> password-only recovery.
- Uninstall/reinstall -> reselect same tree -> password-only recovery.
- Copy tree to a second phone -> recovery rejected by device binding.
- Factory reset/device replacement -> local-only recovery unavailable as explicitly accepted by product owner.
- Confirm no plaintext media appears in Gallery or file managers.

## 7. Scope boundary

This phase is design and storage-dependency audit only. It does not implement SAF storage, alter the current Vault root, migrate user data, modify cloud providers, or delete files. Cloud gallery/provider work begins only after Local Vault persistence and recovery are implemented and verified.
