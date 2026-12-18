package com.gorunjinian.metrovault.navigation

import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.createGraph
import androidx.navigation.NavOptionsBuilder
import androidx.navigation.NavType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.domain.service.scan.KeyDetailsReason
import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository
import com.gorunjinian.metrovault.feature.auth.SetupPasswordScreen
import com.gorunjinian.metrovault.feature.auth.UnlockScreen
import com.gorunjinian.metrovault.feature.file.PsbtFileViewModel
import com.gorunjinian.metrovault.feature.file.unlockMessage
import com.gorunjinian.metrovault.feature.home.HomeScreen
import com.gorunjinian.metrovault.feature.scan.KeyCheckScreen
import com.gorunjinian.metrovault.feature.scan.ScanScreen
import com.gorunjinian.metrovault.feature.scan.ScannedTextScreen
import com.gorunjinian.metrovault.feature.settings.AboutScreen
import com.gorunjinian.metrovault.feature.transaction.CheckAddressScreen
import com.gorunjinian.metrovault.feature.transaction.ScanPSBTScreen
import com.gorunjinian.metrovault.feature.transaction.TransactionQrScreen
import com.gorunjinian.metrovault.feature.transaction.TransactionViewModel
import com.gorunjinian.metrovault.feature.transaction.TransactionViewScreen
import com.gorunjinian.metrovault.feature.wallet.create.CompleteMnemonicScreen
import com.gorunjinian.metrovault.feature.wallet.create.CreateWalletScreen
import com.gorunjinian.metrovault.feature.wallet.create.ImportWalletScreen
import com.gorunjinian.metrovault.feature.wallet.create.ImportMultisigScreen
import com.gorunjinian.metrovault.feature.wallet.details.AccountKeysScreen
import com.gorunjinian.metrovault.feature.wallet.details.AddressDetailScreen
import com.gorunjinian.metrovault.feature.wallet.details.AddressesScreen
import com.gorunjinian.metrovault.feature.wallet.details.BIP85DeriveScreen
import com.gorunjinian.metrovault.feature.wallet.details.DescriptorsScreen
import com.gorunjinian.metrovault.feature.wallet.details.ExportMultiSigScreen
import com.gorunjinian.metrovault.feature.wallet.details.VerifyMultisigScreen
import com.gorunjinian.metrovault.feature.wallet.details.ExportOptionsScreen
import com.gorunjinian.metrovault.feature.wallet.details.CoordinatorExportScreen
import com.gorunjinian.metrovault.feature.wallet.details.SPAddressScreen
import com.gorunjinian.metrovault.feature.wallet.details.AddressTypeScreen
import com.gorunjinian.metrovault.feature.wallet.details.SilentPaymentExportScreen
import com.gorunjinian.metrovault.feature.wallet.details.SeedPhraseScreen
import com.gorunjinian.metrovault.feature.wallet.details.RootKeyScreen
import com.gorunjinian.metrovault.feature.wallet.details.SeedQRScreen
import com.gorunjinian.metrovault.feature.wallet.details.SignMessageScreen
import com.gorunjinian.metrovault.feature.wallet.details.WalletDetailsScreen
import com.gorunjinian.metrovault.feature.wallet.details.DifferentAccountsScreen
import com.gorunjinian.metrovault.feature.wallet.create.ImportStatelessScreen
import com.gorunjinian.metrovault.feature.settings.AppearanceSettingsScreen
import com.gorunjinian.metrovault.feature.settings.SecuritySettingsScreen
import com.gorunjinian.metrovault.feature.settings.AdvancedSettingsScreen
import com.gorunjinian.metrovault.feature.settings.WalletKeysScreen
import com.gorunjinian.metrovault.feature.settings.LibUsedScreen
import com.gorunjinian.metrovault.feature.settings.WhitePaperScreen
import java.net.URLDecoder
import java.net.URLEncoder

// Optimized animation parameters for smoother performance
private const val ANIMATION_DURATION = 250
private const val INITIAL_OFFSET_X = 0.08f // 8% horizontal offset for subtler movement

