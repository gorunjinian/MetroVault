package com.gorunjinian.metrovault.feature.home

import android.annotation.SuppressLint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalView
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.togetherWith
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.NavHostController
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.QuickShortcut
import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository
import com.gorunjinian.metrovault.navigation.Screen
import com.gorunjinian.metrovault.navigation.navigateToUnlockAfterManualLock
import com.gorunjinian.metrovault.navigation.openWalletFeature
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.feature.settings.SettingsContent
import com.gorunjinian.metrovault.feature.wallet.list.WalletsListContent
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds


enum class BottomNavTab {
    WALLETS, SETTINGS
}

@SuppressLint("LocalContextResourcesRead")

@Composable
fun HomeScreen(
    navController: NavHostController,
    wallet: Wallet,
    secureStorage: SecureStorage,
    userPreferencesRepository: UserPreferencesRepository,
    activity: androidx.fragment.app.FragmentActivity?,
    onCompleteMnemonic: () -> Unit,
    onAppearanceSettings: () -> Unit,
    onSecuritySettings: () -> Unit,
    onAdvancedSettings: () -> Unit,
    onAbout: () -> Unit,
    onWhitePaper: () -> Unit = {}
) {
    var selectedTab by rememberSaveable { mutableStateOf(BottomNavTab.WALLETS) }
    var showCreateDialog by remember { mutableStateOf(false) }

    // Height of the floating FAB + nav bar overlay (including the system navigation bar inset),
    // measured so page content can scroll fully clear of it
    var floatingBarHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val floatingBarHeight = if (floatingBarHeightPx > 0) {
        with(density) { floatingBarHeightPx.toDp() }
    } else {
        160.dp // Until the first measurement
    }
    // Content scrolls behind the floating bar, so the padding goes inside the lists
    // (contentPadding) rather than shrinking their viewport
    val pageContentPadding = PaddingValues(
        start = 16.dp,
        end = 16.dp,
        top = 8.dp,
        bottom = floatingBarHeight + 16.dp
    )

    // FIX: Observe loading state for UI feedback (Bug #3 & #4)
    val isLoading by wallet.isLoading.collectAsState()
    val storedPassphraseNotices by wallet.storedPassphraseNotices.collectAsState()
    
    // Edit mode state for wallet list
    var isEditMode by remember { mutableStateOf(false) }

    val pagerState = rememberPagerState(
        pageCount = { 2 },
        initialPage = when (selectedTab) {
            BottomNavTab.WALLETS -> 0
            BottomNavTab.SETTINGS -> 1
        }
    )

    // Coroutine scope for tab navigation
    val scope = rememberCoroutineScope()
    
    // View for haptic feedback
    val view = LocalView.current

    // OPTIMIZATION: Cache lambda callbacks to prevent recreation during swipe
    // These lambdas capture stable references and don't change during normal operation
    val onWalletClickCallback = remember<(String) -> Unit>(wallet, navController, scope) {
        { walletId ->
            scope.launch {
                val loaded = wallet.openWallet(walletId)
                if (loaded) {
                    navController.navigate(Screen.WalletDetails.route)
                }
            }
        }
    }

    val onShortcutCallback = remember<(String, QuickShortcut) -> Unit>(wallet, navController, scope) {
        { walletId, shortcut ->
            scope.launch {
                val loaded = wallet.openWallet(walletId)
                if (loaded) {
                    navController.openWalletFeature(wallet, shortcut.feature)
                }
            }
        }
    }


    // Sync pager to selectedTab on configuration change/rotation
    // This ensures the pager shows the correct page even if rememberPagerState
    // couldn't restore its state properly
    LaunchedEffect(Unit) {
        val expectedPage = when (selectedTab) {
            BottomNavTab.WALLETS -> 0
            BottomNavTab.SETTINGS -> 1
        }
        if (pagerState.currentPage != expectedPage) {
            pagerState.scrollToPage(expectedPage)
        }
    }

    // Sync tab selection with pager - use settledPage to avoid recomposition during swipe
    // settledPage only updates after the swipe animation completes, preventing mid-animation jank
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val targetTab = when (page) {
                0 -> BottomNavTab.WALLETS
                1 -> BottomNavTab.SETTINGS
                else -> BottomNavTab.WALLETS
            }
            if (selectedTab != targetTab) {
                selectedTab = targetTab
            }
        }
    }

    // Show loading dialog when wallet is being opened
    if (isLoading) {
        LoadingDialog()
    }
    
    // Handle back gesture/button to exit edit mode
    BackHandler(enabled = isEditMode) {
        isEditMode = false
    }
    
    // Exit edit mode when switching away from Wallets tab
    LaunchedEffect(pagerState.currentPage) {
        if (pagerState.currentPage != 0 && isEditMode) {
            isEditMode = false
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background, // Use normal background
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = "Metro Vault",
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    // Easter egg: Long-press icon for 5 seconds to view Bitcoin Whitepaper
                    var isLongPressing by remember { mutableStateOf(false) }
                    
                    LaunchedEffect(isLongPressing) {
                        if (isLongPressing) {
                            delay(5000L.milliseconds) // 5 seconds
                            if (isLongPressing) {
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                onWhitePaper()
                            }
                        }
                    }
                    
                    Icon(
                        painter = painterResource(R.drawable.ic_metrovault),
                        contentDescription = "Metro Vault",
                        modifier = Modifier
                            .padding(start = 12.dp)
                            .size(28.dp)
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onPress = {
                                        isLongPressing = true
                                        try {
                                            awaitRelease()
                                        } finally {
                                            isLongPressing = false
                                        }
                                    }
                                )
                            },
                        tint = MaterialTheme.colorScheme.primary
                    )
                },
                actions = {
                    // Edit button - only on Wallets tab
                    if (pagerState.currentPage == 0) {
                        IconButton(onClick = { isEditMode = !isEditMode }) {
                            Icon(
                                painter = painterResource(
                                    if (isEditMode) R.drawable.ic_check else R.drawable.ic_edit
                                ),
                                contentDescription = if (isEditMode) "Done Editing" else "Edit Wallets",
                                modifier = if (isEditMode) Modifier.size(28.dp) else Modifier
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent
                )
            )
        }
        // No bottomBar or floatingActionButton - we overlay them together
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize()
        ) {
            // Main content with top padding only, extending to bottom
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = padding.calculateTopPadding()),
                key = { it },
                beyondViewportPageCount = 1,
                // Disable swiping in edit mode to prevent accidental page changes
                userScrollEnabled = !isEditMode
            ) { page ->
                // Pages fill the screen down to the bottom edge; each list clears the floating
                // nav through pageContentPadding
                Box(modifier = Modifier.fillMaxSize()) {
                    when (page) {
                        0 -> {
                            // Filter out BIP85 from shortcuts if disabled
                            val bip85Enabled = userPreferencesRepository.bip85Enabled.collectAsState().value
                            val filteredShortcuts = userPreferencesRepository.quickShortcuts.collectAsState().value
                                .filter { bip85Enabled || it != QuickShortcut.BIP85 }
                            
                            WalletsListContent(
                                wallet = wallet,
                                secureStorage = secureStorage,
                                isEditMode = isEditMode,
                                autoExpandSingleWallet = userPreferencesRepository.autoExpandSingleWallet.collectAsState().value,
                                quickShortcuts = filteredShortcuts,
                                contentPadding = pageContentPadding,
                                onWalletClick = onWalletClickCallback,
                                onShortcut = onShortcutCallback
                            )
                        }
                        1 -> SettingsContent(
                            contentPadding = pageContentPadding,
                            onAppearanceSettings = onAppearanceSettings,
                            onSecuritySettings = onSecuritySettings,
                            onAdvancedSettings = onAdvancedSettings,
                            onCompleteMnemonic = onCompleteMnemonic,
                            onAbout = onAbout
                        )
                    }
                }
            }
            
            // Floating bottom area: FAB + Navigation bar stacked vertically
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onSizeChanged { floatingBarHeightPx = it.height }
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Add/Scan pill above the nav bar - centered over lock button (hidden in edit mode)
                val canShowFab = pagerState.currentPage == 0

                // Determine what to show: FAB, Info message, or nothing
                // Using a sealed approach with AnimatedContent for smooth crossfade
                val fabState = when {
                    isEditMode && pagerState.currentPage == 0 -> "edit_info"
                    canShowFab && !isEditMode -> "fab"
                    else -> "none"
                }
                
                androidx.compose.animation.AnimatedContent(
                    targetState = fabState,
                    transitionSpec = {
                        androidx.compose.animation.fadeIn(
                            animationSpec = androidx.compose.animation.core.tween(200)
                        ) togetherWith androidx.compose.animation.fadeOut(
                            animationSpec = androidx.compose.animation.core.tween(200)
                        ) using androidx.compose.animation.SizeTransform(clip = false)
                    },
                    label = "fab_edit_crossfade"
                ) { state ->
                    when (state) {
                        "edit_info" -> {
                            Surface(
                                modifier = Modifier
                                    .padding(bottom = 12.dp)
                                    .padding(horizontal = 8.dp),
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                tonalElevation = 2.dp
                            ) {
                                Text(
                                    text = buildAnnotatedString {
                                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                            append("Drag")
                                        }
                                        append(" the handle to rearrange or ")
                                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                            append("tap on wallet")
                                        }
                                        append(" card to rename")
                                    },
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                            }
                        }
                        "fab" -> {
                            HomeActionPill(
                                onAdd = { showCreateDialog = true },
                                onScan = { navController.navigate(Screen.Scan.createRoute(inWallet = false)) },
                                modifier = Modifier.padding(bottom = 12.dp)
                            )
                        }
                        else -> {
                            // Empty spacer the pill's height, so page padding doesn't change
                            Spacer(modifier = Modifier.height(HomeActionPillHeight + 12.dp))
                        }
                    }
                }
                
                // Floating pill-shaped bottom navigation bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(percent = 50))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Wallets Tab
                    NavigationBarItem(
                        selected = selectedTab == BottomNavTab.WALLETS,
                        onClick = {
                            if (pagerState.currentPage != 0) {
                                selectedTab = BottomNavTab.WALLETS
                                scope.launch { pagerState.animateScrollToPage(0) }
                            }
                        },
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_wallet),
                                contentDescription = "Wallets"
                            )
                        },
                        label = { Text("Wallets") },
                        modifier = Modifier.weight(1f)
                    )
                    
                    // Left divider
                    VerticalDivider(
                        modifier = Modifier.height(32.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    
                    // Lock button in center with Satoshi quote easter egg
                    // Long-press for 5 seconds shows a random Satoshi quote
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val satoshiQuotes = context.resources.getStringArray(R.array.satoshi_quotes)
                    var isLockLongPressing by remember { mutableStateOf(false) }
                    var quoteTriggered by remember { mutableStateOf(false) }
                    var showQuoteDialog by remember { mutableStateOf<String?>(null) }
                    
                    LaunchedEffect(isLockLongPressing) {
                        if (isLockLongPressing) {
                            delay(5000L.milliseconds) // 5 seconds
                            if (isLockLongPressing) {
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                quoteTriggered = true
                                showQuoteDialog = satoshiQuotes.random()
                            }
                        }
                    }
                    
                    // Quote Dialog
                    showQuoteDialog?.let { quote ->
                        AlertDialog(
                            onDismissRequest = { showQuoteDialog = null },
                            icon = {
                                Text(
                                    text = "₿",
                                    style = MaterialTheme.typography.headlineLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            },
                            title = {
                                Text(
                                    text = "Satoshi Nakamoto",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            },
                            text = {
                                Text(
                                    text = quote,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = { showQuoteDialog = null }) {
                                    Text("Dismiss")
                                }
                            }
                        )
                    }
                    
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .size(56.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onTap = {
                                        // Only lock if quote wasn't triggered
                                        if (!quoteTriggered) {
                                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                            wallet.emergencyWipe()
                                            navController.navigateToUnlockAfterManualLock()
                                        }
                                        quoteTriggered = false
                                    },
                                    onPress = {
                                        isLockLongPressing = true
                                        try {
                                            awaitRelease()
                                        } finally {
                                            isLockLongPressing = false
                                        }
                                    }
                                )
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_lock),
                            contentDescription = "Lock",
                            modifier = Modifier.size(28.dp),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    
                    // Right divider
                    VerticalDivider(
                        modifier = Modifier.height(32.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    
                    // Settings Tab
                    NavigationBarItem(
                        selected = selectedTab == BottomNavTab.SETTINGS,
                        onClick = {
                            if (pagerState.currentPage != 1) {
                                selectedTab = BottomNavTab.SETTINGS
                                scope.launch { pagerState.animateScrollToPage(1) }
                            }
                        },
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_settings),
                                contentDescription = "Settings"
                            )
                        },
                        label = { Text("Settings") },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    // Create Wallet Dialog
    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Add Wallet",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Create New Wallet - Card option
                    Surface(
                        onClick = {
                            showCreateDialog = false
                            navController.navigate(Screen.CreateWallet.route)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Surface(
                                shape = androidx.compose.foundation.shape.CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_add),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(10.dp)
                                        .size(20.dp),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Create New Wallet",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Generate a new wallet",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    
                    // Import Existing Wallet - Card option
                    Surface(
                        onClick = {
                            showCreateDialog = false
                            navController.navigate(Screen.ImportWallet.route)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Surface(
                                shape = androidx.compose.foundation.shape.CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_download),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(10.dp)
                                        .size(20.dp),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Import Existing Wallet",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Restore from seed phrase",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    
                    // Import Multisig Wallet - Card option
                    Surface(
                        onClick = {
                            showCreateDialog = false
                            navController.navigate(Screen.ImportMultisig.route)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Surface(
                                shape = androidx.compose.foundation.shape.CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_account_tree),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(10.dp)
                                        .size(20.dp),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Import Multisig Wallet",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Scan a multisig descriptor or config",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // Import Stateless - Card option
                    Surface(
                        onClick = {
                            showCreateDialog = false
                            navController.navigate(Screen.ImportStateless.route)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Surface(
                                shape = androidx.compose.foundation.shape.CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_qr_code_scanner),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(10.dp)
                                        .size(20.dp),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Import Stateless",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Temporary in-memory wallet",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    // A wallet that asks for its passphrase on a key whose full seed another wallet saves (left
    // by an older version): said once per key, after unlock. Nothing is changed for the user
    storedPassphraseNotices.firstOrNull()?.let { notice ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Passphrase Stored on Device") },
            text = { Text(notice.notice()) },
            confirmButton = {
                TextButton(onClick = { scope.launch { wallet.storedPassphraseNoticeShown(notice) } }) {
                    Text("OK")
                }
            }
        )
    }
}

/**
 * Loading dialog shown while wallet is being decrypted and loaded.
 * Provides visual feedback during the PBKDF2 key derivation process.
 */
@Composable
fun LoadingDialog() {
    Dialog(
        onDismissRequest = { /* Cannot dismiss */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        Card(
            modifier = Modifier
                .padding(16.dp),
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(48.dp),
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Loading wallet...",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}