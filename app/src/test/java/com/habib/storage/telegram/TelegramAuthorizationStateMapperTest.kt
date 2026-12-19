package com.habib.storage.telegram

import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramAuthorizationStateMapperTest {
    @Test
    fun mapsPhoneAndCodeStates() {
        assertEquals(
            TelegramAuthorizationState.WaitingForPhoneNumber,
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateWaitPhoneNumber())
        )
        assertEquals(
            TelegramAuthorizationState.WaitingForCode,
            TelegramAuthorizationStateMapper.map(
                TdApi.AuthorizationStateWaitCode(TdApi.AuthenticationCodeInfo())
            )
        )
    }

    @Test
    fun mapsEmailAddressAndEmailCodeStates() {
        assertEquals(
            TelegramAuthorizationState.WaitingForEmailAddress(true, false),
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateWaitEmailAddress(true, false))
        )
        assertEquals(
            TelegramAuthorizationState.WaitingForEmailCode("h***@mail.com", 6),
            TelegramAuthorizationStateMapper.map(
                TdApi.AuthorizationStateWaitEmailCode(
                    false,
                    false,
                    TdApi.EmailAddressAuthenticationCodeInfo("h***@mail.com", 6),
                    null
                )
            )
        )
    }

    @Test
    fun mapsQrPasswordAndRegistrationStates() {
        assertEquals(
            TelegramAuthorizationState.WaitingForQrCode("tg://login?token=sample"),
            TelegramAuthorizationStateMapper.map(
                TdApi.AuthorizationStateWaitOtherDeviceConfirmation("tg://login?token=sample")
            )
        )
        assertEquals(
            TelegramAuthorizationState.WaitingForPassword,
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateWaitPassword())
        )
        assertEquals(
            TelegramAuthorizationState.WaitingForRegistration(null, 0, false),
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateWaitRegistration())
        )
    }

    @Test
    fun registrationStateCarriesTermsAndMinimumAge() {
        val terms = TdApi.TermsOfService(TdApi.FormattedText("Terms text", emptyArray()), 18, true)
        assertEquals(
            TelegramAuthorizationState.WaitingForRegistration("Terms text", 18, true),
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateWaitRegistration(terms))
        )
    }

    @Test
    fun readyLoggingOutClosingAndClosedStatesRemainDistinct() {
        assertEquals(
            TelegramAuthorizationState.Ready,
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateReady())
        )
        assertEquals(
            TelegramAuthorizationState.LoggingOut,
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateLoggingOut())
        )
        assertEquals(
            TelegramAuthorizationState.Closing,
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateClosing())
        )
        assertEquals(
            TelegramAuthorizationState.Closed,
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateClosed())
        )
    }

    @Test
    fun initializationStateIsHandledInternally() {
        assertNull(
            TelegramAuthorizationStateMapper.map(TdApi.AuthorizationStateWaitTdlibParameters())
        )
    }
}
