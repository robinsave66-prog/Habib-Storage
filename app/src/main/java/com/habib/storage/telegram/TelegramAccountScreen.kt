package com.habib.storage.telegram

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.QRCodeWriter
import com.habib.storage.cloud.AndroidVaultImportServiceFactory
import com.habib.storage.cloud.CloudConnectionState
import com.habib.storage.cloud.CloudProvider
import com.habib.storage.cloud.TelegramAccountDataCleaner
import com.habib.storage.cloud.TelegramAccountDeletionGate
import com.habib.storage.cloud.SharedPreferencesCloudAccountRepository
import com.habib.storage.cloud.TelegramVaultChannelRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun shouldClearTelegramAccountData(
    previousTelegramUserId: String?,
    authenticatedTelegramUserId: String
): Boolean {
    val previous = previousTelegramUserId?.takeIf { it.isNotBlank() }
    return previous != null && previous != authenticatedTelegramUserId
}

internal fun findDuplicateTelegramAccount(
    accounts: List<com.habib.storage.cloud.CloudAccount>,
    currentAccountId: String,
    authenticatedTelegramUserId: String
): com.habib.storage.cloud.CloudAccount? = accounts.firstOrNull { account ->
    account.provider == CloudProvider.TELEGRAM &&
        account.id != currentAccountId &&
        account.providerAccountId == authenticatedTelegramUserId
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelegramAccountScreen(accountId: String, onBack: () -> Unit, onOpenCloudGallery: () -> Unit = {}) {
    val context = LocalContext.current
    val repository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val account = remember(accountId, repository) {
        repository.getAccounts().firstOrNull { it.id == accountId && it.provider == CloudProvider.TELEGRAM }
    }
    if (TelegramAccountDeletionGate.isDeleting(context, accountId)) {
        TelegramAccountRecoveryScreen(
            accountId = accountId,
            accountName = account?.displayName ?: "Telegram Account",
            accountExists = account != null,
            onBack = onBack
        )
        return
    }

    if (account == null) {
        Scaffold(topBar = { TopAppBar(title = { Text("Telegram Account") }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") }
        }) }) { padding ->
            Text("Telegram account was not found.", Modifier.padding(padding).padding(20.dp))
        }
        return
    }

    val client = remember(context, accountId) {
        TelegramTdLibSessionRegistry.getOrCreate(context.applicationContext, accountId)
    }
    val scope = rememberCoroutineScope()
    var authState by remember(accountId) { mutableStateOf<TelegramAuthorizationState?>(null) }
    var lastInteractiveState by remember(accountId) { mutableStateOf<TelegramAuthorizationState?>(null) }
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var emailCode by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var firstName by remember { mutableStateOf("") }
    var lastName by remember { mutableStateOf("") }
    var termsAccepted by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var qrStatusMessage by remember(accountId) { mutableStateOf<String?>(null) }
    var recoveryCandidates by remember(accountId) { mutableStateOf<List<TelegramVaultChannelCandidate>>(emptyList()) }
    var recoveryPassword by remember(accountId) { mutableStateOf("") }
    var pendingRestoreCandidate by remember(accountId) { mutableStateOf<TelegramVaultChannelCandidate?>(null) }
    var recoveryMessage by remember(accountId) { mutableStateOf<String?>(null) }
    var recoverySearchComplete by remember(accountId) { mutableStateOf(false) }
    var recoverySearchInProgress by remember(accountId) { mutableStateOf(false) }
    var showLogoutConfirmation by remember(accountId) { mutableStateOf(false) }
    var showChangePhoneConfirmation by remember(accountId) { mutableStateOf(false) }
    var identityVerified by remember(accountId) { mutableStateOf(false) }

    val recoveryStateStore = remember(context) { TelegramVaultRecoveryStateStore(context) }
    val vaultChannelRepository = remember(context) { TelegramVaultChannelRepository(context) }
    var showChannelRecoveryConfirmation by remember(accountId) { mutableStateOf(false) }
    var channelRecoveryMessage by remember(accountId) { mutableStateOf<String?>(null) }

    LaunchedEffect(client, accountId) {
        val loadedState = withContext(Dispatchers.IO) {
            runCatching { recoveryStateStore.load(accountId) }
        }
        val savedState = loadedState.getOrElse {
            error = it.message ?: "Could not read the encrypted Telegram recovery state."
            TelegramVaultRecoveryState()
        }
        recoveryCandidates = savedState.candidates
        recoverySearchComplete = savedState.searchComplete
        client.setAuthorizationStateListener { next ->
            Handler(Looper.getMainLooper()).post { authState = next }
        }
        runCatching {
            withContext(Dispatchers.IO) {
                client.start(TelegramApiCredentials.fromBuildConfig(), TelegramSessionLocation.forAccount(accountId))
            }
        }.onFailure {
            error = it.message ?: "Telegram could not be initialized. Check the app's Telegram API configuration."
            authState = TelegramAuthorizationState.Failed(error!!)
        }
    }

    LaunchedEffect(authState) {
        if (authState != null && authState !is TelegramAuthorizationState.Failed &&
            authState != TelegramAuthorizationState.Closing && authState != TelegramAuthorizationState.Closed) {
            lastInteractiveState = authState
        }
        when (authState) {
            TelegramAuthorizationState.Ready -> {
                try {
                    val telegramUserId = withContext(Dispatchers.IO) { client.getAuthenticatedUserId() }
                    val beforeLogin = repository.getAccounts().firstOrNull { it.id == accountId }
                    val duplicate = findDuplicateTelegramAccount(
                        repository.getAccounts(),
                        accountId,
                        telegramUserId
                    )
                    if (duplicate != null) {
                        identityVerified = false
                        lastInteractiveState = null
                        val reason = "This Telegram account is already added as ${duplicate.displayName}. Use the existing account instead."
                        error = reason
                        authState = TelegramAuthorizationState.Failed(reason)
                        // Run logout outside this authState-keyed effect: TDLib emits LoggingOut
                        // during close, which would otherwise cancel this cleanup coroutine.
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    TelegramAccountDataCleaner(context).rejectDuplicateIdentity(accountId)
                                }
                                lastInteractiveState = null
                            }.onFailure { failure ->
                                error = "$reason Session cleanup also needs attention: ${failure.message ?: "unknown error"}"
                            }
                            authState = TelegramAuthorizationState.Failed(reason)
                        }
                        return@LaunchedEffect
                    }
                    if (shouldClearTelegramAccountData(beforeLogin?.providerAccountId, telegramUserId)) {
                        withContext(Dispatchers.IO) {
                            TelegramAccountDataCleaner(context).replaceIdentity(accountId, telegramUserId)
                        }
                        recoveryCandidates = emptyList()
                        recoverySearchComplete = false
                        recoveryMessage = "A different Telegram account was detected. Previous account-specific restore and upload details were cleared."
                    }
                    val latest = repository.getAccounts().firstOrNull { it.id == accountId }
                    if (latest != null) repository.saveAccount(
                        latest.copy(
                            providerAccountId = telegramUserId,
                            accountHint = null,
                            connectionState = CloudConnectionState.CONNECTED,
                            connectedAtEpochMillis = System.currentTimeMillis()
                        )
                    )
                    identityVerified = true
                } catch (failure: Exception) {
                    identityVerified = false
                    val reason = "Could not verify which Telegram account is signed in: ${failure.message ?: "identity check failed"}"
                    error = reason
                    authState = TelegramAuthorizationState.Failed(reason)
                    return@LaunchedEffect
                }
                if (!recoverySearchComplete && !recoverySearchInProgress) {
                    recoverySearchInProgress = true
                    recoveryMessage = "Checking this Telegram account for an existing encrypted Habib Storage Vault backup…"
                    try {
                        val found = withContext(Dispatchers.IO) {
                            client.discoverPrivateVaultManifestChannels()
                        }
                        withContext(Dispatchers.IO) {
                            recoveryStateStore.save(
                                accountId,
                                TelegramVaultRecoveryState(searchComplete = true, candidates = found)
                            )
                        }
                        recoveryCandidates = found
                        recoverySearchComplete = true
                        recoveryMessage = if (found.isEmpty()) {
                            "No previous Vault backup was found in this Telegram account. This first check is saved; reconnecting this account will not search again."
                        } else {
                            "Found ${found.size} encrypted Vault backup(s). Your recovery choices are saved on this device; you can restore later with the original Vault password."
                        }
                    } catch (failure: Exception) {
                        recoveryMessage = "Could not complete the first Vault backup check: ${failure.message ?: "Telegram search failed"}. It will retry the next time this account is connected."
                    } finally {
                        recoverySearchInProgress = false
                    }
                } else if (recoverySearchComplete && recoveryCandidates.isNotEmpty()) {
                    recoveryMessage = "A previously found Vault backup is waiting. It was not searched again."
                } else if (recoverySearchComplete) {
                    recoveryMessage = "This Telegram account has already been checked for an old Vault backup. No new search is needed."
                }
            }
            TelegramAuthorizationState.LoggingOut, TelegramAuthorizationState.WaitingForPhoneNumber -> {
                identityVerified = false
                val latest = repository.getAccounts().firstOrNull { it.id == accountId }
                if (latest != null && latest.connectionState == CloudConnectionState.CONNECTED) {
                    repository.saveAccount(latest.copy(connectionState = CloudConnectionState.DISCONNECTED, connectedAtEpochMillis = null))
                }
            }
            else -> Unit
        }
    }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            runCatching { action() }.onFailure {
                error = it.message ?: "Telegram sign-in request failed."
            }
            busy = false
        }
    }

    LaunchedEffect(client, authState) {
        if (authState !is TelegramAuthorizationState.WaitingForQrCode) {
            qrStatusMessage = null
            return@LaunchedEffect
        }
        qrStatusMessage = "Waiting for approval. Telegram status is checked automatically."
        while (isActive) {
            delay(2_000L)
            try {
                withContext(Dispatchers.IO) {
                    client.refreshAuthorizationState()
                }
                qrStatusMessage = "Waiting for approval. Keep this QR screen open."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep polling through temporary network failures; TDLib updates may
                // still complete the login while a state refresh is being retried.
                qrStatusMessage = "Connection interrupted. Retrying the Telegram status check…"
            }
        }
    }

    val displayedState = if (authState is TelegramAuthorizationState.Failed) lastInteractiveState ?: authState else authState
    val shouldReturnToPhoneEntry = shouldReturnToPhoneNumberEntry(displayedState)

    fun handleBack() {
        if (shouldReturnToPhoneEntry) {
            perform {
                withContext(Dispatchers.IO) { client.returnToPhoneNumberEntry() }
                phone = ""
                code = ""
                email = ""
                emailCode = ""
                password = ""
                showPassword = false
            }
        } else {
            onBack()
        }
    }

    BackHandler(enabled = shouldReturnToPhoneEntry) { if (!busy) handleBack() }

    val stateTitle = when (displayedState) {
        TelegramAuthorizationState.WaitingForPhoneNumber -> "Enter your phone number"
        TelegramAuthorizationState.WaitingForCode -> "Enter Telegram login code"
        is TelegramAuthorizationState.WaitingForEmailAddress -> "Email verification required"
        is TelegramAuthorizationState.WaitingForEmailCode -> "Enter email verification code"
        is TelegramAuthorizationState.WaitingForQrCode -> "Scan this QR code with Telegram"
        TelegramAuthorizationState.WaitingForPassword -> "Two-Step Verification"
        is TelegramAuthorizationState.WaitingForRegistration -> "Complete Telegram profile"
        TelegramAuthorizationState.Ready -> "Telegram connected"
        TelegramAuthorizationState.LoggingOut -> "Signing out"
        TelegramAuthorizationState.Closing -> "Closing Telegram session…"
        TelegramAuthorizationState.Closed -> "Session closed"
        is TelegramAuthorizationState.Failed -> "Sign-in needs attention"
        null -> "Connecting to Telegram…"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(account.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = { if (!busy) handleBack() }, enabled = !busy) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") } }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("Telegram Personal Account", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(stateTitle, fontWeight = FontWeight.SemiBold)
                    Text("This account has its own encrypted TDLib session on this device.", color = Color.DarkGray, fontSize = 12.sp)
                }
            }

            when (val state = displayedState) {
                null, TelegramAuthorizationState.Closing -> CircularProgressIndicator()
                TelegramAuthorizationState.WaitingForPhoneNumber -> {
                    OutlinedTextField(phone, { phone = it }, Modifier.fillMaxWidth(), label = { Text("Phone number (+country code)") }, singleLine = true)
                    Button(onClick = { perform { client.submitPhoneNumber(phone) } }, enabled = !busy && phone.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Continue with phone") }
                    OutlinedButton(onClick = { perform { client.requestQrCodeAuthentication() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.QrCode2, null); Text("  Use QR Login")
                    }
                }
                TelegramAuthorizationState.WaitingForCode -> {
                    OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("Login code") }, singleLine = true)
                    Button(onClick = { perform { client.submitAuthenticationCode(code) } }, enabled = !busy && code.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Verify code") }
                    OutlinedButton(onClick = { perform { client.resendAuthenticationCode() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Resend code")
                    }
                    TextButton(onClick = { showChangePhoneConfirmation = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Change phone number")
                    }
                }
                is TelegramAuthorizationState.WaitingForEmailAddress -> {
                    Text("Telegram requested an email address for this login.")
                    OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), label = { Text("Email address") }, singleLine = true)
                    Button(onClick = { perform { client.submitEmailAddress(email) } }, enabled = !busy && email.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Send email code") }
                }
                is TelegramAuthorizationState.WaitingForEmailCode -> {
                    Text(if (state.emailPattern.isNotBlank()) "Code sent to ${state.emailPattern}" else "Enter the code sent by Telegram.")
                    OutlinedTextField(emailCode, { emailCode = it }, Modifier.fillMaxWidth(), label = { Text("Email code") }, singleLine = true)
                    Button(onClick = { perform { client.submitEmailCode(emailCode) } }, enabled = !busy && emailCode.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Verify email code") }
                }
                is TelegramAuthorizationState.WaitingForQrCode -> {
                    val bitmap = remember(state.loginLink) { createTelegramQrBitmap(state.loginLink) }
                    if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = "Telegram login QR code", modifier = Modifier.size(240.dp).align(Alignment.CenterHorizontally))
                    Text("On another device, open Telegram → Settings → Devices → Link Desktop Device, then scan this code.", fontSize = 13.sp)
                    qrStatusMessage?.let { Text(it, color = Color(0xFF176B3A), fontSize = 12.sp) }
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(state.loginLink))) }
                            .onFailure { error = "Could not open the Telegram login link on this device." }
                    }) { Text("Open Telegram login link") }
                    OutlinedButton(onClick = { perform { client.requestQrCodeAuthentication() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh QR code") }
                }
                TelegramAuthorizationState.WaitingForPassword -> {
                    OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("2-Step Verification password") }, singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = { TextButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") } })
                    Button(onClick = {
                        val secret = password.toCharArray()
                        password = ""
                        perform { client.submitTwoStepVerificationPassword(secret) }
                    }, enabled = !busy && password.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Verify password") }
                }
                is TelegramAuthorizationState.WaitingForRegistration -> {
                    OutlinedTextField(firstName, { firstName = it }, Modifier.fillMaxWidth(), label = { Text("First name") }, singleLine = true)
                    OutlinedTextField(lastName, { lastName = it }, Modifier.fillMaxWidth(), label = { Text("Last name (optional)") }, singleLine = true)
                    state.termsOfServiceText?.takeIf { it.isNotBlank() }?.let { terms ->
                        Text("Telegram Terms of Service", fontWeight = FontWeight.Bold)
                        Text(terms, fontSize = 12.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = termsAccepted, onCheckedChange = { termsAccepted = it })
                            Text("I have read and accept Telegram's terms")
                        }
                    }
                    if (state.minimumAge > 0) Text("Minimum age required: ${state.minimumAge}")
                    Button(onClick = { perform { client.registerUser(firstName, lastName, state.termsOfServiceText.isNullOrBlank() || termsAccepted) } },
                        enabled = !busy && firstName.isNotBlank() && (state.termsOfServiceText.isNullOrBlank() || termsAccepted), modifier = Modifier.fillMaxWidth()) { Text("Create Telegram account") }
                }
                TelegramAuthorizationState.Ready -> {
                    if (!identityVerified) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("  Verifying the signed-in Telegram account…", fontSize = 12.sp)
                        }
                    } else {
                    Text("Your Telegram account is connected and its TDLib session is saved on this device.")
                    OutlinedButton(onClick = onOpenCloudGallery, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Cloud, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Open Cloud Gallery")
                    }
                    Text("When this account connects for the first time, Habib Storage automatically checks its private channels for an encrypted Vault backup. Other Telegram accounts do not need to be connected.")
                    if (recoverySearchInProgress) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("  Checking for an existing Vault backup…", fontSize = 12.sp)
                        }
                    }
                    if (recoveryCandidates.isNotEmpty()) {
                        OutlinedTextField(
                            value = recoveryPassword,
                            onValueChange = { recoveryPassword = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Original Vault password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                        recoveryCandidates.forEach { candidate ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                    Text(candidate.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("Encrypted manifest: ${candidate.encryptedManifestSizeBytes} bytes", fontSize = 12.sp)
                                    Text(
                                        if (candidate.manifestDateEpochSeconds > 0L) "Backup date: ${java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(candidate.manifestDateEpochSeconds * 1000L))}" else "Backup date: Not available",
                                        fontSize = 12.sp
                                    )
                                    Button(
                                        onClick = { pendingRestoreCandidate = candidate },
                                        enabled = !busy && recoveryPassword.length >= 8,
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("Restore This Vault") }
                                }
                            }
                        }
                    }
                    recoveryMessage?.let { Text(it, color = Color(0xFF176B3A), fontSize = 13.sp) }
                    if (vaultChannelRepository.hasEverSavedChannelReference(accountId)) {
                        OutlinedButton(
                            onClick = { showChannelRecoveryConfirmation = true },
                            enabled = !busy && !recoverySearchInProgress,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Recover missing Vault channel") }
                        channelRecoveryMessage?.let {
                            Text(it, color = Color(0xFF176B3A), fontSize = 12.sp)
                        }
                    }
                    OutlinedButton(
                        onClick = { showLogoutConfirmation = true },
                        enabled = !busy && !recoverySearchInProgress,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Log out of this Telegram account") }
                    }
                }
                TelegramAuthorizationState.LoggingOut -> CircularProgressIndicator()
                TelegramAuthorizationState.Closed -> Text("This session is closed. Return to Cloud Accounts and reopen this account to continue.")
                is TelegramAuthorizationState.Failed -> Unit
            }

            if (busy) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            (error ?: (authState as? TelegramAuthorizationState.Failed)?.reason)?.let {
                Text(it, color = Color(0xFFB3261E), fontSize = 12.sp)
            }
            if (authState is TelegramAuthorizationState.Failed) {
                OutlinedButton(
                    onClick = {
                        perform {
                            client.retryAuthorization(
                                TelegramApiCredentials.fromBuildConfig(),
                                TelegramSessionLocation.forAccount(accountId)
                            )
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Try Again") }
            }
            Spacer(Modifier.height(18.dp))
            Text("Security: OTP and 2-Step Verification passwords are sent directly to TDLib and are not saved in account preferences. Never share login codes or passwords in chat.", color = Color.Gray, fontSize = 11.sp)
        }
    }
    if (showChannelRecoveryConfirmation) {
        AlertDialog(
            onDismissRequest = { if (!busy) showChannelRecoveryConfirmation = false },
            title = { Text("Recover missing Vault channel?") },
            text = {
                Text(
                    "Use this only if the previous Habib Storage Vault channel was permanently deleted, not temporarily unavailable. " +
                        "The next backup will perform a complete private-channel scan. It will reuse one matching encrypted Vault if found, " +
                        "or create one replacement channel only when the scan completes and finds no existing Vault. " +
                        "If Telegram access is incomplete or multiple matches exist, the upload will remain blocked. " +
                        "Your local Vault and previously uploaded Telegram files will not be deleted."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showChannelRecoveryConfirmation = false
                        runCatching { vaultChannelRepository.authorizeChannelRecovery(accountId) }
                            .onSuccess {
                                channelRecoveryMessage = "One-time recovery authorized for this Telegram account. The next Vault backup will validate all existing channels before any replacement is created."
                            }
                            .onFailure {
                                error = it.message ?: "Could not authorize Telegram Vault recovery."
                            }
                    }
                ) { Text("Authorize one-time recovery") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    onClick = { showChannelRecoveryConfirmation = false }
                ) { Text("Cancel") }
            }
        )
    }

    if (showLogoutConfirmation) {
        AlertDialog(
            onDismissRequest = { if (!busy) showLogoutConfirmation = false },
            title = { Text("Log out of Telegram?") },
            text = {
                Text("This will close the Telegram session for this account on this device. You may need to sign in again to use it.")
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showLogoutConfirmation = false
                        perform {
                            withContext(Dispatchers.IO) {
                                TelegramAccountDataCleaner(context).logoutAccount(accountId)
                            }
                            onBack()
                        }
                    }
                ) { Text("Log out") }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirmation = false }) { Text("Cancel") }
            }
        )
    }

    if (showChangePhoneConfirmation) {
        AlertDialog(
            onDismissRequest = { if (!busy) showChangePhoneConfirmation = false },
            title = { Text("Change Telegram phone number?") },
            text = { Text("This signs out the current Telegram account on this device, clears its saved restore/channel/upload details, and returns to phone-number entry. Files already uploaded to Telegram remain in that Telegram account.") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showChangePhoneConfirmation = false
                        perform {
                            val cleaner = TelegramAccountDataCleaner(context)
                            withContext(Dispatchers.IO) {
                                cleaner.beginIdentityChange(accountId)
                            }
                            client.changePhoneNumber()
                            withContext(Dispatchers.IO) {
                                cleaner.finishIdentityChange(accountId)
                            }
                            phone = ""
                            code = ""
                            recoveryCandidates = emptyList()
                            recoverySearchComplete = false
                            identityVerified = false
                        }
                    }
                ) { Text("Change number") }
            },
            dismissButton = {
                TextButton(onClick = { showChangePhoneConfirmation = false }) { Text("Cancel") }
            }
        )
    }

    pendingRestoreCandidate?.let { candidate ->
        AlertDialog(
            onDismissRequest = { if (!busy) pendingRestoreCandidate = null },
            title = { Text("Confirm Vault Restore") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Selected backup: ${candidate.title}", fontWeight = FontWeight.SemiBold)
                    Text(
                        if (candidate.manifestDateEpochSeconds > 0L) "Backup date: ${java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(candidate.manifestDateEpochSeconds * 1000L))}" else "Backup date: Not available",
                        fontSize = 12.sp
                    )
                    Text("Warning: verify the name and date carefully. Choosing the wrong backup can restore a different Vault snapshot. An existing non-empty local Original Vault is protected and will not be overwritten; restore will be blocked instead.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && recoveryPassword.length >= 8, onClick = {
                    val secret = recoveryPassword.toCharArray()
                    perform {
                        withContext(Dispatchers.IO) {
                            AndroidVaultImportServiceFactory(context).restoreTelegramVaultManifest(accountId, candidate, secret)
                        }
                        withContext(Dispatchers.IO) {
                            recoveryStateStore.save(accountId, TelegramVaultRecoveryState(searchComplete = true, candidates = emptyList()))
                        }
                        recoveryCandidates = emptyList()
                        recoveryPassword = ""
                        pendingRestoreCandidate = null
                        recoveryMessage = "Vault recovery completed. Return to Habib Storage and unlock the restored Vault."
                    }
                }) { Text(if (busy) "Restoring…" else "Confirm Restore") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { pendingRestoreCandidate = null }) { Text("Cancel") } }
        )
    }
}

