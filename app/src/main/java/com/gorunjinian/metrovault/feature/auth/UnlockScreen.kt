package com.gorunjinian.metrovault.feature.auth

import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gorunjinian.metrovault.BuildConfig
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.crypto.BiometricAuthManager
import com.gorunjinian.metrovault.core.ui.components.SecurePasswordTextField
import com.gorunjinian.metrovault.core.ui.components.wipe
import com.gorunjinian.metrovault.core.util.findActivity
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.SaveState
import com.gorunjinian.metrovault.feature.file.FileNotice
import com.gorunjinian.metrovault.feature.file.fileNotice
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * @param importState How far opening a PSBT file has come. A PSBT that is ready opens after the
 *   unlock, whichever password that uses.
 * @param saveState How saving a file ended: the picker locked the app, so it is told here.
 * @param onOpenFile Opens the file picker. It's offered here so that a PSBT can be picked first and
 *   one unlock is enough: the picker locks the app, so picked from inside it takes a second one.
 */
@Composable
fun UnlockScreen(
    viewModel: AuthViewModel = viewModel(),
    userPreferencesRepository: UserPreferencesRepository,
    lockedManually: Boolean = false,
    importState: ImportState = ImportState.None,
    saveState: SaveState = SaveState.None,
    onOpenFile: () -> Unit = {},
    onUnlockSuccess: (autoOpenRequested: Boolean) -> Unit,
    onDataWiped: () -> Unit = {}
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val biometricManager = remember { BiometricAuthManager(context) }
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val customUnlockTitle by userPreferencesRepository.customUnlockTitle.collectAsState()
    val biometricAutoPrompt by userPreferencesRepository.biometricAutoPrompt.collectAsState()
    val psbtFilesEnabled by userPreferencesRepository.psbtFilesEnabled.collectAsState()
    val fileNotice = fileNotice(importState, saveState)

    // Collect state from ViewModel
    val uiState by viewModel.unlockState.collectAsStateWithLifecycle()

    // Shake animation state for error feedback
    var triggerShake by remember { mutableStateOf(false) }
    val shakeOffset by animateFloatAsState(
        targetValue = if (triggerShake) 10f else 0f,
        animationSpec = spring(
            dampingRatio = 0.3f,
            stiffness = Spring.StiffnessHigh
        ),
        label = "shakeAnimation"
    )

    // Reset shake after animation
    LaunchedEffect(triggerShake) {
        if (triggerShake) {
            delay(100.milliseconds)
            triggerShake = false
        }
    }

    // Trigger shake when error message appears
    LaunchedEffect(uiState.errorMessage) {
        if (uiState.errorMessage.isNotEmpty()) {
            triggerShake = true
        }
    }

    // Handle events from ViewModel
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is AuthViewModel.AuthEvent.UnlockSuccess -> {
                    onUnlockSuccess(event.autoOpenRequested)
                }
                is AuthViewModel.AuthEvent.SetupComplete -> {
                    // Not relevant for UnlockScreen
                }
                is AuthViewModel.AuthEvent.DataWiped -> {
                    onDataWiped()
                }
            }
        }
    }

    val isBiometricAvailable = remember(biometricManager) { biometricManager.isBiometricAvailable() }
    val canUnlockWithBiometrics = uiState.biometricsEnabled &&
        isBiometricAvailable &&
        uiState.hasBiometricPassword &&
        uiState.biometricTarget != UserPreferencesRepository.BIOMETRIC_TARGET_NONE

    fun unlockWithBiometrics() {
        activity?.let { act ->
            val cipher = viewModel.getDecryptCipher()

            if (cipher != null) {
                biometricManager.authenticateWithCrypto(
                    activity = act,
                    cipher = cipher,
                    title = "Unlock Metro Vault",
                    subtitle = "Use your fingerprint to unlock",
                    onSuccess = { cryptoObject ->
                        scope.launch {
                            viewModel.unlockWithBiometrics(cryptoObject.cipher!!)
                        }
                    },
                    onError = { error ->
                        // Leaving the app cancels the prompt; that is not an error
                        // worth showing when the user comes back
                        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            scope.launch {
                                viewModel.setBiometricError(error)
                            }
                        }
                    },
                    onFailed = {
                        // No action needed on failed attempt (user can retry)
                    }
                )
            } else {
                viewModel.setBiometricError("Biometric key invalidated. Please use password to unlock.")
            }
        } ?: run {
            viewModel.setBiometricError("Cannot access biometric authentication")
        }
    }

    // Auto-open: the prompt opens by itself once each time the app comes to the
    // foreground on this screen; cancelling it leaves the button. Not straight after
    // an in-app lock, and never for the duress target, where a finger resting on the
    // sensor would wipe everything. Nor over a file still being read or saved, or the news that
    // that failed: unlocking would leave it unseen.
    var autoPromptArmed by rememberSaveable { mutableStateOf(!lockedManually) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        // A rotation stops the activity too, but the user never left the app
        if (activity?.isChangingConfigurations != true) autoPromptArmed = true
    }
    val shouldAutoPrompt = autoPromptArmed &&
        biometricAutoPrompt &&
        canUnlockWithBiometrics &&
        uiState.biometricTarget != UserPreferencesRepository.BIOMETRIC_TARGET_DURESS &&
        !uiState.isAuthenticating &&
        fileNotice?.holdsAutoPrompt != true &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(shouldAutoPrompt) {
        if (shouldAutoPrompt) {
            autoPromptArmed = false
            unlockWithBiometrics()
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Scrolls where it doesn't fit, so that what is pinned below never lies over it
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
                .padding(top = 48.dp),
            verticalArrangement = Arrangement.Top,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // App Logo
            Icon(
                painter = painterResource(R.drawable.ic_metrovault),
                contentDescription = "Metro Vault Logo",
                modifier = Modifier.size(100.dp),
                tint = MaterialTheme.colorScheme.primary
            )

            Spacer(modifier = Modifier.height(16.dp))

            // App Title with enhanced typography
            Text(
                text = if (customUnlockTitle) "Don't Trust, Verify" else "Metro Vault",
                style = MaterialTheme.typography.displayMedium.copy(
                    fontWeight = if (customUnlockTitle) FontWeight.Bold else FontWeight.ExtraBold,
                    letterSpacing = (-1).sp
                ),
                color = MaterialTheme.colorScheme.primary
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = fileNotice?.text ?: "Enter your password to unlock",
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = if (fileNotice?.kind == FileNotice.Kind.PROBLEM) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            Spacer(modifier = Modifier.height(40.dp))

            // Card container for the login form
            AuthFormCard {
                if (uiState.isAuthenticating) {
                    Column(

                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(48.dp),
                            color = MaterialTheme.colorScheme.primary
                        )

                        Text(
                            text = "Authenticating...",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (!uiState.isAuthenticating) {
                    // Password field with shake animation
                    SecurePasswordTextField(
                        state = viewModel.unlockPasswordField,
                        label = { Text("Password") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .offset { IntOffset(shakeOffset.dp.roundToPx(), 0) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        onKeyboardAction = {
                            keyboardController?.hide()
                            viewModel.unlockWithPassword()
                        }
                    )

                    if (uiState.errorMessage.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = uiState.errorMessage,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    Spacer(modifier = Modifier.height(24.dp))

                    // Enhanced unlock button
                    Button(
                        onClick = {
                            keyboardController?.hide()
                            viewModel.unlockWithPassword()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_lock),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Unlock",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Biometric section outside the card
            if (!uiState.isAuthenticating && canUnlockWithBiometrics) {
                Spacer(modifier = Modifier.height(32.dp))

                // Fingerprint button with background circle
                IconButton(
                    onClick = { unlockWithBiometrics() },
                    modifier = Modifier
                        .size(72.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f),
                            shape = CircleShape
                        )
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_fingerprint),
                        contentDescription = "Unlock with Fingerprint",
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = "Tap to unlock with fingerprint",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (psbtFilesEnabled && !uiState.isAuthenticating) {
            OpenFileCard(
                onClick = {
                    keyboardController?.hide()
                    // A half-typed password must not stay in memory behind another app
                    viewModel.unlockPasswordField.wipe()
                    onOpenFile()
                },
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp)
            )
        }

        // App version pinned to the bottom of the screen
        Text(
            text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        )
    }
}

/** A button in the frame of the login form above it. */
@Composable
private fun OpenFileCard(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .semantics { role = Role.Button },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_desciption),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Open file",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
