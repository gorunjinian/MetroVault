package com.gorunjinian.metrovault.app

import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.gorunjinian.metrovault.navigation.AppNavigation
import com.gorunjinian.metrovault.core.storage.AppStorage
import com.gorunjinian.metrovault.core.ui.theme.MetroVaultTheme
import com.gorunjinian.metrovault.core.util.SecurityUtils
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.feature.auth.StorageProblemScreen
import com.gorunjinian.metrovault.feature.file.PsbtFilePicker
import com.gorunjinian.metrovault.feature.file.PsbtFileViewModel
import com.gorunjinian.metrovault.feature.settings.SettingsViewModel

// FragmentActivity, not AppCompatActivity: nothing here uses AppCompatDelegate,
// there are no XML layouts to inflate through AppCompatViewInflater, and Compose
// does all the theming. FragmentActivity is the real floor — BiometricPrompt
// requires it — and staying at that floor lets R8 drop appcompat's delegate and
// widget tree, worth ~7 KB of the release APK (measured by reverting it).
//
// This is independent of Theme.MetroVault's parent: that must stay AppCompat for
// androidx.biometric's sake on API 26–27 (see themes.xml) whichever base class is
// used here, and AppCompatActivity would still build and run against it. Going
// back up is a size regression, not a correctness one.
class MainActivity : FragmentActivity() {

    private lateinit var settingsViewModel: SettingsViewModel
    private lateinit var psbtFileViewModel: PsbtFileViewModel
    private lateinit var psbtFilePicker: PsbtFilePicker

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsViewModel = ViewModelProvider(this)[SettingsViewModel::class.java]
        // Always set up, whatever the setting says: after a recreation, a picker result may be
        // waiting to be delivered
        psbtFileViewModel = ViewModelProvider(this)[PsbtFileViewModel::class.java]
        psbtFilePicker = PsbtFilePicker(this, psbtFileViewModel.transfers)

        installSplashScreen().apply {
            setKeepOnScreenCondition {
                settingsViewModel.UserPreferencesRepository.value == null &&
                    settingsViewModel.storageProblem.value == null
            }
        }

        enableEdgeToEdge()

        // Disable screenshots
        SecurityUtils.disableScreenshots(this)

        setContent {
            val userPreferencesRepository by settingsViewModel.UserPreferencesRepository.collectAsState()
            val storageProblem by settingsViewModel.storageProblem.collectAsState()

            // Wait for UserPreferencesRepository to be initialized
            // The splash screen should keep showing until this is ready
            val prefs = userPreferencesRepository
            if (prefs != null) {
                val themeMode by prefs.themeMode.collectAsState()
                val blackThemeEnabled by prefs.blackThemeEnabled.collectAsState()
                
                val darkTheme = when (themeMode) {
                    UserPreferencesRepository.THEME_LIGHT -> false
                    UserPreferencesRepository.THEME_DARK -> true
                    else -> isSystemInDarkTheme()
                }

                // Enable dynamic color (Material You) only when System theme is selected
                val dynamicColor = themeMode == UserPreferencesRepository.THEME_SYSTEM

                MetroVaultTheme(
                    darkTheme = darkTheme,
                    blackTheme = blackThemeEnabled,
                    dynamicColor = dynamicColor
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        AppNavigation(
                            userPreferencesRepository = prefs,
                            onOpenPsbtFile = psbtFilePicker::pickPsbt,
                            onSavePsbtFile = psbtFilePicker::pickSaveLocation
                        )
                    }
                }
            } else if (storageProblem != null) {
                // The settings are in the storage too, so this follows the system theme
                MetroVaultTheme(darkTheme = isSystemInDarkTheme(), dynamicColor = false) {
                    val isOpening by settingsViewModel.isOpening.collectAsState()
                    storageProblem?.let { problem ->
                        StorageProblemScreen(problem, isOpening, onRetry = settingsViewModel::openStorage)
                    }
                }
            } else {
                // Show themed background while preferences load to prevent blank screen
                MetroVaultTheme(
                    darkTheme = true,
                    dynamicColor = false
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        // Empty - splash screen handles the loading state
                    }
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    override fun onPause() {
        super.onPause()
        // Clear clipboard when app goes to background for security
        SecurityUtils.clearClipboard(this)
        // Lock the app and wipe all sensitive keys from memory when backgrounded
        // User will need to re-authenticate when returning to the app
        Wallet.getInstance(applicationContext).emergencyWipe()
        // Android may kill the app from here on: a changed setting must be on disk by then
        AppStorage.get(applicationContext).flush()
        // A PSBT read from a file waits for one unlock, so leaving the app before that drops it, and
        // how a save ended is no one's business once the app is left. A rotation pauses the app too,
        // but nobody has left.
        if (!isChangingConfigurations) {
            psbtFileViewModel.transfers.dropImport()
            psbtFileViewModel.transfers.forgetSaveResult()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Only clear sensitive data when the activity is actually being destroyed
        // This happens when:
        // 1. User explicitly closes the app
        // 2. System kills the process due to memory pressure
        // 3. User swipes away the app from recents
        if (isFinishing) {
            // Activity is finishing (user closed it or swiped from recents)
            Wallet.getInstance(applicationContext).emergencyWipe()
        }
        // Note: If system kills process without calling onDestroy,
        // data is automatically cleared since the process is terminated
    }
}