// Back navigation transitions, hoisted because they feed two separate NavHost parameters.
// Navigation 2.10.0 routes the predictive back gesture through predictivePopEnterTransition /
// predictivePopExitTransition instead of popEnterTransition / popExitTransition; their defaults
// (fadeIn(spring) + scaleOut(0.7f)) are not our slide, so the gesture stopped matching the app
// bar back arrow. Passing the same lambdas to both pairs keeps the two paths identical.
private val backEnter: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
    fadeIn(animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)) +
    slideInHorizontally(
        initialOffsetX = { -(it * INITIAL_OFFSET_X).toInt() },
        animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)
    )
}

private val backExit: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
    fadeOut(animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)) +
    slideOutHorizontally(
        targetOffsetX = { (it * INITIAL_OFFSET_X).toInt() },
        animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)
    )
}

sealed class Screen(val route: String) {
    object SetupPassword : Screen("setup_password")
    object Unlock : Screen("unlock")
    object Home : Screen("home")
    object CreateWallet : Screen("create_wallet")
    object ImportWallet : Screen("import_wallet")
    object ImportMultisig : Screen("import_multisig")
    object WalletDetails : Screen("wallet_details")
    object Addresses : Screen("addresses?startTab={startTab}") {
        fun createRoute(startTab: Int = 0): String {
            return "addresses?startTab=$startTab"
        }
    }
    object AddressDetail : Screen("address_detail?address={address}&index={index}&isChange={isChange}") {
        fun createRoute(address: String, index: Int, isChange: Boolean): String {
            return "address_detail?address=${encodeNavArg(address)}&index=$index&isChange=$isChange"
        }
    }
    object ScanPSBT : Screen("scan_psbt")
    /** The scanner behind the Scan buttons, opened from Home or from inside a wallet. */
    object Scan : Screen("scan?inWallet={inWallet}") {
        fun createRoute(inWallet: Boolean): String = "scan?inWallet=$inWallet"
    }
    object ExportOptions : Screen("export_options")
    object CoordinatorExport : Screen("coordinator_export")
    object ExportMultiSig : Screen("export_multisig")
    object VerifyMultisig : Screen("verify_multisig?walletId={walletId}") {
        fun createRoute(walletId: String): String =
            "verify_multisig?walletId=${encodeNavArg(walletId)}"
    }
    object SilentPaymentExport : Screen("silent_payment_export")
    object SPAddress : Screen("sp_address")
    object BIP85Derive : Screen("bip85_derive")
    object SignMessage : Screen("sign_message?address={address}&verifyOnly={verifyOnly}") {
        /** @param verifyOnly Open with no wallet, to verify signatures only */
        fun createRoute(address: String? = null, verifyOnly: Boolean = false): String {
            val args = listOfNotNull(
                address?.let { "address=${encodeNavArg(it)}" },
                "verifyOnly=true".takeIf { verifyOnly }
            )
            return if (args.isEmpty()) "sign_message" else "sign_message?" + args.joinToString("&")
        }
    }
    object CheckAddress : Screen("check_address")
    /** A scanned extended public key, checked against the open single-sig wallet. */
    object KeyCheck : Screen("key_check?details={details}") {
        /** @param details Why to show the keys' own details, with no wallet; null to check them against the open one */
        fun createRoute(details: KeyDetailsReason? = null): String =
            if (details == null) "key_check" else "key_check?details=${details.name.lowercase()}"

        /** The reason [createRoute] was given, read back from its argument. */
        fun detailsOf(argument: String?): KeyDetailsReason? =
            KeyDetailsReason.entries.firstOrNull { it.name.lowercase() == argument }
    }
    /** A scanned QR code that holds plain text, shown as it was read. */
    object ScannedText : Screen("scanned_text")
    /** A scanned raw transaction, decoded for reading. */
    object ViewTransaction : Screen("view_transaction?network={network}") {
        /** @param testnet The network the user picked on Home; null to use the open wallet's */
        fun createRoute(testnet: Boolean? = null): String = when (testnet) {
            null -> "view_transaction"
            true -> "view_transaction?network=testnet"
            false -> "view_transaction?network=mainnet"
        }

