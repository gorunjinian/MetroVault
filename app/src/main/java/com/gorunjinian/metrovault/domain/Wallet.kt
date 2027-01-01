package com.gorunjinian.metrovault.domain

import android.annotation.SuppressLint
import android.content.Context
import androidx.compose.runtime.Stable
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.util.NetworkUtils
import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.BitcoinAddress
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.data.model.WalletCreationResult
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.data.model.WalletKind
import com.gorunjinian.metrovault.data.model.WalletProfile
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.SilentPaymentKeys
import com.gorunjinian.metrovault.data.model.WalletState
import com.gorunjinian.metrovault.data.model.CoordinatorExportError
import com.gorunjinian.metrovault.data.model.CoordinatorExportResult
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.account
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.domain.service.bitcoin.KeyEncodingService
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseFingerprint
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseSeeds
import com.gorunjinian.metrovault.domain.service.bitcoin.CoordinatorExportService
import com.gorunjinian.metrovault.domain.service.multisig.BSMS
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeed
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.psbt.MessageSigningShape
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtFinalizer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtNetworkMatcher
import com.gorunjinian.metrovault.domain.service.psbt.PsbtOutputClassifier
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.SigningError
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.domain.service.scan.ExtendedKeyChecker
import com.gorunjinian.metrovault.domain.service.scan.KeyCheck
import com.gorunjinian.metrovault.domain.service.scan.ScanHandoff
import com.gorunjinian.metrovault.domain.service.scan.ScanWallet
import com.gorunjinian.metrovault.domain.service.scan.ScannedExtendedKey
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionDecoder
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionDetails
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletSigningService
import com.gorunjinian.metrovault.data.repository.WalletListStore
import com.gorunjinian.metrovault.data.repository.WalletRepository
import com.gorunjinian.metrovault.domain.manager.CoordinatorExportManager
import com.gorunjinian.metrovault.domain.manager.LocalCosignerCheck
import com.gorunjinian.metrovault.domain.manager.PassphraseManager
import com.gorunjinian.metrovault.domain.manager.SilentPaymentManager
import com.gorunjinian.metrovault.domain.manager.StatelessWalletManager
import com.gorunjinian.metrovault.domain.manager.WalletCreationManager
import com.gorunjinian.metrovault.domain.manager.WalletAccountManager
import com.gorunjinian.metrovault.domain.manager.WalletSessionManager
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.domain.service.util.WalletConstants
import com.gorunjinian.vaultovich.OutputOwnership
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.SingleSigAccount
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.verifyOutput
import fr.acinq.secp256k1.Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Main Wallet Manager for the application.
 * Coordinates between the UI, SecureStorage, and the BitcoinService.
 *
 * Simplified architecture:
 * - Session key derived at login (PBKDF2 + HKDF)
 * - All wallet operations use session key (<5ms each)
 * - No repeated PBKDF2 during session
 * 
 * Marked as @Stable for Compose: although this class contains mutable internal state,
 * it's a singleton whose identity doesn't change, so Compose shouldn't recompose just
 * because this instance is passed as a parameter.
 */
@Stable
class   Wallet(context: Context) : WalletPassphrases, MultisigImportWallet {

    private val secureStorage = SecureStorage(context)
    private val bitcoinService = BitcoinService()
    private val addressService = AddressService()
    private val multisigAddressService = MultisigAddressService()
    private val multisigChangeValidator = MultisigChangeValidator(multisigAddressService)
    private val psbtNetworkMatcher = PsbtNetworkMatcher(multisigChangeValidator)
    private val sessionKeyManager = SessionKeyManager.getInstance()

    private val walletStates = ConcurrentHashMap<String, WalletState>()
    private val walletList = WalletListStore()
    override val wallets: StateFlow<List<WalletMetadata>> = walletList.wallets

    // Managers for better separation of concerns
    private val passphraseManager = PassphraseManager(secureStorage, bitcoinService)
    private val sessionManager = WalletSessionManager(secureStorage, passphraseManager)
    private val accountManager = WalletAccountManager(secureStorage, walletList)
    private val statelessWalletManager = StatelessWalletManager(bitcoinService)
    private val silentPaymentManager = SilentPaymentManager()
    private val signingService = WalletSigningService(secureStorage, bitcoinService, multisigChangeValidator)
    private val keyEncodingService = KeyEncodingService()
    private val coordinatorExportManager =
        CoordinatorExportManager(keyEncodingService, CoordinatorExportService(keyEncodingService))

    // Repository for wallet CRUD and state management, sharing the in-memory wallet state.
    // isDecoyMode is passed as a lambda since it's dynamic (depends on session state)
    private val walletRepository = WalletRepository(
        secureStorage = secureStorage,
        bitcoinService = bitcoinService,
        passphraseManager = passphraseManager,
        walletStates = walletStates,
        walletList = walletList,
        getIsDecoyMode = { isDecoyMode }
    )
    private val creationManager = WalletCreationManager(
        secureStorage, bitcoinService, silentPaymentManager, passphraseManager, sessionKeyManager,
        walletRepository, walletList
    )

    /** A scan on its way to the screen that will use it; dropped on lock and on returning Home. */
    val scanHandoff = ScanHandoff()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private var activeWalletId: String? = null

    // isDecoyMode now delegated to sessionManager
    var isDecoyMode: Boolean
        get() = sessionManager.isDecoyMode
        private set(_) { /* no-op, managed by sessionManager */ }

    companion object {
        private const val TAG = "Wallet"

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: Wallet? = null

        fun getInstance(context: Context): Wallet {
            return instance ?: synchronized(this) {
                instance ?: Wallet(context.applicationContext).also { instance = it }
            }
        }
    }

    // ==================== Session Management ====================

    /**
     * Sets the session after successful login.
     * Called by the login screen after SecureStorage.verifyPassword() succeeds.
     * Runs migration silently on background thread if needed.
     */
    suspend fun setSession(isDecoy: Boolean) {
        sessionManager.setSession(isDecoy)
    }

    /**
     * Clears the session and all sensitive data.
     */
    fun clearSession() {
        sessionManager.clearSession { unloadAllWallets() }
    }

    /**
     * Emergency wipe - clears all sensitive data immediately.
     * Also wipes any active stateless wallet and any scan not yet handed over.
     */
    fun emergencyWipe() {
        wipeStatelessWallet()
        scanHandoff.clear()
        sessionManager.emergencyWipe { clearSession() }
    }

    // ==================== Wallet List Operations ====================

    /**
     * Loads wallet metadata list for display.
     * Fast operation (<10ms) - no decryption needed for metadata.
     * Delegates to WalletRepository.
     */
    suspend fun loadWalletList(): Boolean = walletRepository.loadWalletList()

    /**
     * Refreshes the wallet list using current session.
     */
    suspend fun refreshWallets(): Boolean = loadWalletList()

    // ==================== Wallet Creation (delegated to WalletCreationManager) ====================

    fun generateMnemonic(wordCount: Int, userEntropy: ByteArray? = null): List<String> {
        return bitcoinService.generateMnemonicWithUserEntropy(wordCount, userEntropy)
    }