private fun createTelegramQrBitmap(value: String): Bitmap? = runCatching {
    val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2)
    val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 640, 640, hints)
    Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888).also { bitmap ->
        for (y in 0 until 640) for (x in 0 until 640) {
            bitmap.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
}.getOrNull()


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TelegramAccountRecoveryScreen(
    accountId: String,
    accountName: String,
    accountExists: Boolean,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val repository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    fun recover(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        errorMessage = null
        scope.launch {
            runCatching { action() }
                .onSuccess { onBack() }
                .onFailure { errorMessage = it.message ?: "Telegram account recovery failed." }
            busy = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(accountName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !busy) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Account cleanup needs attention", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text(
                "A previous logout or deletion did not finish. Telegram background work remains paused for this account. You can retry cleanup or remove the account completely."
            )
            errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
            Button(
                onClick = {
                    recover {
                        withContext(Dispatchers.IO) {
                            val cleaner = TelegramAccountDataCleaner(context)
                            if (accountExists) {
                                cleaner.logoutAccount(accountId)
                            } else {
                                cleaner.deleteAccount(accountId)
                                repository.removeAccount(accountId)
                                TelegramAccountDeletionGate.complete(context, accountId)
                            }
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (busy) "Retrying…" else "Retry cleanup") }
            if (accountExists) {
                OutlinedButton(
                    onClick = { confirmDelete = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Delete account completely") }
            }
            Text(
                "Already uploaded Telegram files are not deleted. Cleanup affects only this account's local session and app-owned account data.",
                color = Color.Gray,
                fontSize = 11.sp
            )
            if (busy) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmDelete = false },
            title = { Text("Delete this Telegram account?") },
            text = {
                Text("This removes the account from Habib Storage and clears its remaining local session and app data. Files already uploaded to Telegram remain in that Telegram account.")
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        confirmDelete = false
                        recover {
                            withContext(Dispatchers.IO) {
                                TelegramAccountDataCleaner(context).deleteAccount(accountId)
                                check(repository.removeAccount(accountId)) {
                                    "The Telegram account record could not be removed. Cleanup can be retried."
                                }
                                TelegramAccountDeletionGate.complete(context, accountId)
                            }
                        }
                    }
                ) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }, enabled = !busy) { Text("Cancel") }
            }
        )
    }
}
