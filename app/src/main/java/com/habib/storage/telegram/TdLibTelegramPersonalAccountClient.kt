package com.habib.storage.telegram

import android.content.Context
import android.os.Build
import android.util.Log
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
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
private const val MAX_CLOUD_DISCOVERY_CHAT_PAGES = 50
private const val MAX_CLOUD_DISCOVERY_CHATS = 2_000
private const val MAX_CLOUD_DISCOVERY_CHANNELS = 200

internal fun isUntrackedCloudOrdinaryMessage(
    messageId: Long,
    knownPendingMessageIds: Set<Long>
): Boolean = messageId !in knownPendingMessageIds

internal class TdlibParametersSubmissionGate {
    private var submitted = false
    private var inFlight = false

    @Synchronized fun begin(): Boolean {
        if (submitted || inFlight) return false
        inFlight = true
        return true
    }

    @Synchronized fun complete() { inFlight = false; submitted = true }
    @Synchronized fun fail() { inFlight = false }
    @Synchronized fun reset() { submitted = false; inFlight = false }
}

internal fun isTelegramMessageAlreadyMissing(description: String): Boolean {
    val normalized = description.lowercase(Locale.ROOT)
    return "(404)" in normalized ||
        ("message" in normalized && "not found" in normalized)
}

/**
 * Walks Telegram message history until a matching marker is found or history ends.
 * The returned message retains its original Telegram message ID for later verification.
 */
internal suspend fun <T> findTelegramHistoryMarker(
    fetchPage: suspend (fromMessageId: Long) -> List<T>,
    messageId: (T) -> Long,
    isMarker: (T) -> Boolean
): T? {
    var fromMessageId = 0L
    while (true) {
        val messages = fetchPage(fromMessageId)
        if (messages.isEmpty()) return null
        messages.firstOrNull(isMarker)?.let { return it }
        val oldestMessageId = messages.minOfOrNull(messageId) ?: return null
        if (oldestMessageId <= 0L ||
            (fromMessageId != 0L && oldestMessageId >= fromMessageId)) return null
        fromMessageId = oldestMessageId
    }
}

internal fun shouldContinueCloudCatalogHistoryScan(
    includeOlderSnapshots: Boolean,
    foundCatalogSnapshot: Boolean
): Boolean = includeOlderSnapshots || !foundCatalogSnapshot

internal fun isMatchingPendingEncryptedUploadCleanup(
    actualFileName: String,
    actualSizeBytes: Long,
    actualRemoteFileId: String,
    expectedFileName: String,
    expectedSizeBytes: Long,
    expectedRemoteFileId: String?
): Boolean =
    actualFileName == expectedFileName &&
        actualSizeBytes == expectedSizeBytes &&
        (expectedRemoteFileId.isNullOrBlank() || actualRemoteFileId.isBlank() ||
            actualRemoteFileId == expectedRemoteFileId)

/**
 * Preview is bound to the authenticated message identity, opaque name and encrypted size.
 * TDLib may clear/change remote.id or report upload incomplete after it has a local copy;
 * those two transient remote-state fields are diagnostic only, never identity proof.
 */