    /**
     * Creates a wallet from mnemonic in the current vault. See [WalletCreationManager.createWallet]
     * for the security model around the stored seed and the passphrase.
     *
     * @param savePassphraseLocally If false (the default, as in both wizards), only base seed
     *        (without passphrase) is saved, and hasPassphrase is set to require re-entry on open
     */
    suspend fun createWallet(
        name: String,
        mnemonic: List<String>,
        derivationPath: String,
        passphrase: String = "",
        savePassphraseLocally: Boolean = false,
        accountNumber: Int = 0
    ): WalletCreationResult = creationManager.createWallet(
        name, mnemonic, derivationPath, passphrase, savePassphraseLocally, accountNumber, isDecoyMode
    )

    /**
     * Creates a multisig wallet from a parsed configuration. At least one cosigner must be a
     * saved key, proven from its seed ([checkLocalCosigners]), or a scanned cosigner seed.
     *
     * @return the new wallet id on success, or null on failure
     */
    override suspend fun createMultisigWallet(name: String, config: MultisigConfig): String? =
        creationManager.createMultisigWallet(name, config, isDecoyMode)

    /**
     * Which of [config]'s cosigners are keys saved in this vault: a saved key's fingerprint counts
     * only when the key's seed gives the xpub the setup lists beside it, at the path it lists.
     * Throws when the session has ended. Runs on the IO dispatcher, as it reads every saved key
     * from storage.
     */
    override suspend fun checkLocalCosigners(config: MultisigConfig): LocalCosignerCheck =
        withContext(Dispatchers.IO) { creationManager.checkLocalCosigners(config, isDecoyMode) }

    // ==================== Multisig Registration / Verification ====================

    /**
     * Checksum of a multisig wallet's current descriptor (BIP-380), or "" for non-multisig.
     * Used to bind the verified flag to the exact descriptor that was registered.
     */
    fun multisigDescriptorChecksum(metadata: WalletMetadata): String =
        metadata.multisigConfig?.rawDescriptor?.let { BSMS.descriptorChecksum(it) } ?: ""

    /** Whether the given multisig wallet is registered/verified against its current descriptor. */
    fun isMultisigRegistered(metadata: WalletMetadata): Boolean =
        metadata.isMultisigRegistered(multisigDescriptorChecksum(metadata))

