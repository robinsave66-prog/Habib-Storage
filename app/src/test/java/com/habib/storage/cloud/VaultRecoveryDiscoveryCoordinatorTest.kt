package com.habib.storage.cloud

import org.junit.Assert.*
import org.junit.Test

class VaultRecoveryDiscoveryCoordinatorTest {
    private class Decisions : VaultRecoveryDecisionStore {
        private val values = mutableMapOf<Pair<String, String>, VaultRecoveryDecision>()
        override fun get(accountIdentity: String, vaultId: String) =
            values[accountIdentity to vaultId] ?: VaultRecoveryDecision.NOT_DECIDED
        override fun set(accountIdentity: String, vaultId: String, decision: VaultRecoveryDecision) {
            values[accountIdentity to vaultId] = decision
        }
    }

    private fun connected(id: String, providerId: String, provider: CloudProvider = CloudProvider.TELEGRAM) =
        CloudAccount.new(provider, id).copy(
            connectionState = CloudConnectionState.CONNECTED,
            providerAccountId = providerId
        )

    @Test fun suggestsRecoveryWhenAuthenticatedOldManifestIsFound() {
        val account = connected("Telegram One", "telegram-user-1")
        val scanner = ProviderVaultManifestScanner {
            DiscoveredVaultManifest("vault-abc", 3, "remote-manifest-1", true)
        }
        val coordinator = VaultRecoveryDiscoveryCoordinator(
            mapOf(CloudProvider.TELEGRAM to scanner), Decisions()
        )
        val result = coordinator.inspect(account) as VaultRecoveryDiscoveryResult.Suggestions
        assertEquals("vault-abc", result.candidates.single().vaultId)
        assertEquals(account.id, result.candidates.single().sourceAccountId)
    }

    @Test fun unauthenticatedOrMissingManifestIsTreatedAsNoCandidate() {
        val account = connected("Telegram One", "telegram-user-1")
        val scanner = ProviderVaultManifestScanner {
            DiscoveredVaultManifest("vault-abc", 1, "object-1", false)
        }
        val coordinator = VaultRecoveryDiscoveryCoordinator(
            mapOf(CloudProvider.TELEGRAM to scanner), Decisions()
        )
        assertEquals(VaultRecoveryDiscoveryResult.NoExistingVault, coordinator.inspect(account))
    }

    @Test fun skipSuppressesRepeatPromptButDoesNotDisableAccount() {
        val account = connected("Telegram One", "telegram-user-1")
        val scanner = ProviderVaultManifestScanner {
            DiscoveredVaultManifest("vault-abc", 1, "object-1", true)
        }
        val coordinator = VaultRecoveryDiscoveryCoordinator(
            mapOf(CloudProvider.TELEGRAM to scanner), Decisions()
        )
        coordinator.skip(account, "vault-abc")
        assertTrue(coordinator.inspect(account) is VaultRecoveryDiscoveryResult.SkippedPreviously)
        assertEquals(CloudConnectionState.CONNECTED, account.connectionState)
        assertTrue(account.enabled)
    }

    @Test fun eachNewAccountIsInspectedIndependently() {
        val first = connected("Telegram One", "telegram-user-1")
        val second = connected("Telegram Two", "telegram-user-2")
        val calls = mutableListOf<String>()
        val scanner = ProviderVaultManifestScanner { account ->
            calls += account.providerAccountId!!
            if (account.providerAccountId == "telegram-user-1") {
                DiscoveredVaultManifest("vault-old", 4, "manifest-old", true)
            } else null
        }
        val coordinator = VaultRecoveryDiscoveryCoordinator(
            mapOf(CloudProvider.TELEGRAM to scanner), Decisions()
        )
        assertTrue(coordinator.inspect(first) is VaultRecoveryDiscoveryResult.Suggestions)
        assertEquals(VaultRecoveryDiscoveryResult.NoExistingVault, coordinator.inspect(second))
        assertEquals(listOf("telegram-user-1", "telegram-user-2"), calls)
    }

    @Test fun requiresStableProviderIdentityRatherThanDisplayName() {
        val account = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram One").copy(
            connectionState = CloudConnectionState.CONNECTED
        )
        val coordinator = VaultRecoveryDiscoveryCoordinator(
            mapOf(CloudProvider.TELEGRAM to ProviderVaultManifestScanner {
                error("Must not scan without stable identity")
            }), Decisions()
        )
        assertEquals(VaultRecoveryDiscoveryResult.NoExistingVault, coordinator.inspect(account))
    }
}
