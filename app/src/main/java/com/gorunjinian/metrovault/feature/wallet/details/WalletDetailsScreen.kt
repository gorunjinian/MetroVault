package com.gorunjinian.metrovault.feature.wallet.details

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.ui.components.ActionCard
import com.gorunjinian.metrovault.core.ui.components.CollapsibleFab
import com.gorunjinian.metrovault.core.ui.components.rememberFabExpanded
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.core.ui.components.PreV4PassphraseWarningCard
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.ui.dialogs.DeleteWalletDialogs
import com.gorunjinian.metrovault.core.ui.dialogs.InfoDialog
import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.WalletFeature
import com.gorunjinian.metrovault.data.model.WalletKind
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.data.model.WalletProfile
import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository

@Composable
fun WalletDetailsScreen(
    wallet: Wallet,
    secureStorage: SecureStorage,
    userPreferencesRepository: UserPreferencesRepository,
    onOpenFeature: (WalletFeature) -> Unit,
    onVerifyMultisig: (walletId: String) -> Unit,
    onScan: () -> Unit,
    onLock: () -> Unit,
    onBack: () -> Unit
) {
    val view = LocalView.current
    
    // Collect wallets to get the active wallet metadata
    val wallets by wallet.wallets.collectAsState()
    val activeWalletId = wallet.getActiveWalletId()
    val activeWalletMetadata = wallets.find { it.id == activeWalletId }
    
    // Settings
    val differentAccountsEnabled by userPreferencesRepository.differentAccountsEnabled.collectAsState()
    val bip85Enabled by userPreferencesRepository.bip85Enabled.collectAsState()
    val activeAccountNumber = wallet.getActiveAccountNumber()
    
    // Delete wallet dialog state
    var walletToDelete by remember { mutableStateOf<WalletMetadata?>(null) }
    
    // Calculate isTestnet early for app bar badge
    val derivationPath = wallet.getActiveDerivationPath().orEmpty()
    val isTestnet = activeWalletMetadata?.isTestnet() ?: DerivationPaths.isTestnet(derivationPath)

    // What this wallet is and which features it offers. A stored wallet's profile follows the
    // observed list, so an address-type switch re-renders this screen; a stateless one has no
    // metadata and never changes kind while open. Null only if the wallet was closed underneath us.
    val profile = activeWalletMetadata?.let { WalletProfile.of(it) } ?: wallet.getActiveWalletProfile()
    fun supports(feature: WalletFeature) = profile?.supports(feature) == true

    // Check if multisig wallet
    val isMultisig = profile?.kind == WalletKind.MULTISIG

    // Whether this multisig wallet has been verified/registered (bound to its current descriptor).
    // isMultisigRegistered returns false for non-multisig wallets, so the null-check suffices.
    val multisigRegistered = remember(activeWalletMetadata) {
        activeWalletMetadata?.let { wallet.isMultisigRegistered(it) } ?: false
    }

    // One-time explainer for users whose existing multisig wallets became unverified after upgrade
    val explainerShown by userPreferencesRepository.multisigVerificationExplainerShown.collectAsState()
    if (isMultisig && !multisigRegistered && !explainerShown) {
        InfoDialog(
            title = "Verify your multisig wallet",
            onDismiss = { userPreferencesRepository.setMultisigVerificationExplainerShown(true) },
            buttonLabel = "Got it"
        ) {
            Text(
                "MetroVault asks you to register multisig wallets before signing. Registering lets " +
                    "the device verify that change outputs really belong to your wallet, protecting you from " +
                    "a tampered descriptor or a malicious coordinator. Review the cosigners and confirm once."
            )
        }
    }

    // Check if this is a BIP-352 silent-payment wallet
    val isSilentPayment = profile?.kind == WalletKind.SILENT_PAYMENT

    val isStatelessWallet = profile?.isStateless == true

    // Calculated fingerprints for multi-sig local keys (reflects passphrase if entered)
    var calculatedKeyFingerprints by remember { mutableStateOf<List<com.gorunjinian.metrovault.domain.manager.PassphraseManager.CalculatedKeyFingerprint>>(emptyList()) }

    // Load calculated fingerprints when screen opens (for multi-sig wallets)
    LaunchedEffect(activeWalletId, isMultisig) {
        if (isMultisig && activeWalletId != null) {
            calculatedKeyFingerprints = wallet.getCalculatedKeyFingerprints(activeWalletId)
        }
    }

    val scrollState = rememberScrollState()
    val scanExpanded by rememberFabExpanded(scrollState)

    Scaffold(
        floatingActionButton = {
            CollapsibleFab(
                icon = painterResource(R.drawable.ic_qr_code_scanner),
                text = "Scan a QR",
                expanded = scanExpanded,
                onClick = onScan
            )
        },
        topBar = {
            MetroTopBar(
                title = wallet.getActiveWalletName(),
                onBack = onBack,
                actions = {
                    // Testnet badge
                    if (isTestnet) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "Testnet",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    // Multi-Sig badge
                    if (isMultisig) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "Multi-Sig",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    // Silent-Payments badge
                    if (isSilentPayment) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "Silent Payments",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    // Stateless badge
                    if (isStatelessWallet) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "Stateless",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    // Circular container mirrors the home screen's lock button
                    IconButton(
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            wallet.emergencyWipe()
                            onLock()
                        }
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_lock),
                                contentDescription = "Lock",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                // The bottom clears the scan button: its 56dp, the 16dp Scaffold keeps under it,
                // and a 16dp gap, so the last card scrolls fully above it
                .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // A passphrase read the way MetroVault did before v4.0.0 opened this wallet: its words
            // and passphrase restore another wallet in apps that follow BIP-39
            if (wallet.activeWalletUsesPreV4Passphrase()) {
                PreV4PassphraseWarningCard(isMultisig = isMultisig)
            }

            // Multisig "not yet verified" prompt sits above the info card (call to action).
            // The "registered" status card is shown below the info card instead (see further down).
            if (isMultisig && activeWalletId != null && !multisigRegistered) {
                MultisigVerificationBanner(
                    registered = false,
                    onVerify = { onVerifyMultisig(activeWalletId) }
                )
            }

            // Wallet Info Card
            // For multisig the stored path is "multisig/MofN" (no BIP purpose), so the address type
            // comes from the descriptor's script type, not from getPurpose().
            val walletType = if (isMultisig) {
                when (activeWalletMetadata?.multisigConfig?.scriptType) {
                    MultisigScriptType.P2WSH -> if (isTestnet) "Native SegWit (tb1q...)" else "Native SegWit (bc1q...)"
                    MultisigScriptType.P2SH_P2WSH -> if (isTestnet) "Nested SegWit (2...)" else "Nested SegWit (3...)"
                    MultisigScriptType.P2SH -> if (isTestnet) "Legacy (2...)" else "Legacy (3...)"
                    null -> "Multisig"
                }
            } else when (DerivationPaths.getPurpose(derivationPath)) {
                86 -> if (isTestnet) "Taproot (tb1p...)" else "Taproot (bc1p...)"
                84 -> if (isTestnet) "Native SegWit (tb1q...)" else "Native SegWit (bc1...)"
                49 -> if (isTestnet) "Nested SegWit (2...)" else "Nested SegWit (3...)"
                44 -> if (isTestnet) "Legacy (m/n...)" else "Legacy (1...)"
                352 -> if (isTestnet) "Silent Payments (tsp1q...)" else "Silent Payments (sp1q...)"
                else -> "Unknown"
            }
            val fingerprint = wallet.getMasterFingerprint()
            
            // Check for fingerprint mismatch (different passphrase entered)
            val originalFingerprint = activeWalletMetadata?.masterFingerprint
            val fingerprintMismatch = fingerprint != null && 
                                      originalFingerprint != null && 
                                      fingerprint != originalFingerprint

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Address Type",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                        )
                        Text(
                            text = walletType,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Derivation Path",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                        )
                        
                        // For multisig: show the paths of the cosigners that sign here, saved or
                        // scanned each time (max 2). For single-sig: the regular derivation path
                        val displayPath = if (isMultisig) {
                            val localCosignerPaths = activeWalletMetadata?.multisigConfig?.cosigners
                                ?.filter { it.isLocal || it.isExternal }
                                ?.map { "m/${it.derivationPath}" }
                                ?: emptyList()
                            when {
                                localCosignerPaths.isEmpty() -> derivationPath
                                localCosignerPaths.size == 1 -> localCosignerPaths.first()
                                localCosignerPaths.size == 2 -> localCosignerPaths.joinToString(", ")
                                else -> "${localCosignerPaths.take(2).joinToString(", ")} (${localCosignerPaths.size - 2} more)"
                            }
                        } else {
                            derivationPath
                        }
                        
                        // Scroll long values (like multiple cosigner paths) on a single line.
                        // padding(start) before horizontalScroll keeps a fixed gap from the label.
                        Row(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .padding(start = 16.dp)
                                .horizontalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = displayPath,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    // Master Fingerprint display
                    // For multisig: show calculated local key fingerprints (reflects passphrase if entered)
                    // For single-sig: show single fingerprint
                    if (isMultisig) {
                        // Multi-sig: use calculated fingerprints (shows passphrase-derived fingerprint if entered),
                        // then the cosigners whose seed is scanned to sign
                        val savedKeyFingerprints = if (calculatedKeyFingerprints.isNotEmpty()) {
                            calculatedKeyFingerprints.map { it.calculatedFingerprint }
                        } else {
                            activeWalletMetadata?.multisigConfig?.localKeyFingerprints ?: emptyList()
                        }
                        val externalFingerprints = activeWalletMetadata?.multisigConfig?.externalCosigners
                            ?.map { it.fingerprint }
                            .orEmpty()
                        val displayFingerprints = (savedKeyFingerprints + externalFingerprints)
                            .distinctBy { it.lowercase() }
                        val hasAnyMismatch = calculatedKeyFingerprints.any { it.isMismatch }

                        if (displayFingerprints.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (displayFingerprints.size > 1) "Local Master FP" else "Master Fingerprint",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                                )

                                // Format fingerprints: show up to 2, then "(X more)" if needed
                                val fingerprintsText = displayFingerprints.take(2).joinToString(", ") { it.uppercase() }
                                val extraCount = displayFingerprints.size - 2
                                val fingerprintText = if (extraCount > 0) {
                                    "$fingerprintsText ($extraCount more)"
                                } else {
                                    fingerprintsText
                                }

                                // Scroll long values (multiple local fingerprints) on a single line,
                                // keeping a fixed gap from the label (padding before scroll).
                                Row(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .padding(start = 16.dp)
                                        .horizontalScroll(rememberScrollState())
                                ) {
                                    Text(
                                        text = fingerprintText,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false,
                                        color = if (hasAnyMismatch)
                                            MaterialTheme.colorScheme.error  // RED when any key has mismatch
                                        else
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        }
                    } else {
                        // Single-sig: show fingerprint with mismatch detection
                        if (fingerprint != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Master Fingerprint",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                                )

                                Text(
                                    text = fingerprint.uppercase(),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = if (fingerprintMismatch)
                                        MaterialTheme.colorScheme.error  // RED when mismatch
                                    else
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                }
            }

            // Multisig "registered" status card sits below the info card
            if (isMultisig && activeWalletId != null && multisigRegistered) {
                MultisigVerificationBanner(
                    registered = true,
                    onVerify = { onVerifyMultisig(activeWalletId) }
                )
            }

            Text(
                text = "Wallet Operations",
                style = MaterialTheme.typography.titleLarge
            )

            // Which cards appear is decided by WalletProfile.supports; the settings toggles
            // (BIP-85, Different Accounts) are user preferences layered on top.
            if (supports(WalletFeature.SIGN_PSBT)) {
                ActionCard(
                    icon = R.drawable.ic_qr_code_scanner,
                    title = "Sign PSBT",
                    description = "Scan and sign a transaction",
                    onClick = { onOpenFeature(WalletFeature.SIGN_PSBT) }
                )
            }

            if (supports(WalletFeature.VIEW_ADDRESSES)) {
                ActionCard(
                    icon = R.drawable.ic_addresses,
                    title = if (isSilentPayment) "View SP Address" else "View Addresses",
                    description = if (isSilentPayment) "Show your silent-payment address"
                    else "Generate and view public addresses",
                    onClick = { onOpenFeature(WalletFeature.VIEW_ADDRESSES) }
                )
            }

            if (supports(WalletFeature.CHECK_ADDRESS)) {
                ActionCard(
                    icon = R.drawable.ic_search,
                    title = "Check Address",
                    description = "Verify if an address belongs to this wallet",
                    onClick = { onOpenFeature(WalletFeature.CHECK_ADDRESS) }
                )
            }

            if (supports(WalletFeature.EXPORT)) {
                ActionCard(
                    icon = R.drawable.ic_upload,
                    title = "Export",
                    description = if (isMultisig) "Export multisig wallet descriptor"
                           else "Export keys, descriptors or seed phrase",
                    onClick = { onOpenFeature(WalletFeature.EXPORT) }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Advanced",
                style = MaterialTheme.typography.titleLarge
            )

            // SP wallets use the BIP-322 protocol: verification works on-device, and signing
            // goes through message-signing PSBT QR.
            if (supports(WalletFeature.SIGN_MESSAGE)) {
                ActionCard(
                    icon = R.drawable.ic_signature,
                    title = "Sign/Verify Message",
                    description = "Sign messages or verify signatures",
                    onClick = { onOpenFeature(WalletFeature.SIGN_MESSAGE) }
                )
            }

            if (bip85Enabled && supports(WalletFeature.BIP85)) {
                ActionCard(
                    icon = R.drawable.ic_account_tree,
                    title = "BIP-85 Derivation",
                    description = "Derive child seed phrases or passwords",
                    onClick = { onOpenFeature(WalletFeature.BIP85) }
                )
            }

            if (differentAccountsEnabled && supports(WalletFeature.DIFFERENT_ACCOUNTS)) {
                ActionCard(
                    icon = R.drawable.ic_accounts,
                    title = "Different Accounts",
                    description = "Manage BIP44 account numbers (current: $activeAccountNumber)",
                    onClick = { onOpenFeature(WalletFeature.DIFFERENT_ACCOUNTS) }
                )
            }

            // Any stored single-seed wallet can move between the five address formats (incl.
            // Silent Payments) and between mainnet and testnet. The same seed backs every
            // choice — only the address tree changes.
            if (supports(WalletFeature.CHANGE_ADDRESS_TYPE)) {
                ActionCard(
                    icon = R.drawable.ic_tune,
                    title = "Address Type & Network",
                    description = "Currently: ${AddressFormat.fromPath(derivationPath).label(isTestnet)}",
                    onClick = { onOpenFeature(WalletFeature.CHANGE_ADDRESS_TYPE) }
                )
            }

            if (supports(WalletFeature.DELETE)) {
                ActionCard(
                    icon = R.drawable.ic_delete,
                    title = "Delete Wallet",
                    description = "Permanently remove this wallet",
                    onClick = { walletToDelete = activeWalletMetadata },
                    iconTint = MaterialTheme.colorScheme.error
                )
            }
        }
    }

    // Delete wallet dialogs (reusable component handles both confirmation and password steps)
    DeleteWalletDialogs(
        walletToDelete = walletToDelete,
        wallet = wallet,
        secureStorage = secureStorage,
        onDismiss = { walletToDelete = null },
        onDeleted = {
            walletToDelete = null
            onBack() // Navigate back to home after deletion
        }
    )
}

/**
 * Banner shown on a multisig wallet's details. Prompts registration when unverified (signing is
 * blocked until then), or offers a view/re-verify entry once registered.
 */
@Composable
private fun MultisigVerificationBanner(
    registered: Boolean,
    onVerify: () -> Unit
) {
    if (!registered) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Not yet verified",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    text = "Register this multisig wallet to enable signing. You'll confirm the descriptor matches your coordinator.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f)
                )
                Button(
                    onClick = onVerify,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Verify & Register")
                }
            }
        }
    } else {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Registered",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                TextButton(onClick = onVerify) {
                    Text("View / re-verify")
                }
            }
        }
    }
}