    /**
     * Marks a multisig wallet as verified/registered for signing, binding the verified flag to a
     * checksum of its current descriptor. Returns false if the wallet is missing or not multisig.
     */
    fun markMultisigVerified(walletId: String): Boolean {
        val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode) ?: return false
        val config = metadata.multisigConfig
        if (!metadata.isMultisig || config == null) {
            AppLog.e(TAG) { "Cannot verify non-multisig wallet" }
            return false
        }
        val updated = metadata.copy(
            multisigVerified = true,
            multisigVerifiedDescriptorChecksum = BSMS.descriptorChecksum(config.rawDescriptor)
        )
        if (!secureStorage.updateWalletMetadata(updated, isDecoyMode)) {
            AppLog.e(TAG) { "Failed to persist multisig verification" }
            return false
        }
        // Refresh in-memory list so observers (Wallet Details) reflect the change without a reload
        walletList.replace(updated)
        AppLog.d(TAG) { "Multisig wallet registered/verified" }
        return true
    }

    // ==================== Wallet Loading ====================


    /**
     * Opens a wallet - loads it into memory for operations.
     * Fast operation (<10ms) - just AES decryption.
     * Delegates to WalletRepository for loading logic.
     */
    suspend fun openWallet(walletId: String, showLoading: Boolean = true): Boolean {
        // Exactly one wallet is ever active: opening a persisted wallet disposes any stateless one,
        // so signing/address generation can never fall through to the wrong keys.
        statelessWalletManager.wipe()

        // Already loaded and active
        if (walletStates.containsKey(walletId) && activeWalletId == walletId) {
            return true
        }

        // Loaded but not active
        if (walletStates.containsKey(walletId)) {
            return setActiveWallet(walletId)
        }

        // Need to load from storage
        if (showLoading) _isLoading.value = true

        return try {
            val [success, _] = walletRepository.loadWalletFull(walletId)
            if (success) {
                activeWalletId = walletId
            }
            success
        } finally {
            if (showLoading) _isLoading.value = false
        }
    }

    fun setActiveWallet(walletId: String): Boolean {
        return if (walletStates.containsKey(walletId)) {
            // Exactly one wallet is ever active: a persisted wallet displaces any stateless one
            statelessWalletManager.wipe()
            activeWalletId = walletId
            AppLog.d(TAG) { "Active wallet set" }
            true
        } else {
            AppLog.w(TAG) { "Cannot set active: wallet not loaded" }
            false
        }
    }

    /** The open single-key wallet, stateless or stored; null for a multisig wallet, or with none open. */
    fun getActiveWalletState(): WalletState? =
        statelessWalletManager.get() ?: walletRepository.getActiveWalletState(activeWalletId)

    /** The account the open single-key wallet is at, with its keys. */
    fun getActiveAccount(): SeedAccount? = getActiveWalletState()?.account()

    /** The stored record of the open wallet; null for a stateless wallet, which has none, or with none open. */
    private fun activeMetadata(): WalletMetadata? =
        if (statelessWalletManager.get() != null) null
        else activeWalletId?.let { secureStorage.loadWalletMetadata(it, isDecoyMode) }

    /** What the open wallet's addresses are derived from. */
    private sealed interface AddressSource {
        class SingleKey(val account: SeedAccount) : AddressSource
        class Multisig(val config: MultisigConfig) : AddressSource
    }

    /** Null for a silent payment wallet too: it has no address chain, as each output it receives is tweaked per payment. */
    private fun activeAddressSource(): AddressSource? = when (getActiveWalletProfile()?.kind) {
        WalletKind.SINGLE_SIG -> getActiveAccount()?.let { AddressSource.SingleKey(it) }
        WalletKind.MULTISIG -> activeMetadata()?.multisigConfig?.let { AddressSource.Multisig(it) }
        WalletKind.SILENT_PAYMENT, null -> null
    }

    // ==================== Wallet Operations ====================

    suspend fun deleteWallet(walletId: String): Boolean = walletRepository.deleteWallet(walletId)

    /** Deletes a saved key, with the wallets that can't sign without it. See [WalletRepository.deleteKey]. */
    suspend fun deleteKey(key: WalletKeys): Boolean = walletRepository.deleteKey(key)

    suspend fun renameWallet(walletId: String, newName: String): Boolean =
        walletRepository.renameWallet(walletId, newName)

    fun swapWallets(index1: Int, index2: Int) = walletRepository.swapWallets(index1, index2)

    suspend fun saveWalletListOrder(): Boolean = walletRepository.saveWalletListOrder()

    // ==================== Account Management (delegated to WalletAccountManager) ====================

    /** Add a new account number to a wallet. Returns false if already exists. */
    suspend fun addAccountToWallet(walletId: String, accountNumber: Int): Boolean =
        accountManager.addAccount(walletId, accountNumber, isDecoyMode)

    /**
     * Remove an account from a wallet.
     * Returns false if: account doesn't exist, is currently active, or is the last account.
     */
    suspend fun removeAccountFromWallet(walletId: String, accountNumber: Int): Boolean =
        accountManager.removeAccount(walletId, accountNumber, isDecoyMode)

    /**
     * Move a persisted single-seed wallet to [format] (any of the four single-sig BIP purposes or
     * BIP-352 Silent Payments) on the given network, without re-importing the seed. Pass the
     * current format to change only the network, or the current network to change only the
     * format. The master key, fingerprint, seed, accounts list and custom account names are all
     * preserved; only `derivationPath` (rewritten under the new purpose and coin type at the
     * current active account) and the silent-payment flag change. The wallet is then unloaded
     * and reloaded so `WalletState` rebuilds against the new path.
     *
     * The cached silent-payment scan/spend pubkeys depend on both purpose and coin type, so they
     * are cleared here and re-derived by [persistAndReload] when the target is Silent Payments —
     * from the master key in memory, which for a passphrase wallet is the with-passphrase one,
     * the same identity creation uses. Rejects multisig (BIP-48 has a cosigner-fixed script type
     * and network-bound cosigner xpubs) and missing-metadata calls. A call that changes nothing
     * returns `true` without touching storage.
     */
    suspend fun changeDerivation(walletId: String, format: AddressFormat, testnet: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode)
                ?: return@withContext false
            if (metadata.isMultisig) return@withContext false
            val newPath = DerivationPaths.account(format, metadata.activeAccountNumber, testnet)
            if (newPath == metadata.getActiveDerivationPath() &&
                metadata.isSilentPayment == format.isSilentPayment
            ) return@withContext true
            persistAndReload(
                metadata.copy(
                    derivationPath = newPath,
                    isSilentPayment = format.isSilentPayment,
                    silentPaymentScanPubKey = "",
                    silentPaymentSpendPubKey = ""
                )
            )
        }

    /**
     * Persist [updated] metadata (whose `derivationPath` has been rewritten), publish the new list,
     * reload the wallet so its `WalletState` is rebuilt against the new path, and refresh the
     * cached silent-payment pubkeys if the wallet is SP-flagged. Returns the reload result;
     * `false` if the metadata write failed.
     */
    private suspend fun persistAndReload(updated: WalletMetadata): Boolean {
        if (!withContext(Dispatchers.IO) { secureStorage.updateWalletMetadata(updated, isDecoyMode) }) return false
        walletList.replace(updated)
        unloadWallet(updated.id)
        val reloaded = openWallet(updated.id)
        if (reloaded) refreshSilentPaymentPubkeysIfSp(updated.id)
        return reloaded
    }

    /** Switch active account. Reloads wallet with new derivation path. */
    suspend fun switchActiveAccount(walletId: String, accountNumber: Int): Boolean {
        val switched = accountManager.switchAccount(
            walletId, accountNumber, isDecoyMode,
            onUnloadWallet = { unloadWallet(it) },
            onOpenWallet = { openWallet(it) }
        )
        if (switched) refreshSilentPaymentPubkeysIfSp(walletId)
        return switched
    }

    /**
     * For an SP-flagged wallet, re-derive the scan/spend pubkeys at the now-active account and
     * persist them to metadata so the cached `sp1q…` shown in locked-state matches the new active
     * account. No-op for non-SP wallets or when the master key isn't currently in memory.
     *
     * Also a no-op when the loaded master key isn't the wallet's own (its fingerprint differs from
     * the stored one): a passphrase added via the shortcut, or a mistyped one, must not overwrite
     * the cached pubkeys with another wallet's.
     */
    private fun refreshSilentPaymentPubkeysIfSp(walletId: String) {
        val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode) ?: return
        if (!metadata.isSilentPayment) return
        val account = walletStates[walletId]?.account() ?: return
        if (!account.fingerprintHex.equals(metadata.masterFingerprint, ignoreCase = true)) return
        val keys = runCatching {
            silentPaymentManager.deriveKeys(account.master, metadata.activeAccountNumber, account.isTestnet)
        }.getOrNull() ?: return
        val newScanHex = keys.scanPublicKey.toHex()
        val newSpendHex = keys.spendPublicKey.toHex()
        if (metadata.silentPaymentScanPubKey == newScanHex &&
            metadata.silentPaymentSpendPubKey == newSpendHex
        ) return
        val updated = metadata.copy(
            silentPaymentScanPubKey = newScanHex,
            silentPaymentSpendPubKey = newSpendHex
        )
        if (secureStorage.updateWalletMetadata(updated, isDecoyMode)) {
            walletList.replace(updated)
        }
    }

    /**
     * Get active account number for active wallet. A stateless wallet has no metadata, so its
     * account comes from its derivation path.
     */
    fun getActiveAccountNumber(): Int {
        statelessWalletManager.get()?.let { return DerivationPaths.getAccountNumber(it.derivationPath) }
        return accountManager.getActiveAccountNumber(activeWalletId)
    }

    /**
     * Rename an account's display name.
     * Pass empty string or default name ("Account N") to remove custom name.
     */
    suspend fun renameAccount(walletId: String, accountNumber: Int, newName: String): Boolean =
        accountManager.renameAccount(walletId, accountNumber, newName, isDecoyMode)

    /**
     * Addresses-screen start indices (receive, change) for the active wallet's active account.
     * Stateless wallets have no metadata to read from and always start at 0.
     */
    fun getAddressStartIndices(): Pair<Int, Int> {
        if (statelessWalletManager.get() != null) return 0 to 0
        return accountManager.getAddressStartIndices(activeWalletId)
    }

    /**
     * Persist Addresses-screen start indices for the active wallet's active account.
     * Returns false for stateless wallets, which have nowhere to store the preference;
     * the screen then keeps the values for the current visit only.
     */
    suspend fun setAddressStartIndices(receiveStart: Int, changeStart: Int): Boolean {
        if (statelessWalletManager.get() != null) return false
        val walletId = activeWalletId ?: return false
        return accountManager.setAddressStartIndices(
            walletId, getActiveAccountNumber(), receiveStart, changeStart, isDecoyMode
        )
    }

    // ==================== Memory Management ====================

    fun unloadWallet(walletId: String) {
        walletRepository.unloadWallet(walletId)
        if (activeWalletId == walletId) activeWalletId = null
    }

    /**
     * Wipe all wallet keys from memory but keep metadata list.
     * Use when navigating away from wallet screens (security).
     * Resets RAM to same state as fresh app launch, which includes disposing
     * the in-memory stateless wallet: returning Home is "done with the wallet".
     * Delegates to WalletRepository.
     */
    fun unloadAllWalletKeys() {
        statelessWalletManager.wipe()
        scanHandoff.clear()
        walletRepository.unloadAllWalletKeys()
        activeWalletId = null
    }

    /**
     * Full session wipe - clears both keys AND metadata.
     * Use for lock/logout/emergency wipe.
     * Delegates to WalletRepository.
     */
    fun unloadAllWallets() {
        statelessWalletManager.wipe()
        scanHandoff.clear()
        walletRepository.unloadAllWallets()
        activeWalletId = null
    }

    // ==================== Stateless Wallet (delegated to StatelessWalletManager) ====================
    
    /** Computes the master fingerprint for a mnemonic without modifying any state. */
    fun computeFingerprintOnly(
        mnemonic: List<String>,
        passphrase: String = "",
        derivationPath: String,
        rule: PassphraseRule = PassphraseRule.BIP39
    ): String? = statelessWalletManager.computeFingerprintOnly(mnemonic, passphrase, derivationPath, rule)
    
    /**
     * Creates a stateless wallet from mnemonic and passphrase (memory-only).
     * Any loaded persisted wallet is unloaded first so exactly one wallet is ever active.
     * [rule] is [PassphraseRule.PRE_V4] only to reach a wallet made before v4.0.0 (#111).
     * Call it on the main thread, where the lock runs too: a lock from then on, while the keys are
     * derived on a background thread, leaves no wallet behind and returns null.
     */
    suspend fun createStatelessWallet(
        mnemonic: List<String>,
        passphrase: String = "",
        derivationPath: String,
        rule: PassphraseRule = PassphraseRule.BIP39
    ): WalletState? {
        unloadAllWalletKeys()
        // After the unload, which counts as a wipe itself
        val since = statelessWalletManager.wipeCount()
        return withContext(Dispatchers.IO) {
            statelessWalletManager.create(mnemonic, passphrase, derivationPath, rule, since)
        }
    }
    
    /** Wipes the stateless wallet from memory. */
    fun wipeStatelessWallet() = statelessWalletManager.wipe()
    
    /** Gets unified wallet info for the currently active wallet. */
    fun getActiveWalletInfo(metadata: WalletMetadata?): StatelessWalletManager.ActiveWalletInfo =
        statelessWalletManager.getActiveWalletInfo(metadata)

    // ==================== Bitcoin Operations ====================

    /** Whether the open wallet is set to testnet; false with none open. */
    fun isActiveWalletTestnet(): Boolean =
        statelessWalletManager.get()?.let { DerivationPaths.isTestnet(it.derivationPath) }
            ?: activeMetadata()?.isTestnet() ?: false

    /**
     * Signs [psbt] with the active wallet.
     *
     * @param trustWitnessUtxo The user's explicit "Sign Anyway" for a multi-input segwit v0 PSBT
     *   that omits its previous transactions. The first attempt must always pass `false`; the
     *   signer then refuses with [InputSigningRefusal.MissingPreviousTransaction] and withholds
     *   every signature until the user waives the check knowingly. Single-input transactions never
     *   need it. See `PsbtSigner` for the reasoning.
     * @param cosignerSeed For a multisig wallet with [getCosignersToScan], the seed the user just
     *   scanned for one of them. Nothing is signed unless it proves to be one; the failure is then
     *   [SigningError.SEED_NOT_A_COSIGNER] or `SEED_KEY_MISMATCH`.
     * @param messageSigning True only from Sign Message, which has checked the PSBT against the
     *   address and message it shows. Otherwise a PSBT shaped like a BIP-322 message-signing request
     *   is refused ([MessageSigningShape]), labeled as one or not. Outside Sign Message a single-sig
     *   wallet signs only with the keys of its own account ([WalletSigningService.signSingleSig]).
     */
    fun signPsbt(
        psbt: Psbt,
        trustWitnessUtxo: Boolean = false,
        cosignerSeed: CosignerSeed? = null,
        messageSigning: Boolean = false,
    ): SigningResult {
        if (!messageSigning && MessageSigningShape.matches(psbt)) {
            return SigningResult.Failure(SigningError.MESSAGE_SIGNING_REQUEST, MessageSigningShape.REFUSAL)
        }
        val metadata = activeMetadata()
        if (metadata == null && statelessWalletManager.get() == null) {
            return SigningResult.Failure(
                SigningError.NO_ACTIVE_WALLET,
                "No wallet is currently active. Please open a wallet first."
            )
        }
        if (metadata?.isMultisig == true) {
            // The authoritative run of the multisig gates; the review ran them already
            return multisigGateFailure(metadata, psbt) ?: signingService.signMultiSig(
                psbt,
                metadata,
                isDecoyMode,
                getSessionKeySeed = { keyId -> passphraseManager.getSessionKeySeed(keyId) },
                trustWitnessUtxo = trustWitnessUtxo,
                cosignerSeed = cosignerSeed,
            )
        }
        val account = getActiveAccount() ?: return SigningResult.Failure(
            SigningError.WALLET_NOT_LOADED,
            "Wallet is not loaded. Please open the wallet first."
        )
        return signingService.signSingleSig(psbt, account, trustWitnessUtxo, messageSigning)
    }

    /**
     * The multisig signing gates, a security boundary run before any signature is produced: the
     * wallet must be explicitly verified/registered, no output may deceptively claim to be its
     * change while pointing elsewhere, none may pay it at an address index no wallet tracks, and
     * none may pay a silent-payment address, which the app verifies only for single-sig wallets. No
     * input may spend a received silent payment, and none that names a key the wallet signs with
     * may spend from outside it, such as from another wallet of the same seed, or be signed with a
     * key whose path is on another network than the one the wallet is shown on.
     * Null when [metadata] may sign [psbt], and for any wallet that isn't multisig.
     */
    private fun multisigGateFailure(metadata: WalletMetadata, psbt: Psbt): SigningResult.Failure? {
        if (!metadata.isMultisig) return null
        if (!isMultisigRegistered(metadata)) {
            return SigningResult.Failure(
                SigningError.WALLET_NOT_VERIFIED,
                "This multisig wallet isn't verified yet. Register it from Wallet Details before signing."
            )
        }
        val config = metadata.multisigConfig ?: return null
        return when (val validation = multisigChangeValidator.validate(psbt, config)) {
            MultisigChangeValidator.Result.Valid -> null
            is MultisigChangeValidator.Result.OtherNetwork -> SigningResult.Failure(
                SigningError.OTHER_NETWORK,
                "This transaction is for ${NetworkUtils.name(validation.isTestnet)}, but this multisig wallet " +
                    "is set up on ${NetworkUtils.name(!validation.isTestnet)}. Signing refused."
            )
            is MultisigChangeValidator.Result.SilentPaymentOutput -> SigningResult.Failure(
                SigningError.SILENT_PAYMENT_REJECTED,
                "Output #${validation.outputIndex} pays a silent-payment address. This app doesn't " +
                    "verify silent-payment outputs for multisig wallets. Signing refused."
            )
            is MultisigChangeValidator.Result.Mismatch -> SigningResult.Failure(
                SigningError.CHANGE_OUTPUT_MISMATCH,
                "Output #${validation.outputIndex} claims to be your change but does not match this " +
                    "wallet's registered descriptor. Signing refused."
            )
            // Worded like the review's UNTRACKED note on the same output, which it appears beside
            is MultisigChangeValidator.Result.UntrackedIndex -> SigningResult.Failure(
                SigningError.OUTPUT_AT_UNTRACKED_INDEX,
                "Output #${validation.outputIndex} pays this wallet, but at an address index the app " +
                    "does not track, so your wallets may never find these coins. Signing refused."
            )
            // As a single-sig wallet that is not a silent-payment wallet refuses it (WalletSigningService),
            // worded like the other gates, which name the transaction part they refuse
            is MultisigChangeValidator.Result.SilentPaymentTweak -> SigningResult.Failure(
                SigningError.SILENT_PAYMENT_REJECTED,
                "Input #${validation.inputIndex} spends a received silent payment, which only a " +
                    "silent-payment wallet signs. Signing refused."
            )
            is MultisigChangeValidator.Result.ForeignInput -> SigningResult.Failure(
                SigningError.INPUT_NOT_IN_WALLET,
                "Input #${validation.inputIndex} claims one of your keys but doesn't spend from this " +
                    "multisig wallet. Signing refused."
            )
            is MultisigChangeValidator.Result.NetworkMismatch -> SigningResult.Failure(
                SigningError.INVALID_MULTISIG_CONFIG,
                "This wallet is shown as ${NetworkUtils.name(validation.walletIsTestnet)}, but " +
                    "input #${validation.inputIndex} would be signed with your key at ${validation.keyPath}, " +
                    "a ${NetworkUtils.name(!validation.walletIsTestnet)} path. Signing refused. " +
                    "Check the setup's keys and paths with your coordinator."
            )
            is MultisigChangeValidator.Result.GlobalXpubMismatch -> SigningResult.Failure(
                SigningError.GLOBAL_XPUB_MISMATCH,
                "This PSBT lists a key for cosigner ${validation.fingerprint.uppercase()} that is not the " +
                    "one this wallet registered for it. It was made for another setup or altered. Signing refused."
            )
        }
    }

    /**
     * Why the open wallet can't sign [psbt], for the review to show before Sign is pressed;
     * null when nothing blocks it. These are the gates [signPsbt] applies again, run early so a
     * refused transaction never asks for a cosigner seed held off the phone.
     */
    fun signingBlockedReason(psbt: Psbt): String? =
        if (MessageSigningShape.matches(psbt)) MessageSigningShape.REFUSAL
        else activeMetadata()?.let { multisigGateFailure(it, psbt) }?.message

    /**
     * Whether [psbt] is for the network the open wallet isn't on, for the screen to say so in
     * place of a review that would show it on the wrong one. Null when it isn't, or can't be told,
     * as when a lock wipes the keys meanwhile. Signing checks again.
     *
     * @param messageSigning For Sign Message, which signs with the key a request names at any
     *   account and address type, and never in a multisig wallet
     */
    fun psbtNetworkMismatch(psbt: Psbt, messageSigning: Boolean = false): PsbtNetworkMismatch? {
        val others = wallets.value.filter { it.id != activeWalletId && !(messageSigning && it.isMultisig) }
        val metadata = activeMetadata()
        if (metadata?.isMultisig == true) {
            return metadata.multisigConfig?.let { psbtNetworkMatcher.forMultisig(psbt, it, others) }
        }
        val account = runCatching { getActiveAccount() }.getOrNull() ?: return null
        val mismatch = psbtNetworkMatcher.forSingleKey(psbt, account, saved = metadata != null, others)
        return if (messageSigning) mismatch?.copy(elsewhere = null) else mismatch
    }

    /**
     * Switches the open wallet to the other network, keeping its address type and account, as the
     * Address Type & Network screen does. False when it has no such setting or the change failed.
     */
    suspend fun switchActiveWalletNetwork(testnet: Boolean): Boolean {
        val walletId = activeWalletId ?: return false
        val metadata = wallets.value.firstOrNull { it.id == walletId } ?: return false
        return changeDerivation(walletId, AddressFormat.fromPath(metadata.getActiveDerivationPath()), testnet)
    }

    fun getPsbtDetails(psbt: Psbt): PsbtDetails? =
        PsbtAnalyzer.getPsbtDetails(psbt, isActiveWalletTestnet(), getActiveAccount())

    /** Whether the signed PSBT [signedPsbt] (base64) makes a complete transaction, for a multisig wallet too. */
    fun canFinalize(signedPsbt: String): Boolean = PsbtUtils.parsePsbt(signedPsbt)?.let(PsbtAnalyzer::canFinalize) ?: false

    /** The raw transaction the signed PSBT [signedPsbt] (base64) makes, in hex; null when it makes none. */
    fun finalizePsbt(signedPsbt: String): String? = PsbtUtils.parsePsbt(signedPsbt)?.let(PsbtFinalizer::finalizePsbt)?.fold(
        { why -> null.also { AppLog.e(TAG) { "Finalization failed: $why" } } },
        { tx -> Hex.encode(Transaction.write(tx)) },
    )

    /** [count] addresses from index [offset]; null for a wallet with no address chain. */
    fun generateAddresses(count: Int, offset: Int = 0, isChange: Boolean = false): List<BitcoinAddress>? {
        val source = activeAddressSource() ?: return null
        return (offset until offset + count).mapNotNull { index ->
            when (source) {
                is AddressSource.SingleKey -> with(source.account) {
                    addressService.generateAddress(publicKey, index, isChange, scriptType, isTestnet)
                }
                is AddressSource.Multisig -> with(source.config) {
                    (multisigAddressService.generateMultisigAddress(this, index, isChange, isTestnet()) as? Result.Success)?.value
                }
            }
        }
    }

    /** Whether [address] is a valid address on the open wallet's network, whoever it belongs to. */
    fun isAddressOnWalletNetwork(address: String): Boolean =
        OutputScripts.scriptOf(address, BitcoinUtils.getChainHash(isActiveWalletTestnet())) != null

    /** How many receive addresses, and as many change addresses, [checkAddressBelongsToWallet] searches. */
    fun addressSearchRange(): Int =
        if (isActiveMultisig()) WalletConstants.MULTISIG_ADDRESS_GAP else WalletConstants.SINGLE_SIG_ADDRESS_GAP

    /** Where [address] sits in the open wallet, if it does; null for a wallet with no address chain to look through. */
    fun checkAddressBelongsToWallet(address: String): AddressCheckResult? = when (val source = activeAddressSource()) {
        is AddressSource.SingleKey -> with(source.account) {
            addressService.checkAddressBelongsToWallet(address, publicKey, scriptType, isTestnet)
        }
        is AddressSource.Multisig ->
            multisigAddressService.checkAddressBelongsToMultisig(address, source.config, source.config.isTestnet())
        null -> null
    }

    /**
     * Decides which outputs of [psbt] pay the active wallet; see [PsbtOutputClassifier].
     * [outputAddresses] are the addresses shown for each output, in output order.
     */
    fun classifyPsbtOutputs(psbt: Psbt, outputAddresses: List<String>): List<PsbtOutputOwnership> =
        PsbtOutputClassifier.classify(
            outputAddresses,
            PsbtOutputClassifier.silentPaymentOutputs(psbt),
            outputOwnershipCheck(psbt),
            ::findWalletAddresses,
        )

    /**
     * vaultovich's `Psbt.verifyOutput` bound to the active wallet's account. Null when there is no
     * account to verify against.
     */
    private fun outputOwnershipCheck(psbt: Psbt): ((Int) -> OutputOwnership)? = when (val source = activeAddressSource()) {
        is AddressSource.SingleKey -> with(source.account) {
            runCatching { SingleSigAccount(fingerprint, path, publicKey, scriptType) }.getOrNull()
                ?.let { account -> { index -> psbt.verifyOutput(index, account) } }
        }
        is AddressSource.Multisig -> multisigAddressService.toMultisigAccount(source.config)
            ?.let { account -> { index -> psbt.verifyOutput(index, account) } }
        null -> null
    }

    // ==================== Scanned Keys and Transactions ====================

    /**
     * The open wallet as the scan router sees it (the router's `ScanContext.activeWallet`), or null
     * when none is open. Its fingerprints and silent payment keys are the loaded ones, not the
     * stored ones: a session passphrase gives the wallet, or a multisig's local key, another seed,
     * and a PSBT made for the passphrase wallet names that seed's fingerprint.
     */
    suspend fun getActiveScanWallet(): ScanWallet? = withContext(Dispatchers.Default) {
        val profile = getActiveWalletProfile() ?: return@withContext null
        // A stateless wallet has no stored record; a stored one's fills in whatever isn't loaded
        val stored = activeMetadata()?.let { ScanWallet.of(it) }
        val loadedFingerprints = when (profile.kind) {
            // Saved keys as loaded, and the cosigners whose seed is scanned to sign
            WalletKind.MULTISIG -> stored?.id
                ?.let { id ->
                    getCalculatedKeyFingerprints(id).map { it.calculatedFingerprint } +
                        getCosignersToScan().map { it.fingerprint }
                }
                .orEmpty()
            else -> listOfNotNull(getActiveWalletState()?.fingerprint)
        }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val silentPaymentKeys = if (profile.kind == WalletKind.SILENT_PAYMENT) getActiveSilentPaymentKeys() else null
        ScanWallet(
            id = stored?.id,
            profile = profile,
            isTestnet = isActiveWalletTestnet(),
            fingerprints = loadedFingerprints.ifEmpty { stored?.fingerprints.orEmpty() },
            silentPaymentScanPubKey = silentPaymentKeys?.scanPublicKey?.toHex()
                ?: stored?.silentPaymentScanPubKey.orEmpty(),
            silentPaymentSpendPubKey = silentPaymentKeys?.spendPublicKey?.toHex()
                ?: stored?.silentPaymentSpendPubKey.orEmpty()
        )
    }

    /**
     * Checks scanned extended public keys against the open wallet's seed; see [ExtendedKeyChecker].
     * Null unless a single-sig wallet is open with its master key, the only kind the scan router
     * sends keys to.
     */
    fun checkExtendedKeys(keys: List<ScannedExtendedKey>): List<KeyCheck>? {
        val wallet = activeAddressSource() as? AddressSource.SingleKey ?: return null
        return runCatching { ExtendedKeyChecker.check(keys, wallet.account) }.getOrNull()
    }

    /**
     * Decodes a scanned raw transaction on the open wallet's network, marking the outputs that pay
     * it; see [TransactionDecoder]. Finding them derives up to the gap limit, so call this off the
     * main thread. For a scan from Home, with no wallet open, call [TransactionDecoder.decode] with
     * the network the user picks instead.
     */
    fun getTransactionDetails(hex: String): TransactionDetails? =
        TransactionDecoder.decode(hex, BitcoinUtils.getChainHash(isActiveWalletTestnet()), ::findWalletAddresses)

    /** Which of [addresses] the open wallet owns. A single-sig wallet scans its branches once for all of them. */
    private fun findWalletAddresses(addresses: Set<String>): Map<String, AddressCheckResult> =
        when (val source = activeAddressSource()) {
            is AddressSource.SingleKey -> with(source.account) {
                addressService.findAddresses(addresses, publicKey, scriptType, isTestnet)
            }
            is AddressSource.Multisig -> addresses.associateWith { address ->
                multisigAddressService.checkAddressBelongsToMultisig(address, source.config, source.config.isTestnet())
            }.filterValues { it.belongs }
            null -> emptyMap()
        }

    // ==================== Wallet Info ====================

    fun getActiveWalletName(): String = getActiveWalletState()?.name ?: activeMetadata()?.name ?: "No Wallet"

    /**
     * Builds a watch-only coordinator export for an arbitrary [accountNumber] under the active
     * wallet's purpose. No mnemonic, seed bytes, private descriptor, or extended private key is
     * passed into the export service. The active account reuses its cached public key, so
     * xpub-only stateless wallets can still export it; other accounts are derived from the
     * master key when one is loaded.
     */
    fun getCoordinatorExportForAccount(accountNumber: Int): CoordinatorExportResult {
        if (isActiveMultisig()) {
            return CoordinatorExportResult.Unsupported(CoordinatorExportError.MULTISIG_WALLET)
        }
        if (isActiveSilentPayment()) {
            return CoordinatorExportResult.Unsupported(CoordinatorExportError.SILENT_PAYMENT_WALLET)
        }
        val state = getActiveWalletState()
            ?: return CoordinatorExportResult.Error(CoordinatorExportError.WALLET_NOT_LOADED)
        return coordinatorExportManager.buildExport(state, accountNumber)
    }

    /**
     * Combined Coldcard Generic JSON for [accountNumber]: all four single-sig sections plus both
     * BIP48 multisig sections in one payload. Requires the master key (five of the six sections
     * are outside the wallet's own account path), so xpub-only wallets return null.
     */
    fun getCombinedCoordinatorExportForAccount(accountNumber: Int): String? {
        if (isActiveMultisig() || isActiveSilentPayment()) return null
        val key = getActiveAccount() ?: return null
        return coordinatorExportManager.buildCombinedExport(key.master, key.fingerprintHex, accountNumber, key.isTestnet)
    }

    /** Nunchuk BIP48 multisig signer record for [accountNumber]. Empty on error. */
    fun getNunchukBip48SignerRecordForAccount(
        accountNumber: Int,
        bip48ScriptType: DerivationPaths.Bip48ScriptType = DerivationPaths.Bip48ScriptType.P2WSH
    ): String {
        val key = getActiveAccount() ?: return ""
        return coordinatorExportManager.buildNunchukBip48SignerRecord(
            key.master, key.fingerprintHex, accountNumber, bip48ScriptType, key.isTestnet
        )
    }

    /**
     * Gets the extended public key (xpub/ypub/zpub) for a specific account number.
     * Delegates to KeyEncodingService with account derivation.
     *
     * @param baseDerivationPath Base derivation path for the wallet
     * @param accountNumber Account number to derive key for
     * @return Extended public key string, or empty string on error
     */
    fun getXpubForAccount(baseDerivationPath: String, accountNumber: Int): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getXpubForAccount(
            key.master, baseDerivationPath, accountNumber, DerivationPaths.getScriptType(baseDerivationPath), key.isTestnet
        )
    }

    /**
     * Gets the extended private key (xprv/yprv/zprv) for a specific account number.
     * WARNING: Contains private keys - handle with extreme care!
     * Delegates to KeyEncodingService with account derivation.
     *
     * @param baseDerivationPath Base derivation path for the wallet
     * @param accountNumber Account number to derive key for
     * @return Extended private key string, or empty string on error
     */
    fun getXprivForAccount(baseDerivationPath: String, accountNumber: Int): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getXprivForAccount(
            key.master, baseDerivationPath, accountNumber, DerivationPaths.getScriptType(baseDerivationPath), key.isTestnet
        )
    }

    // ==================== BIP48 Multisig Export ====================

    /**
     * Gets the BIP48 extended public key (Zpub/Vpub/Ypub/Upub) for multisig coordinator import.
     * Use this to add this wallet as a cosigner in Sparrow, Specter, or other coordinators.
     *
     * @param accountNumber Account number to derive key for
     * @param bip48ScriptType Script type: P2WSH (native) or P2SH_P2WSH (wrapped)
     * @return BIP48 xpub string (Zpub/Vpub for P2WSH, Ypub/Upub for P2SH-P2WSH), or empty on error
     */
    fun getBip48XpubForAccount(
        accountNumber: Int,
        bip48ScriptType: DerivationPaths.Bip48ScriptType = DerivationPaths.Bip48ScriptType.P2WSH
    ): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getBip48XpubForAccount(key.master, accountNumber, bip48ScriptType, key.isTestnet)
    }

    /**
     * Gets the BIP48 extended private key (Zprv/Vprv/Yprv/Uprv) for multisig wallet with signing.
     * WARNING: Contains private keys - handle with extreme care!
     *
     * @param accountNumber Account number to derive key for
     * @param bip48ScriptType Script type: P2WSH (native) or P2SH_P2WSH (wrapped)
     * @return BIP48 xprv string, or empty on error
     */
    fun getBip48XprivForAccount(
        accountNumber: Int,
        bip48ScriptType: DerivationPaths.Bip48ScriptType = DerivationPaths.Bip48ScriptType.P2WSH
    ): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getBip48XprivForAccount(key.master, accountNumber, bip48ScriptType, key.isTestnet)
    }

    fun getBip48KeyExpressionForAccount(
        accountNumber: Int,
        bip48ScriptType: DerivationPaths.Bip48ScriptType = DerivationPaths.Bip48ScriptType.P2WSH
    ): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getBip48KeyExpressionForAccount(
            key.fingerprintHex, key.master, accountNumber, bip48ScriptType, key.isTestnet
        )
    }

    /**
     * Gets the BIP48 key expression (private/spending), `[fp/48h/...]xprv`, for watch+sign setups.
     * WARNING: Contains private keys - handle with extreme care!
     *
     * @param accountNumber Account number to derive descriptor for
     * @param bip48ScriptType Script type: P2WSH (native) or P2SH_P2WSH (wrapped)
     * @return Private key expression, or empty on error
     */
    fun getBip48PrivateKeyExpressionForAccount(
        accountNumber: Int,
        bip48ScriptType: DerivationPaths.Bip48ScriptType = DerivationPaths.Bip48ScriptType.P2WSH
    ): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getBip48PrivateKeyExpressionForAccount(
            key.fingerprintHex, key.master, accountNumber, bip48ScriptType, key.isTestnet
        )
    }

    /**
     * Gets the unified output descriptor (public/watch-only) for a specific account number.
     * Uses multipath syntax compatible with Sparrow, Bitcoin Core, etc.
     * Delegates to KeyEncodingService with account derivation.
     *
     * @param baseDerivationPath Base derivation path for the wallet
     * @param accountNumber Account number to derive descriptor for
     * @return Descriptor string with checksum, or empty string on error
     */
    fun getUnifiedDescriptorForAccount(baseDerivationPath: String, accountNumber: Int): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getUnifiedDescriptorForAccount(
            key.fingerprintHex, key.master, baseDerivationPath, accountNumber,
            DerivationPaths.getScriptType(baseDerivationPath), key.isTestnet
        )
    }

    /**
     * Gets the private (spending) descriptor for a specific account number.
     * WARNING: Contains private keys - handle with extreme care!
     * Delegates to KeyEncodingService with account derivation.
     *
     * @param baseDerivationPath Base derivation path for the wallet
     * @param accountNumber Account number to derive descriptor for
     * @return Private descriptor string with checksum, or empty string on error
     */
    fun getPrivateDescriptorForAccount(baseDerivationPath: String, accountNumber: Int): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getPrivateDescriptorForAccount(
            key.fingerprintHex, key.master, baseDerivationPath, accountNumber,
            DerivationPaths.getScriptType(baseDerivationPath), key.isTestnet
        )
    }

    /**
     * Gets the BIP32 root key (master private key at depth 0).
     * WARNING: This is the root of all derived keys - handle with extreme care!
     * Delegates to KeyEncodingService.
     *
     * @return Master private key as xprv (mainnet) or tprv (testnet), or empty string on error
     */
    fun getBIP32RootKey(): String {
        val key = getActiveAccount() ?: return ""
        return keyEncodingService.getBIP32RootKey(key.master, key.isTestnet)
    }

    fun getMasterFingerprint(): String? = getActiveWalletState()?.fingerprint ?: activeMetadata()?.masterFingerprint

    fun getActiveWalletId(): String? = activeWalletId

    fun getActiveDerivationPath(): String? = getActiveWalletState()?.derivationPath ?: activeMetadata()?.derivationPath

    /**
     * What the active wallet is and which features it offers, or null when no wallet is open.
     * A stateless wallet has no metadata, so its path says.
     */
    fun getActiveWalletProfile(): WalletProfile? =
        statelessWalletManager.get()?.let { WalletProfile.stateless(it.derivationPath) }
            ?: activeMetadata()?.let { WalletProfile.of(it) }

    /** True if the active wallet is a silent-payment wallet, stored or stateless. */
    fun isActiveSilentPayment(): Boolean = getActiveWalletProfile()?.kind == WalletKind.SILENT_PAYMENT

    /** True if the active wallet is a multisig wallet. */
    fun isActiveMultisig(): Boolean = getActiveWalletProfile()?.kind == WalletKind.MULTISIG

    /**
     * The cosigners of the open multisig wallet whose seed the user scans to sign
     * ([MultisigConfig.externalCosigners]); empty for any other wallet, or none open.
     */
    fun getCosignersToScan(): List<CosignerInfo> =
        activeMetadata()?.takeIf { it.isMultisig }?.multisigConfig?.externalCosigners.orEmpty()

    /** Whether the open multisig wallet has saved keys, which sign without scanning anything. */
    fun activeMultisigHasSavedKeys(): Boolean = activeMetadata()?.let { it.isMultisig && it.keyIds.isNotEmpty() } ?: false

    /** True if the BIP-352 scan-key export can be offered for the active wallet (single-sig with seed). */
    fun canExportSilentPaymentForActiveWallet(): Boolean =
        silentPaymentManager.canExportSilentPayment(getActiveWalletState(), activeMetadata())

    /** The active wallet's BIP-352 keypair (scan + spend), derived on demand from the master key. */
    fun getActiveSilentPaymentKeys(): SilentPaymentKeys? {
        val account = getActiveAccount() ?: return null
        return runCatching { silentPaymentManager.deriveKeys(account.master, account.number, account.isTestnet) }.getOrNull()
    }

    /** The active wallet's `sp1q…`/`tsp1q…` address (uses stored pubkeys when available). */
    fun getActiveSilentPaymentAddress(): String? = silentPaymentManager.resolveAddress(
        activeMetadata(), getActiveWalletState()?.getMasterPrivateKey(), getActiveAccountNumber(), isActiveWalletTestnet()
    )

    /** The wallet's `spscan…`/`tspscan…` scan-key export string for [account] (or null if no master key). */
    fun getActiveSilentPaymentScanKeyExport(account: Int): String? {
        val active = getActiveAccount() ?: return null
        return runCatching { silentPaymentManager.scanKeyExport(active.master, account, active.isTestnet) }.getOrNull()
    }

    /** The wallet's BIP-352 `sp([fp/352h/coin_h/account_h]spscan…)#checksum` descriptor for [account]. */
    fun getActiveSilentPaymentDescriptor(account: Int): String? {
        val active = getActiveAccount() ?: return null
        return runCatching {
            silentPaymentManager.descriptor(active.fingerprintHex, active.master, account, active.isTestnet)
        }.getOrNull()
    }

    fun getActiveMnemonic(): List<String>? {
        return try {
            val state = getActiveWalletState() ?: return null
            val mnemonic = state.getMnemonic() ?: return null
            mnemonic.asString().split(" ")
        } catch (_: Exception) {
            AppLog.e(TAG) { "Failed to retrieve mnemonic" }
            null
        }
    }

    /**
     * Gets the public and private key for a specific address.
     * @param index Address index
     * @param isChange Whether this is a change address
     * @return AddressKeyPair with public key (hex) and private key (WIF), or null on error
     */
    fun getAddressKeys(index: Int, isChange: Boolean): AddressService.AddressKeyPair? =
        getActiveAccount()?.let { addressService.getAddressKeys(it.key, index, isChange, it.isTestnet) }

    // ==================== Session Seed Management (delegated to PassphraseManager) ====================

    /**
     * Checks if a single-sig wallet needs passphrase re-entry: there is no session seed, and
     * either hasPassphrase=true or the stored seed lacks the passphrase.
     */
    override fun needsPassphraseInput(walletId: String): Boolean =
        passphraseManager.needsPassphraseInput(walletId, isDecoyMode)

    /**
     * Sets the session seed for a wallet by computing it from the entered passphrase.
     * Used when user re-enters passphrase after app restart, or adds one via the Passphrase
     * shortcut. A wallet already in memory still holds keys from its previous seed, so it is
     * unloaded and the next [openWallet] derives from the new one.
     */
    override suspend fun setSessionPassphrase(walletId: String, passphrase: String) {
        passphraseManager.setWalletPassphrase(walletId, passphrase, isDecoyMode)
        unloadWallet(walletId)
    }

    /**
     * Calculates master fingerprint from mnemonic and passphrase.
     * Used for real-time fingerprint preview in passphrase dialogs.
     */
    fun calculateFingerprint(mnemonic: List<String>, passphrase: String): String? =
        passphraseManager.calculateFingerprint(mnemonic, passphrase)

    /**
     * The fingerprint [mnemonic] + [passphrase] gives a key expected to have one of [expected]:
     * under the BIP-39 rule, or under the pre-4.0 one when only that gives one of them.
     */
    override fun passphraseFingerprint(
        mnemonic: List<String>,
        passphrase: String,
        expected: Collection<String>
    ): PassphraseFingerprint? = passphraseManager.passphraseFingerprint(mnemonic, passphrase, expected)

    /**
     * The master fingerprint [mnemonic] + [passphrase] had in MetroVault before v4.0.0, which read
     * the passphrase as typed (#111); null when that is the BIP-39 one too, or on error.
     */
    fun preV4Fingerprint(mnemonic: List<String>, passphrase: String): String? {
        if (!PassphraseSeeds.rulesDiffer(passphrase)) return null
        return try {
            PassphraseSeeds.fingerprint(mnemonic, passphrase, PassphraseRule.PRE_V4)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Whether the open wallet's keys came from a passphrase under the rule of MetroVault before
     * v4.0.0 (#111): the stateless wallet, the single-sig wallet's key, or any of a multisig's
     * saved keys, as entered this session. Its words and passphrase then restore a different
     * wallet in apps that follow BIP-39.
     */
    fun activeWalletUsesPreV4Passphrase(): Boolean {
        if (statelessWalletManager.get() != null) return statelessWalletManager.usesPreV4Rule()
        val walletId = activeWalletId ?: return false
        val metadata = wallets.value.find { it.id == walletId } ?: return false
        return metadata.keyIds.any { passphraseManager.usesPreV4Rule(it) }
    }

    /**
     * Gets the mnemonic for a wallet by ID (for passphrase re-entry dialog).
     */
    override suspend fun getMnemonicForWallet(walletId: String): List<String>? =
        passphraseManager.getMnemonicForWallet(walletId, isDecoyMode)

    // ==================== Multi-sig Passphrase Support (delegated to PassphraseManager) ====================

    /**
     * Gets the list of keys needing passphrase input for a multi-sig wallet.
     */
    override suspend fun getKeysNeedingPassphrase(walletId: String): List<PassphraseManager.KeyPassphraseInfo> =
        passphraseManager.getKeysNeedingPassphrase(walletId, isDecoyMode)

    /**
     * Sets the session seed for a WalletKey from entered passphrase.
     */
    override suspend fun setSessionKeyPassphrase(keyId: String, passphrase: String) =
        passphraseManager.setKeyPassphrase(keyId, passphrase, isDecoyMode)

    /** Drops the session seed of a WalletKey, as when the setup it was entered for is refused. */
    override fun clearSessionKeyPassphrase(keyId: String) = passphraseManager.clearKeyPassphrase(keyId)

    /**
     * Gets calculated fingerprints for all local keys in a multi-sig wallet.
     */
    suspend fun getCalculatedKeyFingerprints(walletId: String): List<PassphraseManager.CalculatedKeyFingerprint> =
        passphraseManager.getCalculatedKeyFingerprints(walletId, isDecoyMode)
}
