package com.habib.storage.telegram

import org.drinkless.tdlib.TdApi

/** Pure mapping from official TDLib authorization updates to app-owned states. */
internal object TelegramAuthorizationStateMapper {
    fun map(state: TdApi.AuthorizationState): TelegramAuthorizationState? = when (state) {
        is TdApi.AuthorizationStateWaitPhoneNumber ->
            TelegramAuthorizationState.WaitingForPhoneNumber
        is TdApi.AuthorizationStateWaitCode ->
            TelegramAuthorizationState.WaitingForCode
        is TdApi.AuthorizationStateWaitEmailAddress ->
            TelegramAuthorizationState.WaitingForEmailAddress(
                allowAppleId = state.allowAppleId,
                allowGoogleId = state.allowGoogleId
            )
        is TdApi.AuthorizationStateWaitEmailCode ->
            TelegramAuthorizationState.WaitingForEmailCode(
                emailPattern = state.codeInfo?.emailAddressPattern.orEmpty(),
                codeLength = state.codeInfo?.length ?: 0
            )
        is TdApi.AuthorizationStateWaitOtherDeviceConfirmation ->
            TelegramAuthorizationState.WaitingForQrCode(state.link)
        is TdApi.AuthorizationStateWaitPassword ->
            TelegramAuthorizationState.WaitingForPassword
        is TdApi.AuthorizationStateWaitRegistration ->
            TelegramAuthorizationState.WaitingForRegistration(
                termsOfServiceText = state.termsOfService?.text?.text,
                minimumAge = state.termsOfService?.minUserAge ?: 0,
                showPopup = state.termsOfService?.showPopup ?: false
            )
        is TdApi.AuthorizationStateReady ->
            TelegramAuthorizationState.Ready
        is TdApi.AuthorizationStateLoggingOut ->
            TelegramAuthorizationState.LoggingOut
        is TdApi.AuthorizationStateClosing ->
            TelegramAuthorizationState.Closing
        is TdApi.AuthorizationStateClosed ->
            TelegramAuthorizationState.Closed
        else -> null
    }
}
