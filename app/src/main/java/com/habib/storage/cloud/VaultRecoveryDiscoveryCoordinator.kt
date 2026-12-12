package com.habib.storage.cloud

import android.content.Context
import java.security.MessageDigest

/**
 * A provider adapter must locate only app-owned manifests and verify their
 * authenticity before returning a discovery record. It must not infer identity
 * from filenames, display labels, or arbitrary user files.
 */
data class DiscoveredVaultManifest(
    val vaultId: String,
    val generation: Long,
    val encryptedManifestObjectId: String,
    val authenticityVerified: Boolean
) {
    init {
        require(vaultId.isNotBlank())
        require(generation >= 0)
        require(encryptedManifestObjectId.isNotBlank())
    }
}

fun interface ProviderVaultManifestScanner {
    fun findManifest(account: CloudAccount): DiscoveredVaultManifest?
}

enum class VaultRecoveryDecision {
    NOT_DECIDED,
    SKIPPED,
    RECOVERY_ACCEPTED
}

data class VaultRecoveryCandidate(
    val vaultId: String,
    val generation: Long,
    val sourceAccountId: String,
    val encryptedManifestObjectId: String
)

sealed interface VaultRecoveryDiscoveryResult {
    data object NoExistingVault : VaultRecoveryDiscoveryResult
    data class Suggestions(val candidates: List<VaultRecoveryCandidate>) : VaultRecoveryDiscoveryResult
    data class SkippedPreviously(val vaultIds: Set<String>) : VaultRecoveryDiscoveryResult
    data class AlreadyAccepted(val vaultIds: Set<String>) : VaultRecoveryDiscoveryResult
}

/** Persists the user's non-destructive choice per stable provider account and Vault. */
interface VaultRecoveryDecisionStore {
    fun get(accountIdentity: String, vaultId: String): VaultRecoveryDecision
    fun set(accountIdentity: String, vaultId: String, decision: VaultRecoveryDecision)
}

class SharedPreferencesVaultRecoveryDecisionStore(context: Context) : VaultRecoveryDecisionStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "vault_recovery_decisions_v1", Context.MODE_PRIVATE
    )

    override fun get(accountIdentity: String, vaultId: String): VaultRecoveryDecision {
        val key = key(accountIdentity, vaultId)
        val raw = preferences.getString(key, VaultRecoveryDecision.NOT_DECIDED.name)
        return runCatching { VaultRecoveryDecision.valueOf(raw!!) }
            .getOrDefault(VaultRecoveryDecision.NOT_DECIDED)
    }

    override fun set(accountIdentity: String, vaultId: String, decision: VaultRecoveryDecision) {
        check(preferences.edit().putString(key(accountIdentity, vaultId), decision.name).commit()) {
            "Could not save Vault recovery decision."
        }
    }

    private fun key(accountIdentity: String, vaultId: String): String {
        require(accountIdentity.isNotBlank() && vaultId.isNotBlank())
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((accountIdentity + "\u0000" + vaultId).toByteArray(Charsets.UTF_8))
        return "decision_" + digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Checks each account independently. Identical Vault IDs are surfaced as one
 * recovery candidate; a Skip is scoped to the stable provider account identity
 * and Vault, so the account remains usable as a normal backup destination.
 */
class VaultRecoveryDiscoveryCoordinator(
    private val scanners: Map<CloudProvider, ProviderVaultManifestScanner>,
    private val decisions: VaultRecoveryDecisionStore
) {
    fun inspect(account: CloudAccount): VaultRecoveryDiscoveryResult {
        require(account.connectionState == CloudConnectionState.CONNECTED) {
            "Only a successfully connected account can be inspected."
        }
        val stableIdentity = account.providerAccountId?.takeIf { it.isNotBlank() }
            ?: return VaultRecoveryDiscoveryResult.NoExistingVault
        val scanner = scanners[account.provider]
            ?: return VaultRecoveryDiscoveryResult.NoExistingVault
        val manifest = scanner.findManifest(account)
            ?: return VaultRecoveryDiscoveryResult.NoExistingVault
        if (!manifest.authenticityVerified) return VaultRecoveryDiscoveryResult.NoExistingVault

        return when (decisions.get(stableIdentity, manifest.vaultId)) {
            VaultRecoveryDecision.SKIPPED ->
                VaultRecoveryDiscoveryResult.SkippedPreviously(setOf(manifest.vaultId))
            VaultRecoveryDecision.RECOVERY_ACCEPTED ->
                VaultRecoveryDiscoveryResult.AlreadyAccepted(setOf(manifest.vaultId))
            VaultRecoveryDecision.NOT_DECIDED ->
                VaultRecoveryDiscoveryResult.Suggestions(
                    listOf(
                        VaultRecoveryCandidate(
                            manifest.vaultId,
                            manifest.generation,
                            account.id,
                            manifest.encryptedManifestObjectId
                        )
                    )
                )
        }
    }

    fun skip(account: CloudAccount, vaultId: String) {
        val stableIdentity = requireNotNull(account.providerAccountId?.takeIf { it.isNotBlank() }) {
            "Stable provider account identity is required."
        }
        decisions.set(stableIdentity, vaultId, VaultRecoveryDecision.SKIPPED)
    }

    fun markRecoveryAccepted(account: CloudAccount, vaultId: String) {
        val stableIdentity = requireNotNull(account.providerAccountId?.takeIf { it.isNotBlank() }) {
            "Stable provider account identity is required."
        }
        decisions.set(stableIdentity, vaultId, VaultRecoveryDecision.RECOVERY_ACCEPTED)
    }
}
