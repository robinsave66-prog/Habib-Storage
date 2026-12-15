package com.habib.storage.telegram

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.QRCodeWriter
import com.habib.storage.cloud.AndroidVaultImportServiceFactory
import com.habib.storage.cloud.CloudConnectionState
import com.habib.storage.cloud.CloudProvider
import com.habib.storage.cloud.SharedPreferencesCloudAccountRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val TelegramBlue = Color(0xFF229ED9)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelegramAccountScreen(accountId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val repository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val account = remember(accountId, repository) {
        repository.getAccounts().firstOrNull { it.id == accountId && it.provider == CloudProvider.TELEGRAM }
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
    var recoveryCandidates by remember(accountId) { mutableStateOf<List<TelegramVaultChannelCandidate>>(emptyList()) }
    var recoveryPassword by remember(accountId) { mutableStateOf("") }
    var recoveryMessage by remember(accountId) { mutableStateOf<String?>(null) }
    var recoverySearchComplete by remember(accountId) { mutableStateOf(false) }
    var recoverySearchInProgress by remember(accountId) { mutableStateOf(false) }

    val recoveryPreferences = remember(context) {
        context.applicationContext.getSharedPreferences("telegram_vault_recovery_v1", android.content.Context.MODE_PRIVATE)
    }
    val recoveryCompleteKey = remember(accountId) { "scan_complete_$accountId" }
    val recoveryCandidatesKey = remember(accountId) { "pending_candidates_$accountId" }

    LaunchedEffect(client, accountId) {
        val savedCandidates = withContext(Dispatchers.IO) {
            runCatching {
                val array = JSONArray(recoveryPreferences.getString(recoveryCandidatesKey, "[]"))
                buildList {
                    for (index in 0 until array.length()) {
                        val item = array.getJSONObject(index)
                        add(
                            TelegramVaultChannelCandidate(
                                chatId = item.getLong("chatId"),
                                title = item.getString("title"),
                                manifestMessageId = item.getLong("messageId"),
                                encryptedManifestSizeBytes = item.getLong("size")
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
        recoveryCandidates = savedCandidates
        recoverySearchComplete = recoveryPreferences.getBoolean(recoveryCompleteKey, false)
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
        if (authState != null && authState !is TelegramAuthorizationState.Failed && authState != TelegramAuthorizationState.Closed) {
            lastInteractiveState = authState
        }
        when (authState) {
            TelegramAuthorizationState.Ready -> {
                val latest = repository.getAccounts().firstOrNull { it.id == accountId }
                if (latest != null) repository.saveAccount(
                    latest.copy(connectionState = CloudConnectionState.CONNECTED, connectedAtEpochMillis = System.currentTimeMillis())
                )
                if (!recoverySearchComplete && !recoverySearchInProgress) {
                    recoverySearchInProgress = true
                    recoveryMessage = "Checking this Telegram account for an existing encrypted Habib Storage Vault backup…"
                    try {
                        val found = withContext(Dispatchers.IO) {
                            client.discoverPrivateVaultManifestChannels()
                        }
                        val encoded = JSONArray().apply {
                            found.forEach { candidate ->
                                put(
                                    JSONObject()
                                        .put("chatId", candidate.chatId)
                                        .put("title", candidate.title)
                                        .put("messageId", candidate.manifestMessageId)
                                        .put("size", candidate.encryptedManifestSizeBytes)
                                )
                            }
                        }.toString()
                        check(
                            recoveryPreferences.edit()
                                .putString(recoveryCandidatesKey, encoded)
                                .putBoolean(recoveryCompleteKey, true)
                                .commit()
                        ) { "Could not save the Telegram Vault recovery check result." }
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

    val displayedState = if (authState is TelegramAuthorizationState.Failed) lastInteractiveState ?: authState else authState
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
        TelegramAuthorizationState.Closed -> "Session closed"
        is TelegramAuthorizationState.Failed -> "Sign-in needs attention"
        null -> "Connecting to Telegram…"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(account.displayName) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") } }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFEAF6FC))) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("Telegram Personal Account", color = TelegramBlue, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(stateTitle, fontWeight = FontWeight.SemiBold)
                    Text("This account has its own encrypted TDLib session on this device.", color = Color.DarkGray, fontSize = 12.sp)
                }
            }

            when (val state = displayedState) {
                null -> CircularProgressIndicator()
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
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(state.loginLink))) }
                            .onFailure { error = "Could not open the Telegram login link on this device." }
                    }) { Text("Open Telegram login link") }
                    OutlinedButton(onClick = { perform { client.requestQrCodeAuthentication() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh QR code") }
                }
                TelegramAuthorizationState.WaitingForPassword -> {
                    OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Telegram 2-Step Verification password") }, singleLine = true,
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
                    Text("Your Telegram account is connected and its TDLib session is saved on this device.")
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
                                    Text(candidate.title, fontWeight = FontWeight.SemiBold)
                                    Text("Encrypted manifest: ${candidate.encryptedManifestSizeBytes} bytes", fontSize = 12.sp)
                                    Button(
                                        onClick = {
                                            val secret = recoveryPassword.toCharArray()
                                            recoveryPassword = ""
                                            perform {
                                                withContext(Dispatchers.IO) {
                                                    AndroidVaultImportServiceFactory(context)
                                                        .restoreTelegramVaultManifest(accountId, candidate, secret)
                                                }
                                                check(
                                                    recoveryPreferences.edit()
                                                        .putString(recoveryCandidatesKey, "[]")
                                                        .putBoolean(recoveryCompleteKey, true)
                                                        .commit()
                                                ) { "Vault was restored, but the recovery status could not be saved." }
                                                recoveryCandidates = emptyList()
                                                recoveryMessage = "Vault recovery completed. Return to Habib Storage and unlock the restored Vault."
                                            }
                                        },
                                        enabled = !busy && recoveryPassword.length >= 8,
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("Restore This Vault") }
                                }
                            }
                        }
                    }
                    recoveryMessage?.let { Text(it, color = Color(0xFF176B3A), fontSize = 13.sp) }
                    OutlinedButton(onClick = { perform { client.logOut() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Log out of this Telegram account") }
                }
                TelegramAuthorizationState.LoggingOut -> CircularProgressIndicator()
                TelegramAuthorizationState.Closed -> Text("This session is closed. Return to Cloud Accounts and reopen this account to continue.")
                is TelegramAuthorizationState.Failed -> Text(state.reason, color = Color(0xFFB3261E))
            }

            if (busy) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            error?.let { Text(it, color = Color(0xFFB3261E), fontSize = 12.sp) }
            (authState as? TelegramAuthorizationState.Failed)?.let { Text(it.reason, color = Color(0xFFB3261E), fontSize = 12.sp) }
            Spacer(Modifier.height(18.dp))
            Text("Security: OTP and 2-Step Verification passwords are sent directly to TDLib and are not saved in account preferences. Never share login codes or passwords in chat.", color = Color.Gray, fontSize = 11.sp)
        }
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
