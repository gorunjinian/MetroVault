package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.data.model.WalletState
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule

/**
 * Manager for stateless (memory-only) wallets.
 * 
 * Stateless wallets exist only in RAM and are never persisted to storage.
 * They are created from a typed seed phrase or a SeedQR and wiped as soon as
 * the user is done with the wallet: returning Home, opening a persisted
 * wallet, locking, session expiry, or backgrounding the app all dispose it
 * (see Wallet.unloadAllWalletKeys / openWallet / emergencyWipe).
 * 
 * This manager encapsulates all stateless wallet state and operations,
 * keeping the main Wallet class focused on persistent wallet management.
 */
class StatelessWalletManager(
    private val bitcoinService: BitcoinService
) {
    companion object {
        private const val TAG = "StatelessWalletManager"
    }
    
    /**
     * Stateless wallet state - exists only in memory, never persisted.
     */
    @Volatile
    private var state: WalletState? = null

    /** The passphrase rule [state] was derived under. */
    @Volatile
    private var rule: PassphraseRule = PassphraseRule.BIP39

    // Increased by every wipe() (leaving the wallet, opening another one, the
    // lock), so a create() that a wipe overtook does not keep its result.
    // The lock guards it together with [state] and [rule].
    private val lock = Any()
    private var wipes = 0L

    /** How many times the wallet has been wiped. [create] compares it. */
    fun wipeCount(): Long = synchronized(lock) { wipes }
    
    /**
     * Computes the master fingerprint for a mnemonic without modifying any state.
     * Use this for fingerprint preview during import flows to avoid race conditions.
     * 
     * @param mnemonic List of BIP39 words (12 or 24)
     * @param passphrase Optional BIP39 passphrase
     * @param derivationPath Derivation path to use
     * @param rule How the passphrase is hashed; see [PassphraseRule]
     * @return Fingerprint string (lowercase) if successful, null on error
     */
    fun computeFingerprintOnly(
        mnemonic: List<String>,
        passphrase: String = "",
        derivationPath: String,
        rule: PassphraseRule = PassphraseRule.BIP39
    ): String? {
        return try {
            if (!bitcoinService.validateMnemonic(mnemonic)) {
                return null
            }
            val walletResult = bitcoinService.createWalletFromMnemonic(mnemonic, passphrase, derivationPath, rule)
            walletResult?.fingerprint?.lowercase()
        } catch (e: Exception) {
            AppLog.e(TAG) { "Error computing fingerprint: ${e.message}" }
            null
        }
    }
    
    /**
     * Creates a stateless wallet from mnemonic and passphrase.
     * The wallet exists only in memory and is never persisted to storage.
     * 
     * @param mnemonic List of BIP39 words (12 or 24)
     * @param passphrase Optional BIP39 passphrase
     * @param derivationPath Derivation path to use
     * @param rule How the passphrase is hashed: [PassphraseRule.PRE_V4] only to reach a wallet
     *   made before v4.0.0, whose funds the user then moves (#111)
     * @param since [wipeCount] read before the derivation. If the wallet is
     *   wiped after that (the app locked while the keys were derived), the new
     *   wallet is wiped too and null is returned. The default covers only the
     *   derivation; a caller on a background thread passes the count read on
     *   the main thread, when the user acted.
     * @return WalletState if successful, null on error
     */
    fun create(
        mnemonic: List<String>,
        passphrase: String = "",
        derivationPath: String,
        rule: PassphraseRule = PassphraseRule.BIP39,
        since: Long = wipeCount()
    ): WalletState? {
        // Drop any existing stateless wallet first; this is not a wipe that
        // should stop the creation
        clear(countAsWipe = false)
        
        return try {
            // Validate mnemonic
            if (!bitcoinService.validateMnemonic(mnemonic)) {
                AppLog.e(TAG) { "Invalid mnemonic for stateless wallet" }
                return null
            }
            
            // Create wallet in memory (no persistence)
            val walletResult = bitcoinService.createWalletFromMnemonic(mnemonic, passphrase, derivationPath, rule)
            if (walletResult == null) {
                AppLog.e(TAG) { "Failed to create stateless wallet from mnemonic" }
                return null
            }
            
            // Create WalletState with the derived keys
            val walletState = WalletState(
                name = "Stateless Wallet",
                mnemonic = null, // Don't store mnemonic in stateless wallet
                derivationPath = derivationPath,
                fingerprint = walletResult.fingerprint.lowercase(),
                masterPrivateKey = walletResult.masterPrivateKey,
                accountPrivateKey = walletResult.accountPrivateKey,
                accountPublicKey = walletResult.accountPublicKey
            )
            
            synchronized(lock) {
                if (wipes != since) {
                    walletState.wipe()
                    AppLog.d(TAG) { "Stateless wallet wiped while it was created - not kept" }
                    return null
                }
                state = walletState
                this.rule = rule
            }
            AppLog.d(TAG) { "Stateless wallet created" }
            walletState
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Error creating stateless wallet: ${e.message}" }
            null
        }
    }
    
    /**
     * Gets the current stateless wallet state, if one exists.
     */
    fun get(): WalletState? = state
    
    /**
     * Wipes the stateless wallet from memory.
     * Called whenever the user leaves the wallet (return to Home), a persisted wallet
     * becomes active, or the session locks.
     */
    fun wipe() = clear(countAsWipe = true)

    private fun clear(countAsWipe: Boolean) {
        val old = synchronized(lock) {
            if (countAsWipe) wipes++
            rule = PassphraseRule.BIP39
            state.also { state = null }
        }
        old?.let { walletState ->
            try {
                walletState.wipe()
                AppLog.d(TAG) { "Stateless wallet wiped from memory" }
            } catch (e: Exception) {
                AppLog.e(TAG) { "Error wiping stateless wallet: ${e.message}" }
            }
        }
    }

    /** Whether the stateless wallet, if any, came from the pre-4.0 passphrase rule. */
    fun usesPreV4Rule(): Boolean = state != null && rule == PassphraseRule.PRE_V4
    
    /**
     * Checks if a stateless wallet is currently active.
     */
    fun hasWallet(): Boolean = state != null
    
    /**
     * Unified wallet info for UI screens, handles both stateless and persistent wallets.
     * Eliminates repeated branching logic in screens like AccountKeysScreen and DescriptorsScreen.
     */
    data class ActiveWalletInfo(
        val isStateless: Boolean,
        val accountNumber: Int,
        val derivationPath: String,
        val accounts: List<Int>
    )
    
    /**
     * Gets unified wallet info for the currently active wallet.
     * Works for both stateless and persistent wallets.
     * 
     * @param metadata The metadata for persistent wallets (used when no stateless wallet is active)
     * @return ActiveWalletInfo with account and derivation info
     */
    fun getActiveWalletInfo(metadata: WalletMetadata?): ActiveWalletInfo {
        val statelessState = state
        return if (statelessState != null) {
            val accountNum = DerivationPaths.getAccountNumber(statelessState.derivationPath)
            ActiveWalletInfo(
                isStateless = true,
                accountNumber = accountNum,
                derivationPath = statelessState.derivationPath,
                accounts = listOf(accountNum)
            )
        } else {
            ActiveWalletInfo(
                isStateless = false,
                accountNumber = metadata?.activeAccountNumber ?: 0,
                derivationPath = metadata?.derivationPath ?: "",
                accounts = metadata?.accounts?.sorted() ?: listOf(0)
            )
        }
    }
}
