package com.gorunjinian.metrovault.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import android.util.Base64
import android.widget.Toast
import java.security.SecureRandom
import javax.crypto.Cipher
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.gorunjinian.metrovault.core.crypto.BiometricAuthManager
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.ui.components.SettingsInfoCard
import com.gorunjinian.metrovault.core.ui.components.SettingsItem
import com.gorunjinian.metrovault.core.ui.dialogs.AddDecoyPasswordDialog
import com.gorunjinian.metrovault.core.ui.dialogs.BiometricSetupDialog
import com.gorunjinian.metrovault.core.ui.dialogs.ChangePasswordDialog
import com.gorunjinian.metrovault.core.ui.dialogs.ConfirmPasswordDialog
import com.gorunjinian.metrovault.core.ui.dialogs.SetDuressPasswordDialog
import com.gorunjinian.metrovault.core.ui.dialogs.WarningDialog
import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository
import com.gorunjinian.metrovault.domain.Wallet


@Composable
fun SecuritySettingsScreen(
    wallet: Wallet,
    secureStorage: SecureStorage,
    userPreferencesRepository: UserPreferencesRepository,
    activity: FragmentActivity?,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val biometricManager = remember(context) { BiometricAuthManager(context) }
    val biometricPasswordManager = remember(context) { BiometricPasswordManager(context) }
    val scope = rememberCoroutineScope()

    val wipeOnFailedAttempts by userPreferencesRepository.wipeOnFailedAttempts.collectAsState()
    val tapToCopyEnabled by userPreferencesRepository.tapToCopyEnabled.collectAsState()
    val biometricAutoPrompt by userPreferencesRepository.biometricAutoPrompt.collectAsState()

    var showBiometricSetupDialog by remember { mutableStateOf(false) }
    var showBiometricPasswordDialog by remember { mutableStateOf(false) }
    var showDuressBiometricConfirmDialog by remember { mutableStateOf(false) }
    var selectedBiometricTarget by remember { mutableStateOf(BiometricPasswordManager.TARGET_NONE) }
    var showDecoyDialog by remember { mutableStateOf(false) }
    var showChangePasswordDialog by remember { mutableStateOf(false) }
    var showChangeDecoyPasswordDialog by remember { mutableStateOf(false) }
    var isChangingPassword by remember { mutableStateOf(false) }
    var isChangingDecoyPassword by remember { mutableStateOf(false) }
    var showWipeConfirmDialog by remember { mutableStateOf(false) }
    var isSavingDecoyPassword by remember { mutableStateOf(false) }
    var decoyPasswordError by remember { mutableStateOf("") }
    var showDuressDialog by remember { mutableStateOf(false) }
    var showRemoveDuressDialog by remember { mutableStateOf(false) }
    var isSavingDuressPassword by remember { mutableStateOf(false) }
    var duressPasswordError by remember { mutableStateOf("") }

    var hasDecoyPassword by remember { mutableStateOf(false) }
    var hasDuressPassword by remember { mutableStateOf(false) }

    // What the fingerprint opens, as far as this session may know
    var fingerprintTarget by remember { mutableStateOf(secureStorage.fingerprintTarget(wallet.isDecoyMode)) }

    fun toast(message: String, duration: Int = Toast.LENGTH_SHORT) =
        Toast.makeText(context, message, duration).show()

    // After every change of the fingerprint setup, which SecureStorage makes
    suspend fun refreshFingerprint() {
        userPreferencesRepository.reload()
        val isDecoy = wallet.isDecoyMode
        fingerprintTarget = withContext(Dispatchers.IO) { secureStorage.fingerprintTarget(isDecoy) }
    }

    suspend fun disableFingerprint() {
        withContext(Dispatchers.IO) { secureStorage.disableFingerprint() }
        refreshFingerprint()
    }

    suspend fun enableFingerprint(target: String, secret: String, cipher: Cipher): Boolean {
        val isDecoy = wallet.isDecoyMode
        val enabled = withContext(Dispatchers.IO) { secureStorage.enableFingerprint(target, secret, cipher, isDecoy) }
        refreshFingerprint()
        return enabled
    }

    fun encryptCipher(): Cipher? = try {
        biometricPasswordManager.getEncryptCipher()
    } catch (_: Exception) {
        null
    }

    // A password change turns off the fingerprint that gave the old password. Offers to set it up
    // again with the new one; without that it stays off.
    fun offerFingerprintUpdate(target: String, newPassword: String) {
        fun leaveDisabled() {
            scope.launch { disableFingerprint() }
            toast("Biometric unlock disabled. Re-enable in settings.", Toast.LENGTH_LONG)
        }
        val cipher = encryptCipher()
        if (activity == null || cipher == null) return leaveDisabled()
        biometricManager.authenticateWithCrypto(
            activity = activity,
            cipher = cipher,
            title = "Update Biometric Unlock",
            subtitle = "Authenticate to update fingerprint unlock with new password",
            onSuccess = { cryptoObject ->
                scope.launch {
                    if (enableFingerprint(target, newPassword, cryptoObject.cipher!!)) {
                        toast("Biometric unlock updated")
                    } else {
                        leaveDisabled()
                    }
                }
            },
            onError = { _ -> leaveDisabled() },
            onCancel = { leaveDisabled() }
        )
    }

    // Changes the password of the main or decoy vault, named by its fingerprint target
    suspend fun changePassword(target: String, old: String, new: String): Boolean {
        val hadFingerprint = fingerprintTarget == target
        val [success, error] = withContext(Dispatchers.IO) {
            if (target == BiometricPasswordManager.TARGET_DECOY) {
                secureStorage.changeDecoyPassword(old, new)
            } else {
                secureStorage.changeMainPassword(old, new)
            }
        }
        if (!success) {
            toast(error ?: "Password change failed")
            return false
        }
        refreshFingerprint()
        if (hadFingerprint) offerFingerprintUpdate(target, new)
        return true
    }

    LaunchedEffect(Unit) {
        // Only a main session can tell, and only there it is shown
        if (!wallet.isDecoyMode) {
            val [decoySet, duressSet] = withContext(Dispatchers.IO) {
                secureStorage.hasDecoyPassword() to secureStorage.hasDuressPassword()
            }
            hasDecoyPassword = decoySet
            hasDuressPassword = duressSet
        }

        // Check if biometric key is still valid (may have been invalidated by new fingerprint enrollment)
        refreshFingerprint()
        if (userPreferencesRepository.biometricsEnabled.value) {
            // Without a slot there is no key to check. An older release's may still wait to be
            // moved into the settings, and disabling would delete it
            val keyInvalidated = withContext(Dispatchers.IO) {
                biometricPasswordManager.hasSlot() && !biometricPasswordManager.isKeyValid()
            }
            // Key was invalidated (e.g., new fingerprint enrolled)
            // Automatically disable biometrics and clean up
            if (keyInvalidated) disableFingerprint()
        }
    }

    Scaffold(
        topBar = {
            MetroTopBar(
                title = "Security",
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Passwords are changed from a main session only. In a decoy session,
            // the check that a new password isn't already in use would answer,
            // with no lockout, whether a guess is the main or duress password (#91).
            if (!wallet.isDecoyMode) {
                SettingsItem(
                    icon = R.drawable.ic_lock,
                    title = "Change Main Password",
                    description = "Update your primary access password",
                    onClick = { showChangePasswordDialog = true }
                )
            }

            // Decoy Password - Only visible in Main Mode
            if (!wallet.isDecoyMode) {
                if (hasDecoyPassword) {
                    SettingsItem(
                        icon = R.drawable.ic_decoy,
                        title = "Change Decoy Password",
                        description = "Update your secondary password",
                        onClick = { showChangeDecoyPasswordDialog = true }
                    )
                } else {
                    SettingsItem(
                        icon = R.drawable.ic_decoy,
                        title = "Add Decoy Password",
                        description = "Set a secondary password for plausible deniability",
                        onClick = { showDecoyDialog = true }
                    )
                }
            }

            // Biometrics Toggle
            val isBiometricEnabledForCurrentVault = fingerprintTarget != BiometricPasswordManager.TARGET_NONE

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_fingerprint),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Column {
                        Text(
                            text = "Biometric Unlock",
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (!wallet.isDecoyMode) {
                            Text(
                                text = when (fingerprintTarget) {
                                    BiometricPasswordManager.TARGET_MAIN -> "Unlocks: Main Wallets"
                                    BiometricPasswordManager.TARGET_DECOY -> "Unlocks: Decoy Wallets"
                                    BiometricPasswordManager.TARGET_DURESS -> "Duress Wipe: erases all data"
                                    else -> "Use fingerprint or face unlock"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = "Use fingerprint or face unlock",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Switch(
                    checked = isBiometricEnabledForCurrentVault,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            val available = biometricManager.isBiometricAvailable()
                            if (available) {
                                if (wallet.isDecoyMode) {
                                    selectedBiometricTarget = BiometricPasswordManager.TARGET_DECOY
                                    showBiometricPasswordDialog = true
                                } else {
                                    showBiometricSetupDialog = true
                                }
                            } else {
                                val message = biometricManager.getBiometricStatusMessage()
                                toast(message, Toast.LENGTH_LONG)
                            }
                        } else if (isBiometricEnabledForCurrentVault) {
                            // One slot serves every target: a decoy session may
                            // only remove it while it opens the decoy vault.
                            scope.launch { disableFingerprint() }
                        }
                    }
                )
            }

            // Tap to Copy Toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_copy),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Column {
                        Text(
                            text = "Enable Tap to Copy",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Tap QR codes to copy content",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Switch(
                    checked = tapToCopyEnabled,
                    onCheckedChange = { enabled ->
                        userPreferencesRepository.setTapToCopyEnabled(enabled)
                    }
                )
            }

            // Auto-Open Fingerprint Toggle - only while fingerprint opens the vault in
            // use, so a decoy session can't change the main vault's prompt. Never for
            // the duress target: a prompt that opens by itself lets a finger resting on
            // the sensor wipe everything.
            if (isBiometricEnabledForCurrentVault &&
                fingerprintTarget != BiometricPasswordManager.TARGET_DURESS
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_mobile_unlock),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                        Column {
                            Text(
                                text = "Auto-Open Fingerprint",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "Skip tapping the fingerprint button to unlock",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = biometricAutoPrompt,
                        onCheckedChange = { enabled ->
                            userPreferencesRepository.setBiometricAutoPrompt(enabled)
                        }
                    )
                }
            }

            // Duress Password - Only visible in Main Mode. Destructive, so it
            // sits next to the wipe-on-failed-login row and shares its error tint.
            if (!wallet.isDecoyMode) {
                if (hasDuressPassword) {
                    SettingsItem(
                        icon = R.drawable.ic_security,
                        title = "Change Duress Password",
                        description = "Update the password that wipes all data",
                        onClick = {
                            duressPasswordError = ""
                            showDuressDialog = true
                        },
                        iconTint = MaterialTheme.colorScheme.error
                    )
                    SettingsItem(
                        icon = R.drawable.ic_security,
                        title = "Remove Duress Password",
                        description = "Entering it will no longer wipe your data",
                        onClick = { showRemoveDuressDialog = true },
                        iconTint = MaterialTheme.colorScheme.error
                    )
                } else {
                    SettingsItem(
                        icon = R.drawable.ic_security,
                        title = "Add Duress Password",
                        description = "Wipe all data when this password is entered at unlock",
                        onClick = {
                            duressPasswordError = ""
                            showDuressDialog = true
                        },
                        iconTint = MaterialTheme.colorScheme.error
                    )
                }
            }

            // Wipe on Failed Attempts Toggle - only in Main Mode. It protects the main
            // wallets, and a decoy session could otherwise switch it off (#90).
            if (!wallet.isDecoyMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete_forever),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(24.dp)
                        )
                        Column {
                            Text(
                                text = "Wipe Data on Failed Login",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "Wipe all data after 4 wrong passwords",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = wipeOnFailedAttempts,
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                showWipeConfirmDialog = true
                            } else {
                                userPreferencesRepository.setWipeOnFailedAttempts(false)
                            }
                        }
                    )
                }
            }

            // Info Card after content
            SettingsInfoCard(
                icon = R.drawable.ic_shield_lock,
                title = "Security Settings",
                description = "Manage access controls and authentication methods to protect your wallets. Configure passwords, biometric unlock, and advanced security features like decoy passwords for plausible deniability or a duress password that wipes the app."
            )
        }
    }

    // Wipe confirmation dialog
    if (showWipeConfirmDialog) {
        WarningDialog(
            title = "Enable Data Wipe?",
            confirmLabel = "Enable",
            onConfirm = {
                userPreferencesRepository.setWipeOnFailedAttempts(true)
                showWipeConfirmDialog = false
            },
            onDismiss = { showWipeConfirmDialog = false }
        ) {
            Text(
                "This is a destructive security feature.",
                color = MaterialTheme.colorScheme.error
            )
            Text("If a wrong password is entered 4 times before your next unlock with the main password, ALL app data will be permanently deleted:")
            Text("• All wallets")
            Text("• All passwords")
            Text("• All settings")
            Text(
                "This cannot be undone. Make sure you have backups of your seed phrases!",
                color = MaterialTheme.colorScheme.error
            )
        }
    }

    // Decoy password dialog
    if (showDecoyDialog) {
        AddDecoyPasswordDialog(
            isLoading = isSavingDecoyPassword,
            errorMessage = decoyPasswordError,
            onDismiss = {
                showDecoyDialog = false
                decoyPasswordError = ""
            },
            onConfirm = { password ->
                scope.launch {
                    isSavingDecoyPassword = true
                    decoyPasswordError = ""
                    val [success, error] = withContext(Dispatchers.IO) {
                        secureStorage.setDecoyPassword(password)
                    }
                    isSavingDecoyPassword = false
                    if (success) {
                        hasDecoyPassword = true
                        showDecoyDialog = false
                    } else {
                        decoyPasswordError = error ?: "Failed to save decoy password"
                    }
                }
            }
        )
    }

    // Duress password dialog (add and change)
    if (showDuressDialog) {
        SetDuressPasswordDialog(
            isChange = hasDuressPassword,
            isLoading = isSavingDuressPassword,
            errorMessage = duressPasswordError,
            onDismiss = {
                showDuressDialog = false
                duressPasswordError = ""
            },
            onConfirm = { password ->
                scope.launch {
                    isSavingDuressPassword = true
                    duressPasswordError = ""
                    val [success, error] = withContext(Dispatchers.IO) {
                        secureStorage.setDuressPassword(password)
                    }
                    isSavingDuressPassword = false
                    if (success) {
                        val wasChange = hasDuressPassword
                        hasDuressPassword = true
                        showDuressDialog = false
                        toast(if (wasChange) "Duress password changed" else "Duress password set")
                    } else {
                        duressPasswordError = error ?: "Failed to save duress password"
                    }
                }
            }
        )
    }

    // Remove duress password confirmation
    if (showRemoveDuressDialog) {
        WarningDialog(
            title = "Remove Duress Password?",
            message = "Entering it on the unlock screen will no longer wipe your data. You can set a new one at any time.",
            confirmLabel = "Remove",
            onConfirm = {
                scope.launch {
                    val removed = withContext(Dispatchers.IO) {
                        secureStorage.removeDuressPassword()
                    }
                    showRemoveDuressDialog = false
                    if (removed) {
                        hasDuressPassword = false
                        toast("Duress password removed")
                    } else {
                        toast("Failed to remove duress password")
                    }
                }
            },
            onDismiss = { showRemoveDuressDialog = false }
        )
    }

    // Change password dialogs (main session only)
    if (showChangePasswordDialog) {
        ChangePasswordDialog(
            title = "Change Main Password",
            isLoading = isChangingPassword,
            onDismiss = { showChangePasswordDialog = false },
            onConfirm = { old, new ->
                scope.launch {
                    isChangingPassword = true
                    val changed = changePassword(BiometricPasswordManager.TARGET_MAIN, old, new)
                    isChangingPassword = false
                    if (changed) showChangePasswordDialog = false
                }
            }
        )
    }

    if (showChangeDecoyPasswordDialog) {
        ChangePasswordDialog(
            title = "Change Decoy Password",
            isLoading = isChangingDecoyPassword,
            onDismiss = { showChangeDecoyPasswordDialog = false },
            onConfirm = { old, new ->
                scope.launch {
                    isChangingDecoyPassword = true
                    val changed = changePassword(BiometricPasswordManager.TARGET_DECOY, old, new)
                    isChangingDecoyPassword = false
                    if (changed) showChangeDecoyPasswordDialog = false
                }
            }
        )
    }

    // Biometric setup dialog
    if (showBiometricSetupDialog) {
        BiometricSetupDialog(
            onDismiss = { showBiometricSetupDialog = false },
            onConfirm = { targetMode ->
                selectedBiometricTarget = targetMode
                showBiometricSetupDialog = false
                if (targetMode == BiometricPasswordManager.TARGET_DURESS) {
                    showDuressBiometricConfirmDialog = true
                } else {
                    showBiometricPasswordDialog = true
                }
            },
            hasDecoyPassword = hasDecoyPassword
        )
    }

    // Duress Wipe confirmation for biometric setup. No password is stored for
    // this target, so a destructive warning replaces the password prompt; the
    // fingerprint prompt then binds the Keystore key exactly like the others.
    if (showDuressBiometricConfirmDialog) {
        val dismiss = {
            showDuressBiometricConfirmDialog = false
            selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
        }
        WarningDialog(
            title = "Enable Biometric Duress Wipe?",
            confirmLabel = "Enable",
            onConfirm = {
                showDuressBiometricConfirmDialog = false
                val cipher = encryptCipher()
                if (activity == null || cipher == null) {
                    toast("Cannot access biometric authentication")
                    selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                } else {
                    biometricManager.authenticateWithCrypto(
                        activity = activity,
                        cipher = cipher,
                        title = "Enable Biometric Duress Wipe",
                        subtitle = "Authenticate to enable fingerprint duress wipe",
                        onSuccess = { cryptoObject ->
                            scope.launch {
                                // The slot holds a random token: a successful
                                // biometric decrypt of it is the trigger.
                                val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
                                val success = enableFingerprint(
                                    BiometricPasswordManager.TARGET_DURESS,
                                    Base64.encodeToString(token, Base64.NO_WRAP),
                                    cryptoObject.cipher!!
                                )
                                if (success) {
                                    toast("Biometric duress wipe enabled")
                                } else {
                                    toast("Failed to enable biometric duress wipe")
                                }
                                selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                            }
                        },
                        onError = { error ->
                            toast("Failed to enable biometric: $error")
                            selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                        },
                        onCancel = {
                            selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                        }
                    )
                }
            },
            onDismiss = dismiss
        ) {
            Text(
                "This is a destructive security feature.",
                color = MaterialTheme.colorScheme.error
            )
            Text("Unlocking with your fingerprint will permanently wipe ALL app data, then open a fresh throwaway wallet so the screen looks normal.")
            Text("Your fingerprint will no longer open your real vaults.")
            Text(
                "This cannot be undone. Make sure you have backups of your seed phrases!",
                color = MaterialTheme.colorScheme.error
            )
        }
    }

    // Password prompt for biometric setup
    if (showBiometricPasswordDialog) {
        val targetMode = selectedBiometricTarget
        val isDecoy = targetMode == BiometricPasswordManager.TARGET_DECOY
        val targetName = if (isDecoy) "Decoy" else "Main"
        val dialogTitle = if (wallet.isDecoyMode) "Enter Password" else "Enter $targetName Password"
        val dialogMessage = if (wallet.isDecoyMode) {
            "Enter your password to enable biometric unlock"
        } else {
            "Enter the password for the vault you want to unlock with biometric authentication"
        }

        ConfirmPasswordDialog(
            title = dialogTitle,
            message = dialogMessage,
            onDismiss = {
                showBiometricPasswordDialog = false
                selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
            },
            onConfirm = { enteredPassword ->
                scope.launch {
                    val expectedOwner = if (isDecoy) {
                        SecureStorage.PasswordOwner.DECOY
                    } else {
                        SecureStorage.PasswordOwner.MAIN
                    }
                    val isValidPassword = withContext(Dispatchers.Default) {
                        secureStorage.classifyPassword(enteredPassword) == expectedOwner
                    }

                    if (isValidPassword) {
                        val cipher = encryptCipher()
                        if (activity != null && cipher != null) {
                            biometricManager.authenticateWithCrypto(
                                activity = activity,
                                cipher = cipher,
                                title = "Enable Biometric Unlock",
                                subtitle = "Authenticate to enable fingerprint unlock",
                                onSuccess = { cryptoObject ->
                                    scope.launch {
                                        // Only one target is ever active: this
                                        // replaces the previous target's slot and keys.
                                        val success = enableFingerprint(targetMode, enteredPassword, cryptoObject.cipher!!)

                                        if (success) {
                                            val successMsg = if (wallet.isDecoyMode) {
                                                "Biometric unlock enabled"
                                            } else {
                                                "Biometric unlock enabled for $targetName vault"
                                            }
                                            toast(successMsg)
                                        } else {
                                            toast("Failed to store encrypted password")
                                        }

                                        showBiometricPasswordDialog = false
                                        selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                                    }
                                },
                                onError = { error ->
                                    toast("Failed to enable biometric: $error")
                                    showBiometricPasswordDialog = false
                                    selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                                },
                                onCancel = {
                                    // Nothing stored yet - just close the setup dialog
                                    showBiometricPasswordDialog = false
                                    selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                                }
                            )
                        } else {
                            toast("Cannot access biometric authentication")
                            showBiometricPasswordDialog = false
                            selectedBiometricTarget = BiometricPasswordManager.TARGET_NONE
                        }
                    } else {
                        val errorMsg = if (wallet.isDecoyMode) {
                            "Incorrect password"
                        } else {
                            "Incorrect $targetName password"
                        }
                        toast(errorMsg)
                    }
                }
            }
        )
    }
}
