package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class TelegramFileLimitPolicyTest {
    @Test fun standardAccountAllowsFilesUpToTwoGiB() {
        assertNull(TelegramFileLimitPolicy.validate(TelegramFileLimitPolicy.STANDARD_MAX_BYTES, false))
        assertNotNull(TelegramFileLimitPolicy.validate(TelegramFileLimitPolicy.STANDARD_MAX_BYTES + 1L, false))
    }

    @Test fun premiumAccountAllowsFilesUpToFourGiB() {
        assertNull(TelegramFileLimitPolicy.validate(TelegramFileLimitPolicy.PREMIUM_MAX_BYTES, true))
        assertNotNull(TelegramFileLimitPolicy.validate(TelegramFileLimitPolicy.PREMIUM_MAX_BYTES + 1L, true))
    }

    @Test fun premiumLimitIsExactlyTwiceStandardLimit() {
        assertEquals(
            TelegramFileLimitPolicy.STANDARD_MAX_BYTES * 2L,
            TelegramFileLimitPolicy.PREMIUM_MAX_BYTES
        )
    }

    @Test fun emptyFileIsRejected() {
        assertNotNull(TelegramFileLimitPolicy.validate(0L, false))
    }
}
