# Encrypted Cloud Media Smart Cache

## Implemented foundation

- EncryptedCloudMediaCache stores fetched media ranges as independent authenticated VaultFileCrypto containers under Android noBackupFilesDir.
- The cache index is encrypted with the same vault passphrase-derived encryption format. Account IDs, opaque remote IDs, remote versions, MIME types, byte ranges, cache object IDs, and content digests are not written as plaintext metadata.
- A fetched range is not published in the index until the encrypted segment has been read back, authenticated, and checked against its expected byte count and SHA-256 digest.
- Exact byte ranges are reusable across app restarts. Overlapping ranges are rejected. A changed provider version must use a new cache key, so stale bytes cannot be mixed with a new object version.
- Video segments are capped at 4 MiB each. This provides bounded authenticated units for a future range-capable provider adapter.
- The default cache limit is 512 MiB. Least-recently-used unpinned ranges are evicted first. A new range is rejected if the limit cannot be met without evicting pinned content.
- Offline pinning is accepted only after cached ranges cover the complete object. Partial cached video is not labelled as a complete offline copy.
- Original and Decoy Vault caches use separate app-private namespaces and separate encrypted indexes.
- Cache clearing removes encrypted app-private cache data only. It never deletes or changes the remote provider object.
- Cache files survive app lock and provider disconnection because they are encrypted at rest and are not tied to a live provider session. The caller must unlock the Vault to read them.

## Current integration boundary

This change adds the secure cache/storage primitive and its tests; it does not claim live cloud streaming or a completed preview UI. The repository's Telegram contract currently has no concrete TDLib JNI adapter, and the project design records that real Telegram authentication and remote transfer are not yet implemented. Therefore no provider response is fabricated and no streaming capability is advertised by this change.

A later provider adapter must:
1. Authenticate the provider response and bind each request to the account ID, opaque remote object ID, and stable version/ETag.
2. Call putRange only with the exact requested byte range and verified response bytes.
3. Query cachedRanges before requesting bytes, and call readRange for cache hits.
4. Request only missing ranges; never download the full original merely to build the listing or thumbnail.
5. Expose seek/range playback only when that provider genuinely supports it. If not, disclose the limitation and use a truthful fallback.
6. Clear returned in-memory plaintext byte arrays after decoding/rendering and on Vault lock.

## Security boundaries

- The cache must be constructed with AndroidCloudMediaCacheFactory, which places it in app-private no-backup storage.
- The cache class does not retain the passphrase or derived key. It uses short-lived copies for each encrypt/decrypt operation; the underlying crypto implementation clears those copies.
- The provider adapter and UI must not write decrypted thumbnails, video segments, or originals to public storage. Explicit Save/Export remains a separate user-selected export flow.
- The cache is not a backup. If the encrypted cache is evicted or manually cleared, the bytes must be fetched again from the provider.