@Suppress("UNUSED_PARAMETER")
internal fun isMatchingVerifiedCloudPreviewDocumentMetadata(
    actualFileName: String,
    actualMessageId: Long,
    actualSizeBytes: Long,
    actualRemoteFileId: String,
    actualUploadCompleted: Boolean,
    expectedFileName: String,
    expectedMessageId: Long,
    expectedSizeBytes: Long
): Boolean =
    actualFileName == expectedFileName &&
        actualMessageId == expectedMessageId &&
        actualSizeBytes == expectedSizeBytes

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

    private val parametersSubmissionGate = TdlibParametersSubmissionGate()

    @Volatile
    private var termsOfServiceRequired = false

    @Volatile
    private var lastAuthorizationState: TelegramAuthorizationState? = null

    // Populated from TDLib updates while loadChats walks each chat list.
    private val discoveredChatIds = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
    // TDLib replaces temporary outgoing message IDs after a send succeeds.
    private val uploadMessageIdMappings = ConcurrentHashMap<UploadMessageKey, Long>()
    private val uploadMessageFailures = ConcurrentHashMap<UploadMessageKey, String>()

    override fun setAuthorizationStateListener(listener: (TelegramAuthorizationState) -> Unit) {
        stateListener = listener
        // A screen may be reopened while this process-wide TDLib session is already
        // authorized. Replay the last state so the UI does not remain on "Connecting".
        lastAuthorizationState?.let { state ->
            runCatching { listener(state) }
        }
    }

    override suspend fun start(
        credentials: TelegramApiCredentials,
        location: TelegramSessionLocation
    ) {
        // Keep the critical section synchronous; Kotlin does not allow @Synchronized
        // on suspend functions. No suspension occurs while the session is initialized.
        synchronized(this) {
            if (tdClient != null) {
                check(apiCredentials == credentials && sessionLocation == location) {
                    "This Telegram client is already bound to another account session."
                }
                return
            }
            require(location.accountId.isNotBlank())
            apiCredentials = credentials
            sessionLocation = location
            parametersSubmissionGate.reset()
            termsOfServiceRequired = false
            lastAuthorizationState = null
            uploadMessageIdMappings.clear()
            uploadMessageFailures.clear()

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
                    when (result) {
                        is TdApi.UpdateAuthorizationState -> handleAuthorizationUpdate(result.authorizationState)
                        is TdApi.UpdateMessageSendSucceeded -> {
                            val key = UploadMessageKey(result.message.chatId, result.oldMessageId)
                            uploadMessageIdMappings[key] = result.message.id
                            uploadMessageFailures.remove(key)
                        }
                        is TdApi.UpdateMessageSendFailed -> {
                            val key = UploadMessageKey(result.message.chatId, result.oldMessageId)
                            uploadMessageIdMappings[key] = result.message.id
                            uploadMessageFailures[key] =
                                "TDLib reported send failure: ${result.error.code} ${result.error.message}".take(240)
                        }
                        is TdApi.UpdateNewChat -> discoveredChatIds.add(result.chat.id)
                        is TdApi.UpdateChatPosition -> discoveredChatIds.add(result.chatId)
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

    /** Waits until the saved Telegram account session is fully authorized. */
    suspend fun awaitReady(timeoutMillis: Long = 30_000L) {
        require(timeoutMillis > 0L)
        withTimeout(timeoutMillis) {
            while (true) {
                when (val state = lastAuthorizationState) {
                    TelegramAuthorizationState.Ready -> return@withTimeout
                    is TelegramAuthorizationState.Failed -> error(state.reason)
                    TelegramAuthorizationState.WaitingForPhoneNumber,
                    TelegramAuthorizationState.WaitingForCode,
                    is TelegramAuthorizationState.WaitingForEmailAddress,
                    is TelegramAuthorizationState.WaitingForEmailCode,
                    is TelegramAuthorizationState.WaitingForQrCode,
                    TelegramAuthorizationState.WaitingForPassword,
                    is TelegramAuthorizationState.WaitingForRegistration ->
                        error("Telegram sign-in is required. Open the Telegram account screen and complete sign-in.")
                    TelegramAuthorizationState.LoggingOut,
                    TelegramAuthorizationState.Closing,
                    TelegramAuthorizationState.Closed ->
                        error("Telegram session is not connected.")
                    null -> delay(200L)
                }
            }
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

    suspend fun getAuthenticatedUserId(): String {
        awaitReady()
        val user = sendRequest(TdApi.GetMe()) as? TdApi.User
            ?: error("Telegram did not return the signed-in user identity.")
        check(user.id > 0L) { "Telegram returned an invalid user identity." }
        return user.id.toString()
    }

    suspend fun retryAuthorization(credentials: TelegramApiCredentials, location: TelegramSessionLocation) {
        if (tdClient == null) start(credentials, location) else refreshAuthorizationState()
    }

    suspend fun resendAuthenticationCode() {
        if (lastAuthorizationState is TelegramAuthorizationState.Failed) {
            refreshAuthorizationState()
        }
        require(lastAuthorizationState == TelegramAuthorizationState.WaitingForCode) {
            "Telegram is not waiting for a login code."
        }
        sendRequest(TdApi.ResendAuthenticationCode())
    }

    suspend fun changePhoneNumber() {
        if (lastAuthorizationState is TelegramAuthorizationState.Failed) refreshAuthorizationState()
        require(lastAuthorizationState == TelegramAuthorizationState.WaitingForCode) {
            "A phone number can only be changed while Telegram is waiting for a login code."
        }
        sendRequest(TdApi.LogOut())
        withTimeout(20_000L) {
            while (lastAuthorizationState != TelegramAuthorizationState.WaitingForPhoneNumber) {
                if (lastAuthorizationState == TelegramAuthorizationState.Closed) {
                    error("Telegram session closed before phone-number entry was restored.")
                }
                delay(100L)
            }
        }
    }

    /** Cancel an unfinished QR/email/2FA login and return to phone-number entry. */
    suspend fun returnToPhoneNumberEntry() {
        if (lastAuthorizationState is TelegramAuthorizationState.Failed) refreshAuthorizationState()
        check(shouldReturnToPhoneNumberEntry(lastAuthorizationState)) {
            "Back to phone-number entry is available only during QR, email, or 2-Step Verification."
        }
        sendRequest(TdApi.LogOut())
        withTimeout(20_000L) {
            while (lastAuthorizationState != TelegramAuthorizationState.WaitingForPhoneNumber) {
                if (lastAuthorizationState == TelegramAuthorizationState.Closed) {
                    error("Telegram session closed before phone-number entry was restored.")
                }
                delay(100L)
            }
        }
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
        try {
            withTimeout(20_000L) {
                sendRequest(TdApi.RequestQrCodeAuthentication())
                refreshAuthorizationState()
            }
        } catch (timeout: TimeoutCancellationException) {
            throw IllegalStateException(
                "Telegram did not return a QR login link in time. Check the internet connection and try again.",
                timeout
            )
        }
    }

    /**
     * Reads TDLib's authoritative authorization state. QR approval is also delivered
     * through updates, but polling this state while the QR is visible prevents the UI
     * from remaining stuck if an update is delayed or missed.
     */
    suspend fun refreshAuthorizationState() {
        val state = withTimeout(8_000L) {
            sendRequest(TdApi.GetAuthorizationState())
        } as? TdApi.AuthorizationState
            ?: error("Telegram did not return its current authorization state.")
        handleAuthorizationUpdate(state)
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
        sendRequest(TdApi.LogOut())
        termsOfServiceRequired = false
    }

    /** Logs out remotely, waits for TDLib's unauthenticated state, then closes the client. */
    suspend fun logOutAndClose() {
        if (tdClient == null) return
        withTimeout(20_000L) {
            while (lastAuthorizationState == null) delay(100L)
        }
        if (lastAuthorizationState != TelegramAuthorizationState.WaitingForPhoneNumber &&
            lastAuthorizationState != TelegramAuthorizationState.Closed) {
            sendRequest(TdApi.LogOut())
            withTimeout(30_000L) {
                while (lastAuthorizationState != TelegramAuthorizationState.WaitingForPhoneNumber &&
                    lastAuthorizationState != TelegramAuthorizationState.Closed) delay(100L)
            }
        }
        val active = tdClient ?: return
        active.send(TdApi.Close(), null)
        withTimeout(20_000L) {
            while (tdClient != null) delay(100L)
        }
    }

    override fun close() {
        val active = tdClient ?: return
        // Keep the reference until TDLib emits AuthorizationStateClosed. This prevents
        // a second session from racing the first session's asynchronous shutdown.
        active.send(TdApi.Close(), null)
    }

    /** Requests local TDLib shutdown and waits briefly before account files are removed. */
    suspend fun closeAndWait(timeoutMillis: Long = 10_000L) {
        close()
        withTimeout(timeoutMillis) {
            while (tdClient != null) delay(100L)
        }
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
                parametersSubmissionGate.reset()
                termsOfServiceRequired = false
            }
        }
    }

    @Synchronized
    private fun submitTdlibParametersIfNeeded() {
        if (!parametersSubmissionGate.begin()) return
        val active = tdClient
        val credentials = apiCredentials
        val location = sessionLocation
        var databaseKey: ByteArray? = null
        var tdlibDatabaseKey: ByteArray? = null
        try {
            check(active != null && credentials != null && location != null) {
                "Telegram session initialization is incomplete. Retry the connection."
            }
            val root = appContext.filesDir.canonicalFile
            val databaseDirectory = safeSessionDirectory(root, location.databaseDirectoryName)
            val filesDirectory = safeSessionDirectory(root, location.filesDirectoryName)
            val key = databaseKeys.getOrCreateKey(location.accountId)
            databaseKey = key
            require(key.isNotEmpty()) { "A secure Telegram database key is required." }
            val tdlibKey = key.copyOf()
            tdlibDatabaseKey = tdlibKey
            val parameters = TdApi.SetTdlibParameters().apply {
                useTestDc = false
                this.databaseDirectory = databaseDirectory.absolutePath
                this.filesDirectory = filesDirectory.absolutePath
                databaseEncryptionKey = tdlibKey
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
                tdlibKey.fill(0)
                if (tdClient !== active) return@ResultHandler
                if (result is TdApi.Error) {
                    parametersSubmissionGate.fail()
                    publishFailure(errorDescription(result))
                } else {
                    parametersSubmissionGate.complete()
                }
            })
        } catch (error: Exception) {
            tdlibDatabaseKey?.fill(0)
            parametersSubmissionGate.fail()
            publishFailure(
                "Could not initialize Telegram connection parameters: " +
                    (error.message ?: error.javaClass.simpleName).take(200)
            )
        } finally {
            databaseKey?.fill(0)
        }
    }

    /**
     * Searches main and archived chats for private channels containing the encrypted
     * Vault manifest locator. It never trusts a channel title as proof of ownership.
     */
    suspend fun discoverPrivateVaultManifestChannels(): List<TelegramVaultChannelCandidate> {
        awaitReady()
        val chatIds = linkedSetOf<Long>()
        discoveredChatIds.clear()
        listOf<TdApi.ChatList>(TdApi.ChatListMain(), TdApi.ChatListArchive()).forEach { list ->
            // GetChats is only a snapshot of the first page. LoadChats emits updates
            // for each additional chat; collect those updates until TDLib returns 404.
            val firstPage = sendRequest(TdApi.GetChats(list, 1000)) as? TdApi.Chats
                ?: error("Telegram did not return the chat list.")
            chatIds.addAll(firstPage.chatIds.toList())
            var loadPages = 0
            while (loadMoreChatsOrFinish(list)) {
                loadPages += 1
                check(loadPages <= 10_000) { "Telegram chat discovery exceeded the safety page limit." }
            }
            synchronized(discoveredChatIds) { chatIds.addAll(discoveredChatIds) }
        }

        val candidates = mutableListOf<TelegramVaultChannelCandidate>()
        for (chatId in chatIds) {
            try {
                val chat = sendRequest(TdApi.GetChat(chatId)) as? TdApi.Chat
                    ?: error("Telegram did not return a chat during Vault discovery.")
                val channelType = chat.type as? TdApi.ChatTypeSupergroup ?: continue
                if (!channelType.isChannel || !isPrivateChannelForDiscovery(chatId, failOnInaccessible = true)) continue

                // The manifest may be buried beneath many file messages. Read history
                // until the marker is found or Telegram reports the end of history.
                var fromMessageId = 0L
                var manifestMessage: TdApi.Message? = null
                while (manifestMessage == null) {
                    val history = sendRequest(
                        TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false)
                    ) as? TdApi.Messages
                        ?: error("Telegram did not return Vault chat history during discovery.")
                    if (history.messages.isEmpty()) break
                    manifestMessage = history.messages.firstOrNull { message ->
                        val content = message.content as? TdApi.MessageDocument
                        content?.document?.fileName?.let(TelegramVaultManifestLocator::isManifestFileName) == true
                    }
                    if (manifestMessage != null) break
                    val oldestMessageId = history.messages.minOfOrNull { it.id } ?: break
                    if (oldestMessageId <= 0L || oldestMessageId >= fromMessageId && fromMessageId != 0L) break
                    fromMessageId = oldestMessageId
                }
                val foundManifest = manifestMessage
                if (foundManifest == null) {
                    if (chat.title.equals("Habib Storage Vault", ignoreCase = true)) {
                        throw IllegalStateException(
                            "A private channel named Habib Storage Vault already exists, but its encrypted manifest could not be found. " +
                                "No new channel was created; restore or verify the existing Vault channel before uploading."
                        )
                    }
                    continue
                }
                val document = (foundManifest.content as TdApi.MessageDocument).document
                check(document.document.size > 0L) {
                    "A Telegram Vault manifest locator was found, but its encrypted manifest is empty. No replacement channel was created."
                }
                candidates += TelegramVaultChannelCandidate(
                    chatId = chatId,
                    title = chat.title,
                    manifestMessageId = foundManifest.id,
                    encryptedManifestSizeBytes = document.document.size,
                    manifestDateEpochSeconds = foundManifest.date.toLong()
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!isSkippableChatAccessError(failure)) throw failure
                throw IllegalStateException(
                    "Telegram Vault discovery was incomplete because Telegram could not inspect one or more chats. " +
                        "No new Vault channel was created; restore access and retry.",
                    failure
                )
            }
        }
        return candidates.sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    /**
     * Finds private Telegram channels that contain the opaque encrypted Cloud
     * password verifier marker. This allows a newly connected device to locate
     * a Cloud channel without relying on a locally saved channel ID.
     */
    suspend fun discoverPrivateCloudPasswordVerifierChannels(
        preferredChatId: Long? = null,
        onProgress: (String) -> Unit = {}
    ): List<TelegramCloudPasswordVerifierCandidate> {
        awaitReady()
        onProgress("Saved channel unavailable; searching connected Telegram chats…")
        // Validate a previously verified channel directly before scanning all chats.
        preferredChatId?.takeIf { it != 0L }?.let { cachedId ->
            discoverPrivateCloudPasswordVerifierInChat(cachedId)?.let { return listOf(it) }
        }
        val chatIds = linkedSetOf<Long>()
        discoveredChatIds.clear()
        listOf<TdApi.ChatList>(TdApi.ChatListMain(), TdApi.ChatListArchive()).forEach { list ->
            val firstPage = sendRequest(TdApi.GetChats(list, 1000)) as? TdApi.Chats
                ?: error("Telegram did not return the chat list.")
            chatIds.addAll(firstPage.chatIds.toList())
            var loadPages = 0
            while (loadMoreChatsOrFinish(list)) {
                loadPages += 1
                check(loadPages <= MAX_CLOUD_DISCOVERY_CHAT_PAGES) {
                    "Telegram Cloud discovery stopped safely after reaching the chat-list scan limit. Reconnect the account or use its previously saved Cloud channel."
                }
                synchronized(discoveredChatIds) {
                    chatIds.addAll(discoveredChatIds)
                    check(chatIds.size <= MAX_CLOUD_DISCOVERY_CHATS) {
                        "Telegram Cloud discovery stopped safely after reaching the chat scan limit."
                    }
                }
            }
            synchronized(discoveredChatIds) {
                chatIds.addAll(discoveredChatIds)
                check(chatIds.size <= MAX_CLOUD_DISCOVERY_CHATS) {
                    "Telegram Cloud discovery stopped safely after reaching the chat scan limit."
                }
            }
        }

        val candidates = mutableListOf<TelegramCloudPasswordVerifierCandidate>()
        var inspectedChannels = 0
        for (chatId in chatIds) {
            try {
                val chat = sendRequest(TdApi.GetChat(chatId)) as? TdApi.Chat
                    ?: error("Telegram could not verify a chat during Cloud channel discovery.")
                val channelType = chat.type as? TdApi.ChatTypeSupergroup ?: continue
                if (!channelType.isChannel || !isPrivateChannelForDiscovery(chatId, failOnInaccessible = true)) continue
                inspectedChannels += 1
                onProgress("Checking private Cloud channels: $inspectedChannels / $MAX_CLOUD_DISCOVERY_CHANNELS")
                check(inspectedChannels <= MAX_CLOUD_DISCOVERY_CHANNELS) {
                    "Telegram Cloud discovery reached its private-channel limit. Reopen after the saved channel is available, or reconnect the Telegram account."
                }

                val found = findTelegramHistoryMarker(
                    fetchPage = { fromMessageId ->
                        val history = sendRequest(
                            TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false)
                        ) as? TdApi.Messages
                            ?: error("Telegram did not return Cloud channel history during discovery.")
                        history.messages.toList()
                    },
                    messageId = { it.id },
                    isMarker = { message ->
                        val document = (message.content as? TdApi.MessageDocument)?.document
                        document?.fileName == TelegramCloudPasswordVerifierLocator.OPAQUE_FILE_NAME
                    }
                ) ?: continue
                val document = (found.content as TdApi.MessageDocument).document
                if (document.document.size !in 1L..(128L * 1024L)) continue
                candidates += TelegramCloudPasswordVerifierCandidate(
                    chatId = chatId,
                    title = chat.title,
                    verifierMessageId = found.id,
                    encryptedVerifierSizeBytes = document.document.size
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!isSkippableChatAccessError(failure)) throw failure
                throw IllegalStateException(
                    "Telegram Cloud channel discovery was incomplete because Telegram could not inspect one or more chats. No new channel was created; retry after the original channel is available.",
                    failure
                )
            }
        }
        onProgress("Found ${candidates.size} Cloud password marker(s). Verifying password…")
        return candidates.sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    private suspend fun discoverPrivateCloudPasswordVerifierInChat(
        chatId: Long
    ): TelegramCloudPasswordVerifierCandidate? {
        return try {
            val chat = sendRequest(TdApi.GetChat(chatId)) as? TdApi.Chat ?: return null
            val channelType = chat.type as? TdApi.ChatTypeSupergroup ?: return null
            if (!channelType.isChannel || !isPrivateChannelForDiscovery(chatId)) return null
            val found = findTelegramHistoryMarker(
                fetchPage = { fromMessageId ->
                    (sendRequest(TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false)) as? TdApi.Messages)
                        ?.messages?.toList().orEmpty()
                },
                messageId = { it.id },
                isMarker = { message ->
                    (message.content as? TdApi.MessageDocument)?.document?.fileName ==
                        TelegramCloudPasswordVerifierLocator.OPAQUE_FILE_NAME
                }
            ) ?: return null
            val size = (found.content as TdApi.MessageDocument).document.document.size
            if (size !in 1L..(128L * 1024L)) return null
            TelegramCloudPasswordVerifierCandidate(chatId, chat.title, found.id, size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isSkippableChatAccessError(failure)) null else throw failure
        }
    }
    /** Revalidates a discovered Cloud verifier marker before it is downloaded. */
    suspend fun verifyPrivateCloudPasswordVerifierCandidate(
        candidate: TelegramCloudPasswordVerifierCandidate
    ) {
        awaitReady()
        require(candidate.chatId != 0L && candidate.verifierMessageId > 0L)
        requirePrivateChannel(candidate.chatId)
        val message = sendRequest(
            TdApi.GetMessage(candidate.chatId, candidate.verifierMessageId)
        ) as? TdApi.Message
            ?: error("The selected Telegram Cloud password marker no longer exists.")
        val document = (message.content as? TdApi.MessageDocument)?.document
            ?: error("The selected Telegram message is not a document.")
        check(document.fileName == TelegramCloudPasswordVerifierLocator.OPAQUE_FILE_NAME) {
            "The selected Telegram message is not a Habib Storage Cloud password marker."
        }
        check(document.document.size == candidate.encryptedVerifierSizeBytes &&
            candidate.encryptedVerifierSizeBytes in 1L..(128L * 1024L)) {
            "The selected Telegram Cloud password marker changed after discovery."
        }
        check(document.document.remote.isUploadingCompleted) {
            "The selected Telegram Cloud password marker is not fully uploaded."
        }
    }

    /**
     * Loads another page from TDLib. A 404 specifically means all chats in this
     * list are loaded; every other TDLib error remains a real discovery failure.
     */
    private suspend fun loadMoreChatsOrFinish(chatList: TdApi.ChatList): Boolean {
        val active = tdClient ?: error("Telegram TDLib session has not been started.")
        return suspendCoroutine { continuation ->
            active.send(TdApi.LoadChats(chatList, 1000), Client.ResultHandler { result ->
                when (result) {
                    is TdApi.Error -> if (result.code == 404) {
                        continuation.resume(false)
                    } else {
                        continuation.resumeWithException(
                            IllegalStateException(errorDescription(result))
                        )
                    }
                    else -> continuation.resume(true)
                }
            })
        }
    }

    /** Public channels are skipped; TDLib/network failures are not mistaken for that. */
    private suspend fun isPrivateChannelForDiscovery(
        chatId: Long,
        failOnInaccessible: Boolean = false
    ): Boolean {
        return try {
            val chat = sendRequest(TdApi.GetChat(chatId)) as? TdApi.Chat
                ?: if (failOnInaccessible) {
                    error("Telegram did not return a chat while verifying Cloud channel privacy.")
                } else return false
            val channelType = chat.type as? TdApi.ChatTypeSupergroup ?: return false
            if (!channelType.isChannel) return false
            val supergroup = sendRequest(TdApi.GetSupergroup(channelType.supergroupId)) as? TdApi.Supergroup
                ?: error("Telegram could not verify a channel's privacy settings.")
            val usernames = supergroup.usernames
            usernames == null || (
                usernames.activeUsernames.isEmpty() &&
                    usernames.editableUsername.isBlank() &&
                    usernames.collectibleUsernames.isEmpty()
                )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isSkippableChatAccessError(failure)) {
                if (failOnInaccessible) {
                    throw IllegalStateException(
                        "Telegram could not verify whether a channel is private during Cloud discovery.",
                        failure
                    )
                }
                false
            } else throw failure
        }
    }

    private fun isSkippableChatAccessError(failure: Exception): Boolean {
        val message = failure.message.orEmpty()
        val code = Regex("""Telegram request failed \((400|404)\):""")
            .find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (code == 404) return true
        return code == 400 && (
            message.contains("Can't access the chat", ignoreCase = true) ||
                message.contains("chat not found", ignoreCase = true) ||
                message.contains("chat_id_invalid", ignoreCase = true)
            )
    }

    /** Returns false only when Telegram confirms that the cached chat no longer exists or is inaccessible. */
    suspend fun isPrivateVaultChannelAvailable(channelId: Long): Boolean {
        awaitReady()
        require(channelId != 0L)
        return try {
            requirePrivateChannel(channelId)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isSkippableChatAccessError(failure)) false else throw failure
        }
    }

    /** Reads the newest encrypted Vault manifest from one already-known private channel. */
    suspend fun findLatestPrivateVaultManifest(channelId: Long): TelegramVaultChannelCandidate? {
        awaitReady()
        require(channelId != 0L)
        requirePrivateChannel(channelId)
        val chat = sendRequest(TdApi.GetChat(channelId)) as? TdApi.Chat
            ?: error("Telegram Vault channel was not found.")
        var fromMessageId = 0L
        var pageCount = 0
        while (true) {
            val history = sendRequest(
                TdApi.GetChatHistory(channelId, fromMessageId, 0, 100, false)
            ) as? TdApi.Messages ?: error("Telegram did not return Vault channel history.")
            if (history.messages.isEmpty()) return null
            val found = history.messages.firstOrNull { message ->
                val document = (message.content as? TdApi.MessageDocument)?.document
                document?.fileName?.let(TelegramVaultManifestLocator::isManifestFileName) == true
            }
            if (found != null) {
                val document = (found.content as TdApi.MessageDocument).document
                if (document.document.size > 0L) {
                    return TelegramVaultChannelCandidate(
                        chatId = channelId,
                        title = chat.title,
                        manifestMessageId = found.id,
                        encryptedManifestSizeBytes = document.document.size,
                        manifestDateEpochSeconds = found.date.toLong()
                    )
                }
            }
            val oldestMessageId = history.messages.minOfOrNull { it.id } ?: return null
            if (oldestMessageId <= 0L ||
                (fromMessageId != 0L && oldestMessageId >= fromMessageId)) return null
            fromMessageId = oldestMessageId
            pageCount += 1
            check(pageCount <= 10_000) {
                "Telegram Vault manifest lookup exceeded the safety page limit."
            }
        }
    }

    /** Revalidates a selected recovery candidate immediately before downloading it. */
    suspend fun verifyPrivateVaultManifestCandidate(candidate: TelegramVaultChannelCandidate) {
        awaitReady()
        require(candidate.chatId != 0L && candidate.manifestMessageId > 0L)
        requirePrivateChannel(candidate.chatId)
        val message = sendRequest(
            TdApi.GetMessage(candidate.chatId, candidate.manifestMessageId)
        ) as? TdApi.Message ?: error("The selected Telegram Vault manifest message no longer exists.")
        val content = message.content as? TdApi.MessageDocument
            ?: error("The selected Telegram message is not a document.")
        check(TelegramVaultManifestLocator.isManifestFileName(content.document.fileName)) {
            "The selected Telegram message is not a Habib Storage encrypted manifest."
        }
        check(content.document.document.size == candidate.encryptedManifestSizeBytes &&
            candidate.encryptedManifestSizeBytes > 0L) {
            "The selected Telegram manifest changed after channel discovery."
        }
    }

    /** Creates a Telegram channel with no public username; TDLib creates it as private. */
    suspend fun createPrivateVaultChannel(
        title: String = "Habib Storage Vault",
        description: String = "Encrypted Habib Storage backups. Files are encrypted before upload."
    ): Long {
        require(title.isNotBlank() && title.length <= 128)
        require(description.length <= 255)
        val created = sendRequest(
            TdApi.CreateNewSupergroupChat(title, false, true, description, null, 0, false)
        ) as? TdApi.Chat ?: error("Telegram did not return the created channel.")
        val channelType = created.type as? TdApi.ChatTypeSupergroup
            ?: error("Telegram created a chat that is not a channel.")
        check(channelType.isChannel) { "Telegram did not create a channel." }
        requirePrivateChannel(created.id)
        return created.id
    }

    /**
     * Returns the encrypted Cloud password verifier stored in this account's private
     * Cloud channel. If absent, uploads it once. Existing markers are never replaced.
     * The marker contains no recovery envelope or plaintext password.
     */
    suspend fun loadOrCreateCloudPasswordVerifier(
        channelId: Long,
        verifier: ByteArray
    ): ByteArray {
        require(verifier.isNotEmpty() && verifier.size <= 128 * 1024) {
            "Telegram Cloud password verifier is invalid."
        }
        requirePrivateChannel(channelId)
        val markerName = TelegramCloudPasswordVerifierLocator.OPAQUE_FILE_NAME
        val sessionFiles = File(
            appContext.filesDir,
            sessionLocation?.filesDirectoryName
                ?: error("Telegram session has not been started.")
        ).canonicalFile
        val markerDirectory = File(sessionFiles, "cloud_password_verifier").canonicalFile
        check(markerDirectory.path.startsWith(sessionFiles.path + File.separator)) {
            "Telegram Cloud verifier staging directory is invalid."
        }
        check(markerDirectory.mkdirs() || markerDirectory.isDirectory) {
            "Could not create the private Cloud verifier staging directory."
        }

        var marker = findRecentEncryptedMessage(channelId, markerName)
        var uploadedMarker: TelegramRemoteDocument? = null
        if (marker == null) {
            val staged = File(markerDirectory, markerName)
            if (staged.exists()) {
                val stagedBytes = staged.readBytes()
                try {
                    check(stagedBytes.size == verifier.size &&
                        java.security.MessageDigest.isEqual(stagedBytes, verifier)) {
                        "A pending Cloud password verifier differs from the current setup; it was not replaced."
                    }
                } finally {
                    stagedBytes.fill(0)
                }
            } else {
                FileOutputStream(staged).use { output ->
                    output.write(verifier)
                    output.fd.sync()
                }
            }
            uploadedMarker = uploadEncryptedDocument(channelId, staged, markerName)
            marker = sendRequest(TdApi.GetMessage(channelId, uploadedMarker.messageId)) as? TdApi.Message
                ?: error("Telegram uploaded the Cloud verifier but could not read it back.")
        }

        val document = (marker.content as? TdApi.MessageDocument)?.document
            ?: error("The Telegram Cloud password marker is not a document.")
        check(document.fileName == markerName) {
            "The Telegram Cloud password marker has an unexpected filename."
        }
        check(document.document.size in 1L..(128L * 1024L)) {
            "The Telegram Cloud password marker has an invalid size."
        }
        check(document.document.remote.isUploadingCompleted) {
            "The Telegram Cloud password marker upload is not complete yet."
        }

        val downloaded = File(markerDirectory, "verify-" + java.util.UUID.randomUUID() + ".tmp")
        try {
            downloadEncryptedDocument(channelId, marker.id, downloaded)
            val bytes = downloaded.readBytes()
            check(bytes.isNotEmpty() && bytes.size <= 128 * 1024) {
                "Downloaded Telegram Cloud password marker is invalid."
            }
            uploadedMarker?.let {
                check(bytes.size.toLong() == it.sizeBytes) {
                    "Telegram Cloud password marker failed its remote size check."
                }
            }
            return bytes
        } finally {
            downloaded.delete()
            if (uploadedMarker != null) {
                File(markerDirectory, markerName).delete()
            }
        }
    }

    /** Returns the opaque filename for a previously recorded encrypted Vault message after size validation. */
    suspend fun findEncryptedDocumentFileName(
        channelId: Long,
        messageId: Long,
        expectedSizeBytes: Long
    ): String? {
        if (channelId == 0L || messageId <= 0L || expectedSizeBytes <= 0L) return null
        val message = try {
            sendRequest(TdApi.GetMessage(channelId, messageId)) as? TdApi.Message
        } catch (failure: Exception) {
            if (isTelegramMessageNotFound(failure)) return null
            throw failure
        } ?: return null
        val document = (message.content as? TdApi.MessageDocument)?.document ?: return null
        if (document.document.size != expectedSizeBytes) return null
        val name = document.fileName
        if (!name.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$"))) return null
        return name
    }

    /**
     * Uploads an already-encrypted Cloud/Vault object as an opaque Telegram document.
     *
     * The caller owns the durable staging file. It must keep the same path until this
     * method reports a verified completion. TDLib's file and message databases are
     * enabled, so pending sends can survive a process restart when that path remains.
     */
    suspend fun uploadEncryptedDocument(
        channelId: Long,
        encryptedFile: File,
        opaqueFileName: String,
        existingMessageId: Long? = null,
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        onMessageQueued: (messageId: Long) -> Unit = {}
    ): TelegramRemoteDocument {
        require(channelId != 0L)
        require(encryptedFile.isFile && encryptedFile.length() > 0L)
        require(!java.nio.file.Files.isSymbolicLink(encryptedFile.toPath()))
        val expectedEncryptedSizeBytes = encryptedFile.length()
        require(opaqueFileName.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$"))) {
            "Telegram backup filename must be an opaque generated identifier."
        }
        require(encryptedFile.name == opaqueFileName) {
            "The durable staging filename must match its opaque Telegram filename."
        }
        requirePrivateChannel(channelId)

        // Reconcile a pending send before creating another message. A pending message is
        // persisted by TDLib's message database and must be resumed, not duplicated.
        val persistedMessage = existingMessageId?.takeIf { it > 0L }?.let { id ->
            runCatching { sendRequest(TdApi.GetMessage(channelId, id)) as? TdApi.Message }
                .getOrNull()
                ?.takeIf { candidate ->
                    (candidate.content as? TdApi.MessageDocument)?.document?.fileName == opaqueFileName
                }
        }
        var message = persistedMessage ?: findRecentEncryptedMessage(channelId, opaqueFileName)
        if (message == null) {
            message = sendRequest(
                TdApi.SendMessage(
                    channelId,
                    null,
                    null,
                    null,
                    null,
                    TdApi.InputMessageDocument(
                        TdApi.InputDocument(TdApi.InputFileLocal(encryptedFile.absolutePath), null, true),
                        null
                    )
                )
            ) as? TdApi.Message ?: error("Telegram did not accept the encrypted backup document.")
        }
        var messageId = message.id
        onMessageQueued(messageId)

        while (true) {
            val latest = try {
                sendRequest(TdApi.GetMessage(channelId, messageId)) as? TdApi.Message
                    ?: error("Telegram upload verification returned no message (message lookup stage).")
            } catch (lookupFailure: Exception) {
                if (!isTelegramMessageNotFound(lookupFailure)) {
                    throw IllegalStateException(
                        "Telegram upload verification failed while reading message $messageId.",
                        lookupFailure
                    )
                }

                val key = UploadMessageKey(channelId, messageId)
                val sendFailure = uploadMessageFailures[key]
                val replacementId = uploadMessageIdMappings[key]
                if (replacementId != null && replacementId > 0L && replacementId != messageId) {
                    messageId = replacementId
                    onMessageQueued(messageId)
                    continue
                }

                // Update delivery can race the poller. Recover by opaque filename from
                // channel history, but accept it only when the source size and remote
                // Telegram file identity are both valid.
                val recovered = findRecentEncryptedMessage(channelId, opaqueFileName)
                    ?: throw IllegalStateException(
                        buildString {
                            append("Telegram upload verification failed: temporary message ID returned 404, ")
                            append("and no matching encrypted document was found in the destination channel.")
                            if (!sendFailure.isNullOrBlank()) append(" TDLib send status: ").append(sendFailure)
                        },
                        lookupFailure
                    )
                val recoveredDocument = (recovered.content as? TdApi.MessageDocument)?.document
                    ?: error("Telegram recovery found the opaque filename but it is not a document.")
                check(recoveredDocument.fileName == opaqueFileName) {
                    "Telegram recovery found a document with a different opaque filename."
                }
                check(recoveredDocument.document.size == expectedEncryptedSizeBytes) {
                    "Telegram recovery size mismatch: channel file differs from the encrypted source."
                }
                if (recovered.id != messageId) {
                    messageId = recovered.id
                    onMessageQueued(messageId)
                }
                recovered
            }
            val content = latest.content as? TdApi.MessageDocument
                ?: error("Telegram upload content verification failed: message is not the expected encrypted document.")
            check(content.document.fileName == opaqueFileName) {
                "Telegram upload content verification failed: opaque filename mismatch."
            }
            val file = content.document.document
            val uploaded = file.remote.uploadedSize.coerceIn(0L, expectedEncryptedSizeBytes)
            onProgress(uploaded, expectedEncryptedSizeBytes)

            if (file.remote.isUploadingCompleted) {
                val actualSize = file.remote.uploadedSize.takeIf { it > 0L } ?: file.size
                check(actualSize == expectedEncryptedSizeBytes) {
                    "Telegram upload completion verification failed: remote size differs from encrypted source."
                }
                check(file.remote.id.isNotBlank()) {
                    "Telegram upload completion verification failed: remote file identifier is blank."
                }
                return TelegramRemoteDocument(
                    chatId = channelId,
                    messageId = latest.id,
                    remoteFileId = file.remote.id,
                    sizeBytes = actualSize,
                    opaqueFileName = opaqueFileName
                )
            }

            val failed = latest.sendingState as? TdApi.MessageSendingStateFailed
            if (failed != null) {
                check(failed.canRetry) {
                    "Telegram rejected this upload and marked it as non-retryable. The encrypted staging copy was retained."
                }
                val retryDelay = (failed.retryAfter * 1_000.0).toLong().coerceAtLeast(500L)
                delay(retryDelay)
                val resent = sendRequest(
                    TdApi.ResendMessages(channelId, longArrayOf(messageId), null, 0L)
                ) as? TdApi.Messages
                message = resent?.messages?.firstOrNull()
                    ?: error("Telegram could not resume the failed upload. The encrypted staging copy was retained.")
                messageId = message.id
                onMessageQueued(messageId)
                continue
            }

            // Do not time out and delete the local source on transient network loss.
            // TDLib continues/retries the pending send; the durable source remains available.
            delay(500L)
        }
    }

    private fun isTelegramMessageNotFound(failure: Exception): Boolean {
        val message = failure.message.orEmpty()
        return Regex("""(?:request failed\s*\(404\)|\b404\b.*not found|not found.*\b404\b)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(message)
    }

    private suspend fun findRecentEncryptedMessage(
        channelId: Long,
        opaqueFileName: String
    ): TdApi.Message? {
        // Search older pages too: a delayed recovery must not duplicate a file that
        // has moved beyond the newest 100 messages in a busy Cloud channel.
        var fromMessageId = 0L
        while (true) {
            val history = sendRequest(
                TdApi.GetChatHistory(channelId, fromMessageId, 0, 100, false)
            ) as? TdApi.Messages ?: return null
            if (history.messages.isEmpty()) return null
            history.messages.firstOrNull { candidate ->
                val document = (candidate.content as? TdApi.MessageDocument)?.document
                document?.fileName == opaqueFileName
            }?.let { return it }

            val oldestMessageId = history.messages.minOfOrNull { it.id } ?: return null
            if (oldestMessageId <= 0L ||
                (fromMessageId != 0L && oldestMessageId >= fromMessageId)) return null
            fromMessageId = oldestMessageId
        }
    }


    /**
     * Lists completed encrypted Cloud catalog snapshots in this verified private channel.
     * Catalog documents use a reserved opaque filename namespace and are never confused
     * with ordinary user files or the separate Private Vault manifest.
     */
    suspend fun findPrivateCloudCatalogDocuments(
        channelId: Long,
        preferredMessageId: Long? = null,
        includeOlderSnapshots: Boolean = false
    ): List<TelegramRemoteDocument> {
        awaitReady()
        require(channelId != 0L)
        requirePrivateChannel(channelId)
        val found = mutableListOf<TelegramRemoteDocument>()
        var fromMessageId = 0L
        var pageCount = 0
        while (true) {
            val history = sendRequest(
                TdApi.GetChatHistory(channelId, fromMessageId, 0, 100, false)
            ) as? TdApi.Messages ?: error("Telegram did not return Cloud channel history.")
            if (history.messages.isEmpty()) break
            var checkpointReached = false
            for (message in history.messages) {
                val document = (message.content as? TdApi.MessageDocument)?.document
                if (document != null && TelegramCloudCatalogLocator.isCatalogFileName(document.fileName)) {
                    val remote = document.document
                    if (remote.remote.isUploadingCompleted && remote.remote.id.isNotBlank() && remote.size > 0L) {
                        found += TelegramRemoteDocument(
                            chatId = channelId,
                            messageId = message.id,
                            remoteFileId = remote.remote.id,
                            sizeBytes = remote.size,
                            opaqueFileName = document.fileName
                        )
                        if (!includeOlderSnapshots) break
                    }
                }
                if (preferredMessageId != null && message.id == preferredMessageId) {
                    checkpointReached = true
                    break
                }
            }
            if (checkpointReached || !shouldContinueCloudCatalogHistoryScan(includeOlderSnapshots, found.isNotEmpty())) break
            val oldestMessageId = history.messages.minOfOrNull { it.id } ?: break
            if (oldestMessageId <= 0L ||
                (fromMessageId != 0L && oldestMessageId >= fromMessageId)) break
            fromMessageId = oldestMessageId
            pageCount += 1
            check(pageCount <= 10_000) {
                "Telegram Cloud catalog recovery exceeded the safety page limit."
            }
        }
        return found.sortedByDescending { it.messageId }
    }

    /**
     * Deletes one historical catalogue snapshot only after its reserved metadata
     * filename and all remote identifiers/sizes have been revalidated.
     */
    suspend fun deleteVerifiedCloudCatalogSnapshot(document: TelegramRemoteDocument) {
        awaitReady()
        require(document.chatId != 0L && document.messageId > 0L)
        require(TelegramCloudCatalogLocator.isCatalogFileName(document.opaqueFileName))
        require(document.remoteFileId.isNotBlank() && document.sizeBytes > 0L)
        requirePrivateChannel(document.chatId)

        val message = try {
            sendRequest(TdApi.GetMessage(document.chatId, document.messageId)) as? TdApi.Message
        } catch (failure: Exception) {
            if (isMissingTelegramMessage(failure)) return
            throw failure
        } ?: return
        val content = (message.content as? TdApi.MessageDocument)?.document
            ?: error("The selected catalogue snapshot is no longer a document.")
        check(TelegramCloudCatalogLocator.isCatalogFileName(content.fileName) &&
            content.fileName == document.opaqueFileName) {
            "Telegram catalogue snapshot filename changed; cleanup was stopped."
        }
        check(content.document.remote.isUploadingCompleted &&
            content.document.remote.id == document.remoteFileId &&
            content.document.size == document.sizeBytes) {
            "Telegram catalogue snapshot reference or size changed; cleanup was stopped."
        }
        try {
            val result = sendRequest(TdApi.DeleteMessages(document.chatId, longArrayOf(document.messageId), true))
            check(result is TdApi.Ok) { "Telegram did not confirm old catalogue snapshot cleanup." }
        } catch (failure: Exception) {
            if (!isMissingTelegramMessage(failure)) throw failure
        }
    }

    /**
     * Removes a stale upload message before a re-keyed retry. The message is deleted
     * only after its private-channel location, opaque filename and expected encrypted
     * size match the durable queue record. A missing message is already clean.
     */
    suspend fun deletePendingEncryptedUpload(
        channelId: Long,
        messageId: Long?,
        expectedOpaqueFileName: String,
        expectedEncryptedSizeBytes: Long,
        expectedRemoteFileId: String? = null
    ) {
        awaitReady()
        require(channelId != 0L && expectedEncryptedSizeBytes > 0L)
        require(expectedOpaqueFileName.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$")))
        requirePrivateChannel(channelId)

        val matches = linkedMapOf<Long, TdApi.Message>()
        messageId?.takeIf { it > 0L }?.let { id ->
            val byId = try {
                sendRequest(TdApi.GetMessage(channelId, id)) as? TdApi.Message
            } catch (failure: Exception) {
                if (isMissingTelegramMessage(failure)) null else throw failure
            }
            if (byId != null) {
                val document = (byId.content as? TdApi.MessageDocument)?.document
                    ?: error("The stale Telegram upload message is not an encrypted document.")
                check(isMatchingPendingEncryptedUploadCleanup(
                    document.fileName,
                    document.document.size,
                    document.document.remote.id,
                    expectedOpaqueFileName,
                    expectedEncryptedSizeBytes,
                    expectedRemoteFileId
                )) { "The Telegram upload message identity or size changed; cleanup was stopped." }
                matches[byId.id] = byId
            }
        }

        // Remove every duplicate carrying the old opaque name, not just the last
        // message ID saved by the worker. Do not mutate the channel until the full
        // history scan and every candidate validation have completed.
        var fromMessageId = 0L
        var pageCount = 0
        while (true) {
            val history = sendRequest(
                TdApi.GetChatHistory(channelId, fromMessageId, 0, 100, false)
            ) as? TdApi.Messages ?: error("Telegram did not return channel history for stale upload cleanup.")
            if (history.messages.isEmpty()) break
            history.messages.forEach { candidate ->
                val document = (candidate.content as? TdApi.MessageDocument)?.document
                if (document?.fileName == expectedOpaqueFileName) {
                    check(isMatchingPendingEncryptedUploadCleanup(
                        document.fileName,
                        document.document.size,
                        document.document.remote.id,
                        expectedOpaqueFileName,
                        expectedEncryptedSizeBytes,
                        null
                    )) { "A Telegram message with the old upload name has a different identity or size; cleanup was stopped." }
                    matches[candidate.id] = candidate
                }
            }
            val oldestMessageId = history.messages.minOfOrNull { it.id } ?: break
            if (oldestMessageId <= 0L ||
                (fromMessageId != 0L && oldestMessageId >= fromMessageId)) break
            fromMessageId = oldestMessageId
            pageCount += 1
            check(pageCount <= 10_000) {
                "Telegram channel history exceeded the safety limit during stale upload cleanup."
            }
        }

        matches.keys.toList().chunked(100).forEach { messageIds ->
            try {
                val result = sendRequest(TdApi.DeleteMessages(channelId, messageIds.toLongArray(), true))
                check(result is TdApi.Ok) { "Telegram did not confirm stale upload cleanup." }
            } catch (failure: Exception) {
                if (!isMissingTelegramMessage(failure)) throw failure
            }
        }
    }

    /**
     * Deletes one ordinary Cloud document only after all authenticated remote metadata
     * matches the selected catalogue entry. This affects only this account's channel.
     */
    /**
     * Confirms that a catalogue entry still points to the same completed Telegram document.
     * Returns false only when Telegram confirms the message is missing; mismatched metadata
     * or an inaccessible channel fails closed so an uncertain entry never triggers a duplicate.
     */
    suspend fun isVerifiedCloudDocumentPresent(
        channelId: Long,
        messageId: Long,
        expectedOpaqueFileName: String,
        expectedRemoteFileId: String,
        expectedEncryptedSizeBytes: Long
    ): Boolean {
        awaitReady()
        require(channelId != 0L && messageId > 0L)
        require(expectedOpaqueFileName.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$")))
        require(expectedRemoteFileId.isNotBlank() && expectedEncryptedSizeBytes > 0L)
        requirePrivateChannel(channelId)
        val message = try {
            sendRequest(TdApi.GetMessage(channelId, messageId)) as? TdApi.Message
        } catch (failure: Exception) {
            if (isMissingTelegramMessage(failure)) return false
            throw failure
        } ?: return false
        val document = (message.content as? TdApi.MessageDocument)?.document
            ?: error("The catalogue entry points to a Telegram message that is not a document.")
        check(document.fileName == expectedOpaqueFileName) {
            "The saved Cloud file name no longer matches its catalogue entry. Upload stopped for safety."
        }
        check(document.document.remote.isUploadingCompleted &&
            document.document.remote.id == expectedRemoteFileId &&
            document.document.size == expectedEncryptedSizeBytes
        ) {
            "The saved Cloud file reference or size changed. Upload stopped for safety."
        }
        return true
    }

    suspend fun deleteVerifiedCloudDocument(
        channelId: Long,
        messageId: Long,
        expectedOpaqueFileName: String,
        expectedRemoteFileId: String,
        expectedEncryptedSizeBytes: Long
    ) {
        awaitReady()
        require(channelId != 0L && messageId != 0L)
        require(expectedOpaqueFileName.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$")))
        require(expectedRemoteFileId.isNotBlank() && expectedEncryptedSizeBytes > 0L)
        requirePrivateChannel(channelId)

        val message = try {
            sendRequest(TdApi.GetMessage(channelId, messageId)) as? TdApi.Message
        } catch (failure: Exception) {
            if (isMissingTelegramMessage(failure)) return
            throw failure
        } ?: return // A prior delete may have removed this message before catalogue repair.
        val document = (message.content as? TdApi.MessageDocument)?.document
            ?: error("The selected Telegram Cloud message is not a document.")
        check(document.fileName == expectedOpaqueFileName) {
            "Telegram Cloud file name does not match its authenticated catalogue entry."
        }
        check(document.document.remote.isUploadingCompleted &&
            document.document.remote.id == expectedRemoteFileId &&
            document.document.size == expectedEncryptedSizeBytes
        ) {
            "Telegram Cloud file reference or size changed after the gallery was loaded."
        }

        try {
            val result = sendRequest(TdApi.DeleteMessages(channelId, longArrayOf(messageId), true))
            check(result is TdApi.Ok) {
                "Telegram did not confirm deletion of the selected Cloud file."
            }
        } catch (failure: Exception) {
            if (!isMissingTelegramMessage(failure)) throw failure
            // The message disappeared after validation; deletion is already complete.
        }
    }

    /**
     * Returns whether the verified Cloud channel still contains ordinary user documents.
     * Used to warn when every encrypted catalogue snapshot is missing or unreadable.
     */
    suspend fun hasOrdinaryCloudDocuments(
        channelId: Long,
        knownPendingMessageIds: Set<Long> = emptySet()
    ): Boolean {
        awaitReady()
        require(channelId != 0L)
        requirePrivateChannel(channelId)
        var fromMessageId = 0L
        var pageCount = 0
        while (true) {
            val history = sendRequest(
                TdApi.GetChatHistory(channelId, fromMessageId, 0, 100, false)
            ) as? TdApi.Messages ?: error("Telegram did not return Cloud channel history.")
            if (history.messages.isEmpty()) return false
            val hasFiles = history.messages.any { message ->
                val document = (message.content as? TdApi.MessageDocument)?.document ?: return@any false
                isUntrackedCloudOrdinaryMessage(message.id, knownPendingMessageIds) &&
                    !TelegramCloudCatalogLocator.isCatalogFileName(document.fileName) &&
                    document.fileName != TelegramCloudPasswordVerifierLocator.OPAQUE_FILE_NAME
            }
            if (hasFiles) return true
            val oldestMessageId = history.messages.minOfOrNull { it.id } ?: return false
            if (oldestMessageId <= 0L ||
                (fromMessageId != 0L && oldestMessageId >= fromMessageId)) return false
            fromMessageId = oldestMessageId
            pageCount += 1
            check(pageCount <= 10_000) {
                "Telegram Cloud file discovery exceeded the safety page limit."
            }
        }
    }

    private fun isMissingTelegramMessage(failure: Throwable): Boolean =
        isTelegramMessageAlreadyMissing(failure.message.orEmpty())

    /**
     * Downloads one ordinary Cloud document only when every authenticated catalogue
     * reference matches the current Telegram message metadata.
     */
    suspend fun downloadVerifiedCloudDocument(
        channelId: Long,
        messageId: Long,
        expectedOpaqueFileName: String,
        expectedRemoteFileId: String,
        expectedEncryptedSizeBytes: Long,
        destination: File,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        cancelRemoteDownloadOnCancellation: Boolean = false
    ): Long {
        require(expectedOpaqueFileName.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$")))
        require(expectedRemoteFileId.isNotBlank() && expectedEncryptedSizeBytes > 0L)
        val message = sendRequest(TdApi.GetMessage(channelId, messageId)) as? TdApi.Message
            ?: error("The selected Telegram Cloud file message was not found.")
        val document = (message.content as? TdApi.MessageDocument)?.document
            ?: error("The selected Telegram Cloud message is not a document.")
        check(document.fileName == expectedOpaqueFileName) {
            "Telegram Cloud file name does not match its authenticated catalogue entry."
        }
        val remote = document.document.remote
        val uploadCompleted = remote.isUploadingCompleted
        val remoteIdMatches = remote.id == expectedRemoteFileId
        val remoteIdBlank = remote.id.isBlank()
        val encryptedSizeMatches = document.document.size == expectedEncryptedSizeBytes
        Log.w(
            "TelegramCloudPreview",
            "Preview metadata: messageIdMatches=${message.id == messageId}, " +
                "uploadCompleted=$uploadCompleted, remoteIdBlank=$remoteIdBlank, " +
                "remoteIdMatches=$remoteIdMatches, encryptedSizeMatches=$encryptedSizeMatches, " +
                "opaqueNameMatches=${document.fileName == expectedOpaqueFileName}"
        )
        check(isMatchingVerifiedCloudPreviewDocumentMetadata(
            actualFileName = document.fileName,
            actualMessageId = message.id,
            actualSizeBytes = document.document.size,
            actualRemoteFileId = remote.id,
            actualUploadCompleted = uploadCompleted,
            expectedFileName = expectedOpaqueFileName,
            expectedMessageId = messageId,
            expectedSizeBytes = expectedEncryptedSizeBytes
        )) {
            "Telegram Cloud file name, message identity or encrypted size changed after the gallery was loaded."
        }
        return downloadEncryptedDocument(
            channelId,
            messageId,
            destination,
            onProgress,
            cancelRemoteDownloadOnCancellation,
            requireUploadCompleted = false
        ).also { downloaded ->
            check(downloaded == expectedEncryptedSizeBytes) {
                "Downloaded Telegram Cloud file size does not match its authenticated catalogue entry."
            }
        }
    }

    /** Downloads a channel document to a caller-owned temporary destination. */
    suspend fun downloadEncryptedDocument(
        channelId: Long,
        messageId: Long,
        destination: File,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        cancelRemoteDownloadOnCancellation: Boolean = false,
        requireUploadCompleted: Boolean = true
    ): Long {
        require(channelId != 0L && messageId != 0L)
        require(destination.parentFile?.isDirectory == true)
        require(!destination.exists())
        val message = sendRequest(TdApi.GetMessage(channelId, messageId)) as? TdApi.Message
            ?: error("Telegram backup message was not found.")
        val content = message.content as? TdApi.MessageDocument
            ?: error("Telegram message is not an encrypted Vault document.")
        val remoteFile = content.document.document
        check(!requireUploadCompleted || remoteFile.remote.isUploadingCompleted) {
            "Telegram backup upload is not complete."
        }
        var lastFailure: Exception? = null
        for (attempt in 1..TelegramDownloadRetryPolicy.MAX_ATTEMPTS) {
            try {
                // TDLib retains its managed partial download; requesting the same file again
                // lets it continue rather than creating a second remote transfer.
                val requested = sendRequest(
                    TdApi.DownloadFile(remoteFile.id, 32, 0L, 0L, true)
                ) as? TdApi.File ?: error("Telegram did not return the downloaded backup file.")
                val downloaded = withTimeout(120_000L) {
                    var current = requested
                    while (!current.local.isDownloadingCompleted) {
                        onProgress(current.local.downloadedSize, remoteFile.size)
                        current = sendRequest(TdApi.GetFile(requested.id)) as? TdApi.File
                            ?: error("Telegram could not report encrypted backup download progress.")
                        onProgress(current.local.downloadedSize, remoteFile.size)
                        if (!current.local.isDownloadingCompleted) delay(300L)
                    }
                    current
                }
                onProgress(remoteFile.size, remoteFile.size)
                check(downloaded.local.path.isNotBlank()) {
                    "Telegram completed the download without a local encrypted file."
                }
                val source = File(downloaded.local.path)
                check(source.isFile && source.length() == remoteFile.size) {
                    "Downloaded encrypted backup failed its size check."
                }
                FileOutputStream(destination).use { output ->
                    source.inputStream().use { input -> input.copyTo(output) }
                    output.fd.sync()
                }
                check(destination.length() == remoteFile.size) {
                    "Downloaded encrypted backup size verification failed."
                }
                return destination.length()
            } catch (timeout: TimeoutCancellationException) {
                destination.delete()
                // Distinguish this method's per-attempt timeout (which may retry)
                // from cancellation by the caller's larger preview timeout.
                if (cancelRemoteDownloadOnCancellation && !currentCoroutineContext().isActive) {
                    withContext(NonCancellable) {
                        runCatching { sendRequest(TdApi.CancelDownloadFile(remoteFile.id, false)) }
                    }
                    throw timeout
                }
                lastFailure = timeout
                if (attempt == TelegramDownloadRetryPolicy.MAX_ATTEMPTS) throw timeout
                delay(TelegramDownloadRetryPolicy.delayMillis(attempt))
            } catch (cancelled: CancellationException) {
                destination.delete()
                if (cancelRemoteDownloadOnCancellation) {
                    withContext(NonCancellable) {
                        runCatching { sendRequest(TdApi.CancelDownloadFile(remoteFile.id, false)) }
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                destination.delete()
                if (!TelegramDownloadRetryPolicy.shouldRetry(attempt, failure)) throw failure
                lastFailure = failure
                delay(TelegramDownloadRetryPolicy.delayMillis(attempt))
            }
        }
        throw lastFailure ?: IOException("Telegram download failed after retrying.")
    }

    private suspend fun requirePrivateChannel(channelId: Long) {
        val chat = sendRequest(TdApi.GetChat(channelId)) as? TdApi.Chat
            ?: error("Telegram Vault channel was not found.")
        val channelType = chat.type as? TdApi.ChatTypeSupergroup
            ?: error("The saved Telegram Vault destination is not a channel.")
        check(channelType.isChannel) { "The saved Telegram Vault destination is not a channel." }
        val supergroup = sendRequest(TdApi.GetSupergroup(channelType.supergroupId)) as? TdApi.Supergroup
            ?: error("Telegram could not verify the Vault channel privacy settings.")
        val usernames = supergroup.usernames
        check(
            usernames == null ||
                (usernames.activeUsernames.isEmpty() &&
                    usernames.editableUsername.isBlank() &&
                    usernames.collectibleUsernames.isEmpty())
        ) { "The Habib Storage Vault channel is public. Remove its public username before uploading backups." }
    }

    private suspend fun sendRequest(function: TdApi.Function<*>): TdApi.Object {
        val active = tdClient ?: error("Telegram TDLib session has not been started.")
        return suspendCancellableCoroutine<TdApi.Object> { continuation ->
            val completed = AtomicBoolean(false)
            continuation.invokeOnCancellation {
                completed.compareAndSet(false, true)
            }
            active.send(function, Client.ResultHandler { result ->
                if (!completed.compareAndSet(false, true)) return@ResultHandler
                if (result is TdApi.Error) {
                    // A failed request is not proof that the Telegram account logged out.
                    // Keep authorization state intact across transient network interruptions.
                    val description = errorDescription(result)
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
        lastAuthorizationState = state
        runCatching { stateListener?.invoke(state) }
    }
}

private data class UploadMessageKey(val chatId: Long, val messageId: Long)

/** Metadata returned only after TDLib reports the encrypted document fully uploaded. */
data class TelegramRemoteDocument(
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val sizeBytes: Long,
    val opaqueFileName: String
)
