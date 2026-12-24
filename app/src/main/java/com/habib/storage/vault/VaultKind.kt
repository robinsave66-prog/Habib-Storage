package com.habib.storage.vault

/**
 * Selects an isolated encrypted Vault namespace.
 *
 * ORIGINAL keeps the legacy catalogue and staged-object paths for safe migration.
 * FAKE uses independent encrypted metadata and staged-object storage.
 */
enum class VaultKind {
    ORIGINAL,
    FAKE
}
