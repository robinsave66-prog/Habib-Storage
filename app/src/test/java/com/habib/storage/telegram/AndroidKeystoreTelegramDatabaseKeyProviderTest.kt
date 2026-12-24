package com.habib.storage.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AndroidKeystoreTelegramDatabaseKeyProviderTest {
    @Test
    fun acceptsUuidAndCreatesAccountScopedKeystoreAlias() {
        val accountId = "11111111-1111-4111-8111-111111111111"
        AndroidKeystoreTelegramDatabaseKeyProvider.validateAccountId(accountId)
        assertEquals(
            "habib_storage_tg_db_11111111111141118111111111111111_v1",
            AndroidKeystoreTelegramDatabaseKeyProvider.keyAlias(accountId)
        )
    }

    @Test
    fun rejectsPathTraversalAndNonUuidAccountIds() {
        assertThrows(IllegalArgumentException::class.java) {
            AndroidKeystoreTelegramDatabaseKeyProvider.validateAccountId("../../other-account")
        }
    }

    @Test
    fun aliasesAreDifferentForDifferentTelegramAccounts() {
        val first = AndroidKeystoreTelegramDatabaseKeyProvider.keyAlias(
            "11111111-1111-4111-8111-111111111111"
        )
        val second = AndroidKeystoreTelegramDatabaseKeyProvider.keyAlias(
            "22222222-2222-4222-8222-222222222222"
        )
        assertNotEquals(first, second)
    }
}
