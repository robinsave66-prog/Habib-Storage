package com.habib.storage.telegram

import android.content.Context
import android.os.Build
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/**
 * Concrete one-account TDLib client. Construct one instance per CloudAccount.
 *
 * The database key must come from an Android Keystore-backed provider. This class
 * never writes phone numbers, login codes, or 2FA passwords to app preferences/files.
 */
class TdLibTelegramPersonalAccountClient(
    context: Context,
    private val databaseKeys: TelegramDatabaseKeyProvider
) : TelegramPersonalAccountClient {
    private val appContext = context.applicationContext

    @Volatile
    private var stateListener: ((TelegramAuthorizationState) -> Unit)? = null

    @Volatile
    private var tdClient: Client? = null

    @Volatile
    private var apiCredentials: TelegramApiCredentials? = null

    @Volatile
    private var sessionLocation: TelegramSessionLocation? = null

    @Volatile
    private var parametersSubmitted = false

    @Volatile
    private var termsOfServiceRequired = false

    override fun setAuthorizationStateListener(listener: (TelegramAuthorizationState) -> Unit) {
        stateListener = listener
    }

    override suspend fun start(
        credentials: TelegramApiCredentials,
        location: TelegramSessionLocation
    ) {
        // Keep the critical section synchronous; Kotlin does not allow @Synchronized
        // on suspend functions. No suspension occurs while the session is initialized.
        synchronized(this) {
            check(tdClient == null) { "This Telegram client already owns an active TDLib session." }
            require(location.accountId.isNotBlank())
            apiCredentials = credentials
            sessionLocation = location
            parametersSubmitted = false
            termsOfServiceRequired = false

            val root = appContext.filesDir.canonicalFile
            val databaseDirectory = safeSessionDirectory(root, location.databaseDirectoryName)
            val filesDirectory = safeSessionDirectory(root, location.filesDirectoryName)
            check(databaseDirectory.mkdirs() || databaseDirectory.isDirectory) {
                "Could not create the Telegram database directory."
            }
            check(filesDirectory.mkdirs() || filesDirectory.isDirectory) {
                "Could not create the Telegram files directory."
            }

            tdClient = Client.create(
                Client.ResultHandler { result ->
                    if (result is TdApi.UpdateAuthorizationState) {
                        handleAuthorizationUpdate(result.authorizationState)
                    }
                },
                Client.ExceptionHandler { error ->
                    publishFailure("TDLib callback failed: ${error.javaClass.simpleName}")
                },
                Client.ExceptionHandler { error ->
                    publishFailure("TDLib request callback failed: ${error.javaClass.simpleName}")
                }
            )
        }
    }

    override suspend fun submitPhoneNumber(phoneNumber: String) {
        val normalized = phoneNumber.trim()
        require(normalized.matches(Regex("^\\+[1-9][0-9]{5,14}$"))) {
            "Enter the phone number in international format, including + and country code."
        }
        sendRequest(TdApi.SetAuthenticationPhoneNumber(normalized, null))
    }

    override suspend fun submitAuthenticationCode(code: String) {
        val normalized = code.trim()
        require(normalized.isNotEmpty() && normalized.length <= 32) {
            "Telegram authentication code is invalid."
        }
        sendRequest(TdApi.CheckAuthenticationCode(normalized))
    }

    override suspend fun submitEmailAddress(emailAddress: String) {
        val normalized = emailAddress.trim()
        require(normalized.matches(Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$"))) {
            "Enter a valid email address."
        }
        sendRequest(TdApi.SetAuthenticationEmailAddress(normalized))
    }

    override suspend fun submitEmailCode(code: String) {
        val normalized = code.trim()
        require(normalized.isNotEmpty() && normalized.length <= 32) {
            "Telegram email authentication code is invalid."
        }
        sendRequest(TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(normalized)))
    }

    override suspend fun registerUser(firstName: String, lastName: String, termsAccepted: Boolean) {
        val first = firstName.trim()
        val last = lastName.trim()
        require(first.isNotEmpty() && first.length <= 64) { "Enter a valid first name." }
        require(last.length <= 64) { "Last name is too long." }
        require(!termsOfServiceRequired || termsAccepted) {
            "Review and explicitly accept Telegram's terms of service before registration."
        }
        sendRequest(TdApi.RegisterUser(first, last, false))
        termsOfServiceRequired = false
    }

    override suspend fun requestQrCodeAuthentication() {
        sendRequest(TdApi.RequestQrCodeAuthentication())
    }

    override suspend fun submitTwoStepVerificationPassword(password: CharArray) {
        require(password.isNotEmpty()) { "Telegram 2-step verification password is required." }
        try {
            // TDLib's API requires String. The caller-owned mutable buffer is wiped immediately afterward.
            sendRequest(TdApi.CheckAuthenticationPassword(String(password)))
        } finally {
            password.fill('\u0000')
        }
    }

    override suspend fun logOut() {
        // TDLib transitions this client back to an unauthenticated state; keep it alive
        // so the UI can observe that transition and start a fresh login if desired.
        sendRequest(TdApi.LogOut())
        termsOfServiceRequired = false
    }

    override fun close() {
        val active = tdClient ?: return
        // Keep the reference until TDLib emits AuthorizationStateClosed. This prevents
        // a second session from racing the first session's asynchronous shutdown.
        active.send(TdApi.Close(), null)
    }

    private fun handleAuthorizationUpdate(state: TdApi.AuthorizationState) {
        if (state is TdApi.AuthorizationStateWaitRegistration) {
            termsOfServiceRequired = state.termsOfService != null
        }
        if (state is TdApi.AuthorizationStateWaitTdlibParameters) {
            submitTdlibParametersIfNeeded()
            return
        }
        TelegramAuthorizationStateMapper.map(state)?.let { mapped ->
            publish(mapped)
            if (mapped == TelegramAuthorizationState.Closed) {
                tdClient = null
                apiCredentials = null
                sessionLocation = null
                parametersSubmitted = false
                termsOfServiceRequired = false
            }
        }
    }

    @Synchronized
    private fun submitTdlibParametersIfNeeded() {
        if (parametersSubmitted) return
        val active = tdClient ?: return
        val credentials = apiCredentials ?: return
        val location = sessionLocation ?: return
        parametersSubmitted = true

        val root = appContext.filesDir.canonicalFile
        val databaseDirectory = safeSessionDirectory(root, location.databaseDirectoryName)
        val filesDirectory = safeSessionDirectory(root, location.filesDirectoryName)
        val databaseKey = databaseKeys.getOrCreateKey(location.accountId)
        require(databaseKey.isNotEmpty()) { "A secure Telegram database key is required." }

        val tdlibDatabaseKey = databaseKey.copyOf()
        try {
            val parameters = TdApi.SetTdlibParameters().apply {
                useTestDc = false
                this.databaseDirectory = databaseDirectory.absolutePath
                this.filesDirectory = filesDirectory.absolutePath
                databaseEncryptionKey = tdlibDatabaseKey
                useFileDatabase = true
                useChatInfoDatabase = true
                useMessageDatabase = true
                useSecretChats = false
                apiId = credentials.apiId
                apiHash = credentials.apiHash
                systemLanguageCode = Locale.getDefault().toLanguageTag().ifBlank { "en" }
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" }
                systemVersion = Build.VERSION.RELEASE.orEmpty()
                applicationVersion = appContext.packageManager
                    .getPackageInfo(appContext.packageName, 0).versionName ?: "1.0"
            }
            active.send(parameters, Client.ResultHandler { result ->
                tdlibDatabaseKey.fill(0)
                if (result is TdApi.Error) publishFailure(errorDescription(result))
            })
        } catch (error: Exception) {
            tdlibDatabaseKey.fill(0)
            throw error
        } finally {
            databaseKey.fill(0)
        }
    }

    private suspend fun sendRequest(function: TdApi.Function<*>) {
        val active = tdClient ?: error("Telegram TDLib session has not been started.")
        suspendCoroutine<TdApi.Object> { continuation ->
            active.send(function, Client.ResultHandler { result ->
                if (result is TdApi.Error) {
                    val description = errorDescription(result)
                    publishFailure(description)
                    continuation.resumeWithException(IllegalStateException(description))
                } else {
                    continuation.resume(result)
                }
            })
        }
    }

    private fun safeSessionDirectory(root: File, relativePath: String): File {
        val candidate = File(root, relativePath).canonicalFile
        val rootPrefix = root.path + File.separator
        require(candidate.path.startsWith(rootPrefix)) {
            "Telegram session directory escaped the app-private storage directory."
        }
        return candidate
    }

    private fun errorDescription(error: TdApi.Error): String =
        if (error.code == 406) {
            "Telegram rejected this request (406). The server's error text is intentionally suppressed."
        } else {
            "Telegram request failed (${error.code}): ${error.message.take(240)}"
        }

    private fun publishFailure(reason: String) = publish(TelegramAuthorizationState.Failed(reason))

    private fun publish(state: TelegramAuthorizationState) {
        runCatching { stateListener?.invoke(state) }
    }
}
