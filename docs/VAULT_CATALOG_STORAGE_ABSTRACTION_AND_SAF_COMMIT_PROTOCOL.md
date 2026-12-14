# Vault Catalogue Storage Abstraction and SAF Commit Protocol

## Status
Design-only prerequisite. This document does not change the active Vault storage path, catalogue codec, encryption, password routing, or existing files.

## Current compatibility boundary
- The v1-v5 binary format remains owned by `VaultCatalogCodec`.
- `VaultFileCrypto` remains the only encryption/authentication layer.
- Original and Fake Vault remain separate namespaces, with distinct credentials and catalogue identities.
- Existing `EncryptedVaultCatalogStore(File, ...)` remains the active implementation until a complete replacement passes the migration and recovery tests.
- The SAF object adapter in the separate SAF PR is not assumed to be merged or available here.

## Required storage contract
The eventual abstraction must expose encrypted bytes only. It must not accept or return a plaintext `VaultCatalog`.

Minimum operations:
1. Open/read the currently committed encrypted catalogue as a bounded stream.
2. Write a new encrypted catalogue to a unique temporary object.
3. Flush and close the temporary object, then verify its stored byte length.
4. Publish the new version without destroying the previous committed version first.
5. Read back the published bytes and authenticate them with `VaultFileCrypto` before considering the write committed.
6. Enumerate and clean abandoned temporary/uncommitted objects only after recovery rules prove they are not the last valid copy.
7. Serialize concurrent writers for the same vault namespace, including across processes where the provider supports a reliable lock primitive.

## SAF publication protocol
SAF providers do not all guarantee POSIX atomic rename, durable fsync, or consistent listing. Therefore a generic SAF implementation must not claim atomic replacement merely because `DocumentsContract.renameDocument` returned a Uri.

The implementation must:
- Require a persisted read/write tree grant and fail closed if either permission is absent.
- Keep Original and Fake catalogues in distinct subdirectories/namespaces.
- Use opaque generated temporary names; never put plaintext filenames, password data, or catalogue contents in names.
- Preserve the previous committed catalogue until the replacement has been fully written, read back, and authenticated.
- Use a recoverable commit record / generation protocol. A reader must distinguish committed generations from abandoned temporary data after process death.
- If the provider cannot satisfy the required publish/rollback semantics, refuse SAF writes and leave the previous catalogue untouched.
- Never delete the previous generation during the same operation that first publishes a new one. Cleanup is a separate later operation after successful reopen validation.

## Failure and recovery matrix
| Failure point | Required result |
|---|---|
| Permission missing/revoked | Report storage unavailable; do not create an empty Vault |
| Temporary document creation fails | Previous catalogue remains readable |
| Stream write/close fails | Delete only the new temporary object; retain previous catalogue |
| Read-back size/authentication fails | Do not publish; retain previous catalogue |
| Publish/rename fails | Restore or retain previous committed generation; report failure |
| Process dies before commit marker | On next open, ignore uncommitted generation |
| Process dies after commit marker | Reopen and authenticate committed generation; retain prior generation until validation |
| Provider listing is incomplete/ambiguous | Fail closed; do not select an arbitrary catalogue |
| Wrong password / damaged catalogue | Do not silently initialize an empty catalogue or overwrite existing data |

## Test gates before integration
- File-backed implementation regression tests remain green.
- SAF fake-provider tests cover create, stream failure, close failure, rename failure, read-back mismatch, permission revocation, duplicate names, and process interruption at every commit boundary.
- Original/Fake namespace isolation is verified with independent passwords and catalogues.
- v1-v5 fixtures load and a save/reload round trip preserves all fields.
- A provider that lacks reliable rename/commit semantics is rejected without modifying the last good catalogue.
- Migration uses Copy -> Verify -> Switch; old app-private catalogue and object data remain until explicit post-migration validation.
- No test is run against a user's live Vault data. Use isolated temporary test directories/providers only.

## Scope of the next implementation slice
First add a storage interface and a File adapter that delegates to the existing file behavior without changing its locking or replacement semantics. Add contract tests for that adapter. Only after that is green should the SAF implementation be added behind the same interface. Wiring the factory, password managers, pending-import queue, and staged-object store is a later separate task; none may be partially switched.