        /** The network [createRoute] was given, read back from its argument. */
        fun testnetOf(network: String?): Boolean? = when (network) {
            "testnet" -> true
            "mainnet" -> false
            else -> null
        }
    }
    /** [ViewTransaction]'s transaction as a QR, opened on top of it. */
    object TransactionQR : Screen("transaction_qr")
    object CompleteMnemonic : Screen("complete_mnemonic")
    object About : Screen("about")
    object SettingsAppearance : Screen("settings_appearance")
    object SettingsSecurity : Screen("settings_security")
    object SettingsAdvanced : Screen("settings_advanced")
    object DifferentAccounts : Screen("different_accounts")
    object AddressType : Screen("address_type")
    object AccountKeys : Screen("account_keys")
    object Descriptors : Screen("descriptors")
    object SeedPhrase : Screen("seed_phrase")
    object SeedQR : Screen("seed_qr")
    object RootKey : Screen("root_key")
    object WalletKeys : Screen("wallet_keys")
    object LibUsed : Screen("lib_used")
    object ImportStateless : Screen("import_stateless")
    object WhitePaper : Screen("white_paper")
}

@Composable
fun AppNavigation(
    userPreferencesRepository: UserPreferencesRepository = UserPreferencesRepository(LocalContext.current),
    onOpenPsbtFile: () -> Unit,
    onSavePsbtFile: (PsbtFileExport) -> Boolean
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val activity = context as androidx.fragment.app.FragmentActivity
    val secureStorage = remember { SecureStorage(context) }
    val wallet = remember { Wallet.getInstance(context) }
    val sessionViewModel: AppSessionViewModel = viewModel()
    // The activity's own: MainActivity feeds it what the file picker returns
    val psbtFileViewModel: PsbtFileViewModel = viewModel()

    val scope = rememberCoroutineScope()

    // Determine start destination based on password state only - computed ONCE at startup
    // Using rememberSaveable to ensure it survives recomposition and configuration changes
    // All subsequent navigation is handled imperatively
    // The startup safety net (SettingsViewModel's bootstrap) has already wiped
    // any unprovisioned residue by the time this composes.
    val startDestination = rememberSaveable {
        when {
            !secureStorage.hasMainPassword() -> Screen.SetupPassword.route
            else -> Screen.Unlock.route
        }
    }

    // Post-unlock decisions live in AppSessionViewModel; this collector turns its
    // events into NavController calls (the moves after a session ends are made below)
    LaunchedEffect(Unit) {
        sessionViewModel.navigationEvents.collect { event ->
            when (event) {
                AppSessionViewModel.NavigationEvent.ToHome -> {
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.Unlock.route) { inclusive = true }
                    }
                }
                AppSessionViewModel.NavigationEvent.ToHomeThenWalletDetails -> {
                    // Navigate to wallet details with Home as back destination
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.Unlock.route) { inclusive = true }
                    }
                    // Small yield to let the first navigation settle before the second
                    // This prevents potential back stack inconsistency from rapid sequential navigations
                    yield()
                    navController.navigate(Screen.WalletDetails.route) {
                        launchSingleTop = true // Prevent duplicate entries
                    }
                }
                AppSessionViewModel.NavigationEvent.ToHomeThenPsbt -> {
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.Unlock.route) { inclusive = true }
                    }
                    // Not after a lock that got in first: the gate leads back to Unlock then, and a
                    // PSBT that is still there waits for the next unlock. Otherwise straight away,
                    // since Home drops a scan nobody has taken as it comes up.
                    if (sessionViewModel.isSessionActive.value) {
                        psbtFileViewModel.transfers.take()?.let { psbt ->
                            navController.navigateWithScan(
                                Screen.Scan.createRoute(inWallet = false), psbt, wallet.scanHandoff
                            )
                        }
                    }
                }
                is AppSessionViewModel.NavigationEvent.FileNotOpened ->
                    Toast.makeText(context, event.reason.unlockMessage, Toast.LENGTH_LONG).show()
            }
        }
    }

    // Every destination of the app. The graph built from these is set on the controller below,
    // ahead of the NavHost, so that the session gate knows the screen on display from the first
    // composition on.
    val destinations: NavGraphBuilder.() -> Unit = {
        composable(Screen.SetupPassword.route) {
            SetupPasswordScreen(
                onPasswordSet = {
                    // A PSBT picked before setup belongs to whoever used the app until then. Opening
                    // the picker ends a duress session, so one can be waiting here, or a save ending.
                    psbtFileViewModel.transfers.dropImport()
                    psbtFileViewModel.transfers.forgetSaveResult()
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.SetupPassword.route) { inclusive = true }
                    }
                }
            )
        }

        composable(Screen.Unlock.route) { backStackEntry ->
            val importState by psbtFileViewModel.transfers.importState.collectAsState()
            val saveState by psbtFileViewModel.transfers.saveState.collectAsState()
            UnlockScreen(
                userPreferencesRepository = userPreferencesRepository,
                importState = importState,
                saveState = saveState,
                onOpenFile = onOpenPsbtFile,
                lockedManually = backStackEntry.savedStateHandle.get<Boolean>(LOCKED_MANUALLY) == true,
                onUnlockSuccess = { autoOpen -> sessionViewModel.onUnlockSuccess(autoOpen, psbtFileViewModel.transfers) },
                onDataWiped = {
                    // Data was wiped due to failed login attempts - navigate to setup
                    userPreferencesRepository.reload()
                    // Everything else is gone, so a PSBT waiting for an unlock goes too
                    psbtFileViewModel.transfers.dropImport()
                    psbtFileViewModel.transfers.forgetSaveResult()
                    navController.navigate(Screen.SetupPassword.route) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            )
        }

        composable(Screen.Home.route) {
            // Wipe wallet keys from memory when returning to Home (security)
            LaunchedEffect(Unit) {
                sessionViewModel.onHomeOpened()
            }
            
            HomeScreen(
                navController = navController,
                wallet = wallet,
                secureStorage = secureStorage,
                userPreferencesRepository = userPreferencesRepository,
                activity = activity,
                onCompleteMnemonic = { navController.navigate(Screen.CompleteMnemonic.route) },
                onAppearanceSettings = { navController.navigate(Screen.SettingsAppearance.route) },
                onSecuritySettings = { navController.navigate(Screen.SettingsSecurity.route) },
                onAdvancedSettings = { navController.navigate(Screen.SettingsAdvanced.route) },
                onAbout = { navController.navigate(Screen.About.route) },
                onWhitePaper = { navController.navigate(Screen.WhitePaper.route) }
            )
        }

        composable(Screen.CreateWallet.route) {
            CreateWalletScreen(
                onBack = { navController.navigateUp() },
                onWalletCreated = {
                    scope.launch {
                        wallet.refreshWallets()
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Home.route) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Screen.ImportWallet.route) { backStackEntry ->
            ImportWalletScreen(
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateUp() },
                onWalletImported = {
                    scope.launch {
                        wallet.refreshWallets()
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Home.route) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Screen.ImportMultisig.route) { backStackEntry ->
            ImportMultisigScreen(
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateUp() },
                onWalletImported = { walletId ->
                    // Wallet is created unverified — go straight into the verify/register ceremony.
                    scope.launch { wallet.refreshWallets() }
                    navController.navigate(Screen.VerifyMultisig.createRoute(walletId)) {
                        // Clear the import screens; keep Home so cancel/done returns there.
                        popUpTo(Screen.Home.route)
                    }
                }
            )
        }

        composable(
            route = Screen.VerifyMultisig.route,
            arguments = listOf(
                navArgument("walletId") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            val walletId = backStackEntry.decodedStringArg("walletId") ?: ""
            VerifyMultisigScreen(
                walletId = walletId,
                onDone = {
                    scope.launch { wallet.refreshWallets() }
                    navController.navigateUp()
                },
                onCancel = { navController.navigateUp() }
            )
        }

        composable(Screen.WalletDetails.route) {
            WalletDetailsScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                userPreferencesRepository = userPreferencesRepository,
                onOpenFeature = { feature -> navController.openWalletFeature(wallet, feature) },
                onVerifyMultisig = { walletId -> navController.navigate(Screen.VerifyMultisig.createRoute(walletId)) },
                onScan = { navController.navigate(Screen.Scan.createRoute(inWallet = true)) },
                onLock = { navController.navigateToUnlockAfterManualLock() },
                onBack = {
                    if (navController.previousBackStackEntry != null) {
                        navController.popBackStack()
                    } else {
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Home.route) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(
            route = Screen.Addresses.route,
            arguments = listOf(
                navArgument("startTab") { 
                    type = NavType.IntType 
                    defaultValue = 0
                }
            )
        ) { backStackEntry ->
            val startTab = backStackEntry.arguments?.getInt("startTab") ?: 0
            // Observe returnTab as state so it properly reacts when coming back from AddressDetail
            val returnTab by backStackEntry.savedStateHandle.getStateFlow("returnTab", startTab).collectAsState()
            
            AddressesScreen(
                wallet = wallet,
                userPreferencesRepository = userPreferencesRepository,
                initialTabIndex = returnTab,
                onBack = { navController.navigateBackOr(Screen.Home) },
                onAddressSelected = { address, index, isChange ->
                    // Set the return tab BEFORE navigating so predictive back animation works
                    backStackEntry.savedStateHandle["returnTab"] = if (isChange) 1 else 0
                    navController.navigate(Screen.AddressDetail.createRoute(address, index, isChange))
                },
                onViewSilentPaymentExport = { navController.navigate(Screen.SilentPaymentExport.route) }
            )
        }

        composable(Screen.SPAddress.route) {
            SPAddressScreen(
                wallet = wallet,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.WalletDetails) },
                onExport = { navController.navigate(Screen.SilentPaymentExport.route) }
            )
        }

        composable(
            route = Screen.AddressDetail.route,
            arguments = listOf(
                navArgument("address") { type = NavType.StringType },
                navArgument("index") { type = NavType.IntType },
                navArgument("isChange") { type = NavType.BoolType }
            )
        ) { backStackEntry ->
            val address = backStackEntry.decodedStringArg("address") ?: ""
            val index = backStackEntry.arguments?.getInt("index") ?: 0
            val isChange = backStackEntry.arguments?.getBoolean("isChange") ?: false
            
            AddressDetailScreen(
                wallet = wallet,
                userPreferencesRepository = userPreferencesRepository,
                address = address,
                addressIndex = index,
                isChange = isChange,
                onBack = { navController.popBackStack() },
                onSignMessage = { addr ->
                    navController.navigate(Screen.SignMessage.createRoute(addr))
                }
            )
        }

        composable(Screen.ScanPSBT.route) { backStackEntry ->
            ScanPSBTScreen(
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                pickSaveLocation = savePsbtFileIfEnabled(userPreferencesRepository, onSavePsbtFile),
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(
            route = Screen.Scan.route,
            arguments = listOf(
                navArgument("inWallet") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) { backStackEntry ->
            val inWallet = backStackEntry.arguments?.getBoolean("inWallet") ?: false
            // Every screen opened from here replaces the scanner, so leaving it returns to where
            // Scan was pressed: Home closes a wallet the scan opened, as it does any other
            val replaceScanner: NavOptionsBuilder.() -> Unit = {
                popUpTo(backStackEntry.destination.id) { inclusive = true }
            }
            ScanScreen(
                wallet = wallet,
                inWallet = inWallet,
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateBackOr(Screen.Home) },
                onOpen = { action, scan ->
                    // On Home, the scan screen has opened the wallet the action needs, if any
                    val profile = wallet.getActiveWalletProfile()
                    val route = if (inWallet) {
                        profile?.let { action.screenIn(it) }
                    } else {
                        action.screenWithoutWallet() ?: profile?.let { action.screenIn(it) }
                    }
                    if (route != null) navController.navigateWithScan(route, scan, wallet.scanHandoff, replaceScanner)
                    route != null
                },
                onImportSeed = { stateless, scan ->
                    val route = if (stateless) Screen.ImportStateless.route else Screen.ImportWallet.route
                    navController.navigateWithScan(route, scan, wallet.scanHandoff, replaceScanner)
                },
                onShowTransaction = { testnet, scan ->
                    navController.navigateWithScan(
                        Screen.ViewTransaction.createRoute(testnet), scan, wallet.scanHandoff, replaceScanner
                    )
                },
                onOpenWallet = { navController.navigate(Screen.WalletDetails.route, replaceScanner) }
            )
        }

        composable(
            route = Screen.KeyCheck.route,
            arguments = listOf(
                navArgument("details") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            KeyCheckScreen(
                wallet = wallet,
                details = Screen.KeyCheck.detailsOf(backStackEntry.arguments?.getString("details")),
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(Screen.ScannedText.route) { backStackEntry ->
            ScannedTextScreen(
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(
            route = Screen.ViewTransaction.route,
            arguments = listOf(
                navArgument("network") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            TransactionViewScreen(
                testnet = Screen.ViewTransaction.testnetOf(backStackEntry.arguments?.getString("network")),
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateBackOr(Screen.Home) },
                onShowQr = { navController.navigate(Screen.TransactionQR.route) }
            )
        }

        composable(Screen.TransactionQR.route) { backStackEntry ->
            // The decoded transaction, and its QR once drawn, live in the details screen's
            // ViewModel, so the transaction never travels in a navigation argument
            val detailsEntry = remember(backStackEntry) {
                runCatching { navController.getBackStackEntry(Screen.ViewTransaction.route) }.getOrNull()
            }
            if (detailsEntry == null) {
                LaunchedEffect(Unit) { navController.navigateBackOr(Screen.Home) }
            } else {
                TransactionQrScreen(
                    viewModel = viewModel<TransactionViewModel>(detailsEntry),
                    onBack = { navController.popBackStack() },
                    onDone = {
                        // Both screens go, back to where Scan was pressed
                        if (!navController.popBackStack(Screen.ViewTransaction.route, inclusive = true)) {
                            navController.navigate(Screen.Home.route)
                        }
                    }
                )
            }
        }

        composable(Screen.ExportOptions.route) {
            ExportOptionsScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.Home) },
                onExportCoordinator = { navController.navigate(Screen.CoordinatorExport.route) },
                onViewAccountKeys = { navController.navigate(Screen.AccountKeys.route) },
                onViewDescriptors = { navController.navigate(Screen.Descriptors.route) },
                onViewRootKey = { navController.navigate(Screen.RootKey.route) },
                onViewSeedPhrase = { navController.navigate(Screen.SeedPhrase.route) },
                onViewSilentPayments = { navController.navigate(Screen.SilentPaymentExport.route) }
            )
        }

        composable(Screen.CoordinatorExport.route) {
            CoordinatorExportScreen(
                wallet = wallet,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.ExportOptions) }
            )
        }

        composable(Screen.SilentPaymentExport.route) {
            SilentPaymentExportScreen(
                wallet = wallet,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.ExportOptions) }
            )
        }

        composable(Screen.ExportMultiSig.route) {
            // Metadata load + address derivation are disk/crypto work - run once, off Main
            val exportData by produceState<Pair<String, String>?>(initialValue = null) {
                value = withContext(Dispatchers.IO) {
                    val metadata = wallet.getActiveWalletId()?.let { id ->
                        secureStorage.loadWalletMetadata(id, wallet.isDecoyMode)
                    }
                    val descriptor = metadata?.multisigConfig?.rawDescriptor ?: ""
                    // First receive address for BSMS format
                    val firstAddress = wallet.generateAddresses(1, 0, isChange = false)
                        ?.firstOrNull()?.address ?: ""
                    descriptor to firstAddress
                }
            }

            val data = exportData
            if (data == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                ExportMultiSigScreen(
                    descriptor = data.first,
                    firstAddress = data.second,
                    onBack = { navController.navigateBackOr(Screen.Home) }
                )
            }
        }

        composable(Screen.AccountKeys.route) {
            AccountKeysScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.ExportOptions) }
            )
        }

        composable(Screen.Descriptors.route) {
            DescriptorsScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.ExportOptions) }
            )
        }

        composable(Screen.SeedPhrase.route) {
            SeedPhraseScreen(
                wallet = wallet,
                onBack = { navController.navigateBackOr(Screen.ExportOptions) },
                onShowSeedQR = {
                    navController.navigate(Screen.SeedQR.route)
                }
            )
        }

        composable(Screen.SeedQR.route) {
            val mnemonic = wallet.getActiveMnemonic() ?: emptyList()
            SeedQRScreen(
                mnemonic = mnemonic,
                onBack = {
                    // Normal back navigation to SeedPhraseScreen (preserves predictive animation)
                    navController.popBackStack()
                },
                onBackToExportOptions = {
                    // Button: skip SeedPhraseScreen and go directly to ExportOptions
                    navController.popBackStack(Screen.ExportOptions.route, inclusive = false)
                }
            )
        }

        composable(Screen.RootKey.route) {
            RootKeyScreen(
                wallet = wallet,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.ExportOptions) },
                onBackToExportOptions = {
                    navController.popBackStack(Screen.ExportOptions.route, inclusive = false)
                }
            )
        }

        composable(Screen.BIP85Derive.route) {
            BIP85DeriveScreen(
                wallet = wallet,
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(Screen.DifferentAccounts.route) {
            DifferentAccountsScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(Screen.AddressType.route) {
            AddressTypeScreen(
                wallet = wallet,
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(
            route = Screen.SignMessage.route,
            arguments = listOf(
                navArgument("address") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("verifyOnly") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) { backStackEntry ->
            val address = backStackEntry.decodedStringArg("address")
            SignMessageScreen(
                onBack = { navController.navigateBackOr(Screen.Home) },
                prefilledAddress = address,
                verifyOnly = backStackEntry.arguments?.getBoolean("verifyOnly") ?: false,
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                pickSaveLocation = savePsbtFileIfEnabled(userPreferencesRepository, onSavePsbtFile)
            )
        }

        composable(Screen.CheckAddress.route) { backStackEntry ->
            CheckAddressScreen(
                wallet = wallet,
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(Screen.CompleteMnemonic.route) {
            CompleteMnemonicScreen(
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(Screen.About.route) {
            AboutScreen(
                onBack = { navController.navigateBackOr(Screen.Home) },
                onLibUsed = {
                    navController.navigate(Screen.LibUsed.route)
                }
            )
        }

        composable(Screen.LibUsed.route) {
            LibUsedScreen(
                onBack = { navController.navigateBackOr(Screen.About) }
            )
        }

        composable(Screen.SettingsAppearance.route) {
            AppearanceSettingsScreen(
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(Screen.SettingsSecurity.route) {
            SecuritySettingsScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                userPreferencesRepository = userPreferencesRepository,
                activity = activity,
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }

        composable(Screen.SettingsAdvanced.route) {
            AdvancedSettingsScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                userPreferencesRepository = userPreferencesRepository,
                onBack = { navController.navigateBackOr(Screen.Home) },
                onViewSavedKeys = {
                    navController.navigate(Screen.WalletKeys.route)
                }
            )
        }

        composable(Screen.WalletKeys.route) {
            WalletKeysScreen(
                wallet = wallet,
                secureStorage = secureStorage,
                onBack = { navController.navigateBackOr(Screen.SettingsAdvanced) }
            )
        }

        composable(Screen.ImportStateless.route) { backStackEntry ->
            ImportStatelessScreen(
                takeScan = backStackEntry.rememberScanTaker(wallet.scanHandoff),
                onBack = { navController.navigateUp() },
                onWalletCreated = {
                    // Navigate to unified WalletDetailsScreen for stateless wallets
                    navController.navigate(Screen.WalletDetails.route) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                    }
                }
            )
        }

        composable(Screen.WhitePaper.route) {
            WhitePaperScreen(
                onBack = { navController.navigateBackOr(Screen.Home) }
            )
        }
    }

    // The controller set up as NavHost sets it up, but before the session gate reads it. After the
    // activity is recreated (a rotation, say), setting the graph is what restores the saved back
    // stack: done here, the gate sees the restored screen in this very composition and keeps it
    // out, where it would otherwise learn of it a frame late, after the NavHost had composed it.
    // NavHost repeats these calls with the same arguments, which changes nothing.
    val graph = remember(navController, startDestination) {
        navController.createGraph(startDestination = startDestination, builder = destinations)
    }
    navController.setViewModelStore(checkNotNull(LocalViewModelStoreOwner.current).viewModelStore)
    navController.graph = graph
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        navController.setLifecycleOwner(lifecycleOwner)
        onDispose {}
    }

    // Recomposes this on every change of destination. The state trails the controller by a frame
    // and starts out null, so the destination itself is taken from the controller.
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    LaunchedEffect(currentBackStackEntry) {
        AppLog.d("AppNavigation") { "DESTINATION CHANGED: ${currentBackStackEntry?.destination?.route}" }
    }
    val route = currentBackStackEntry.let { tracked ->
        (navController.currentBackStackEntry ?: tracked)?.destination?.route
    }

    // Session gate. Every pause ends the session (MainActivity.onPause), but a screen keeps
    // what it has composed: the seed words, the SeedQR, the root key, a key revealed in a
    // dialog. Without a session only the screens that open one stay composed; any other
    // screen leaves the composition at the next recomposition. On an emulator (Android 16)
    // that came before the window was drawn again in every trial, after power, Home and app
    // switches alike, so the old screen was not shown after the lock.
    val sessionActive by sessionViewModel.isSessionActive.collectAsState()
    val showNavHost = showsNavHost(sessionActive, route)

    // The move to Unlock, or to setup when no main password is left (a duress session has just
    // ended). It runs whenever the session ends, and whenever the gate closes or opens while
    // there is none; a run that finds the app on the right screen already (at startup, or just
    // after its own move) moves nothing. After the gate has closed it runs once the NavHost has
    // left the composition, so the NavHost comes back on that screen with no transition and
    // never animates away from the old one. A lock from inside the app opens Unlock itself and
    // leaves the gate open, which is why the end of the session is a trigger too: when that lock
    // ends a duress session, the app still has to land on setup, with the session's residue wiped.
    LaunchedEffect(sessionActive, showNavHost) {
        if (sessionActive) return@LaunchedEffect
        val target = sessionViewModel.routeAfterSessionEnd()
        // Setup follows a wipe; this instance feeds the theme and every
        // settings screen, so its cached values go too
        if (target == Screen.SetupPassword.route) userPreferencesRepository.reload()
        moveAfterSessionEnd(target, navController.currentDestination?.route)?.let { move ->
            navController.navigate(move) {
                popUpTo(0) { inclusive = true }
            }
        }
    }

    if (!showNavHost) {
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        return
    }

    NavHost(
        navController = navController,
        graph = graph,
        // Forward navigation: simplified for better performance
        enterTransition = {
            fadeIn(animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)) +
            slideInHorizontally(
                initialOffsetX = { (it * INITIAL_OFFSET_X).toInt() },
                animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)
            )
        },
        // Forward navigation: simplified exit
        exitTransition = {
            fadeOut(animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)) +
            slideOutHorizontally(
                targetOffsetX = { -(it * INITIAL_OFFSET_X).toInt() },
                animationSpec = tween(ANIMATION_DURATION, easing = FastOutSlowInEasing)
            )
        },
        // Back navigation (app bar back arrow, navigateUp, popBackStack)
        popEnterTransition = backEnter,
        popExitTransition = backExit,
        // Back navigation (predictive back gesture) - same animation, driven by gesture progress
        predictivePopEnterTransition = { backEnter.invoke(this) },
        predictivePopExitTransition = { backExit.invoke(this) }
    )
}

/** Set on the Unlock entry by [navigateToUnlockAfterManualLock]. */
private const val LOCKED_MANUALLY = "lockedManually"

/**
 * Lock from inside the app (the lock buttons on Home and Wallet Details). The new Unlock entry is
 * marked so the unlock screen skips its automatic fingerprint prompt: the user just chose to lock,
 * perhaps to hand the phone over or to switch vaults.
 */
fun NavHostController.navigateToUnlockAfterManualLock() {
    navigate(Screen.Unlock.route) {
        popUpTo(0) { inclusive = true }
    }
    currentBackStackEntry?.savedStateHandle?.set(LOCKED_MANUALLY, true)
}

/**
 * [pickSaveLocation] while PSBT files are on, else null. Read in the screen, since the graph is
 * built once and the setting can change meanwhile. Only asked before a picker opens: a duress
 * unlock resets every setting, so a save already under way never depends on it.
 */
@Composable
private fun savePsbtFileIfEnabled(
    preferences: UserPreferencesRepository,
    pickSaveLocation: (PsbtFileExport) -> Boolean
): ((PsbtFileExport) -> Boolean)? {
    val enabled by preferences.psbtFilesEnabled.collectAsState()
    return pickSaveLocation.takeIf { enabled }
}

/** Pop the back stack, or navigate to [fallback] when there is nothing to pop. */
private fun NavHostController.navigateBackOr(fallback: Screen) {
    if (!popBackStack()) {
        navigate(fallback.route)
    }
}

private fun encodeNavArg(value: String): String = URLEncoder.encode(value, "UTF-8")

private fun NavBackStackEntry.decodedStringArg(key: String): String? =
    arguments?.getString(key)?.let { URLDecoder.decode(it, "UTF-8") }
