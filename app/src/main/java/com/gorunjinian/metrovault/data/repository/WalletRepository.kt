package com.gorunjinian.metrovault.data.repository

import com.gorunjinian.metrovault.core.crypto.SecureByteArray
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.data.model.WalletState
import com.gorunjinian.metrovault.domain.manager.PassphraseManager
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Repository for wallet persistence and state management.
 * Handles loading, creating, deleting, and managing wallet metadata and keys.
 *
 * Responsibilities:
 * - Load wallet metadata from secure storage
 * - Persist wallet metadata changes
 * - Manage wallet order
 * - Load wallet keys into memory
 * - Clean up wallet state on deletion
 * - Synchronize in-memory state with storage
 */
class WalletRepository(
    private val secureStorage: SecureStorage,
    private val bitcoinService: BitcoinService,
    private val passphraseManager: PassphraseManager,

    // References to Wallet.kt's shared state
    private val walletStates: ConcurrentHashMap<String, WalletState>,
    private val walletList: WalletListStore,
    // Lambda to get current isDecoyMode state (dynamic)
    private val getIsDecoyMode: () -> Boolean
) {
    companion object {
        private const val TAG = "WalletRepository"
    }

    // Increased each time every wallet is unloaded (return to Home, the lock), so a load that an
    // unload overtook doesn't put its keys back. The lock guards it together with the writes to
    // walletStates that depend on it.
    private val unloadLock = Any()
    private var unloads = 0L

    /** How many times every wallet has been unloaded. [keepLoaded] compares it. */
    internal fun unloadCount(): Long = synchronized(unloadLock) { unloads }

    /**
     * Loads wallet metadata list for display.
     * Fast operation (<10ms) - no decryption needed for metadata.
     */
    suspend fun loadWalletList(): Boolean = withContext(Dispatchers.IO) {
        try {
            val list = secureStorage.loadAllWalletMetadata(getIsDecoyMode())
            walletList.replaceAll(list)
            AppLog.d(TAG) { "Loaded ${list.size} wallets" }
            true
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to load wallet list: ${e.message}" }
            false
        }
    }

    /**
     * Loads a wallet fully into memory.
     * Handles both single-sig and multisig wallets.
     *
     * For single-sig:
     * - Loads WalletKey material
     * - Determines which BIP39 seed to use (from passphrase or stored)
     * - Creates wallet from seed
     * - Stores WalletState in memory
     *
     * For multisig:
     * - Only validates metadata exists
     * - Signing handled separately via WalletKeys
     *
     * If every wallet is unloaded meanwhile (the app locked, or the user went Home), the loaded
     * keys are wiped instead and the load fails.
     *
     * @param walletId Wallet to load
     * @return Pair of (success, loadedState or null)
     */
    suspend fun loadWalletFull(walletId: String): Pair<Boolean, WalletState?> =
        withContext(Dispatchers.IO) {
            try {
                // Before the key is read: a lock that came earlier has ended the session, and
                // loadWalletKey refuses without one; a lock from here on moves the count
                val since = unloadCount()
                val metadata = secureStorage.loadWalletMetadata(walletId, getIsDecoyMode())
                    ?: return@withContext Pair(false, null)

                // Special handling for multisig wallets - they don't have secrets
                if (metadata.isMultisig) {
                    AppLog.d(TAG) { "Multisig wallet activated" }
                    return@withContext Pair(true, null)
                }

                // Load key material from WalletKey (single-sig wallets have exactly one keyId)
                val keyId = metadata.keyIds.firstOrNull()
                if (keyId == null) {
                    AppLog.e(TAG) { "No keyId found for wallet" }
                    return@withContext Pair(false, null)
                }

                val walletKey = secureStorage.loadWalletKey(keyId, getIsDecoyMode())
                if (walletKey == null) {
                    AppLog.e(TAG) { "Failed to load WalletKey for wallet" }
                    return@withContext Pair(false, null)
                }

                // Determine which BIP39 seed to use
                // A session seed (mnemonic + passphrase entered this visit) wins whenever present:
                // it is the re-entered passphrase of a hasPassphrase wallet, or one added on top via
                // the Passphrase shortcut, which replaces any locally saved passphrase.
                // Otherwise, use the stored seed directly, but only if it is this wallet's own. A
                // key can hold just the base seed, and opening from that would show another
                // wallet's keys under this wallet's name; the passphrase has to be entered first.
                val sessionSeed = passphraseManager.getSessionSeed(walletId, getIsDecoyMode())
                if (sessionSeed == null && !passphraseManager.storedSeedMatches(walletKey, metadata.masterFingerprint)) {
                    AppLog.e(TAG) { "Stored seed lacks the wallet's passphrase; it must be entered first" }
                    return@withContext Pair(false, null)
                }
                val seedToUse = sessionSeed ?: walletKey.bip39Seed

                // Use active account's derivation path
                val derivationPath = metadata.getActiveDerivationPath()

                // Load wallet from pre-computed seed (fast - skips PBKDF2)
                val walletResult = bitcoinService.createWalletFromSeed(seedToUse, derivationPath)
                    ?: return@withContext Pair(false, null)

                // Create secure mnemonic storage for in-memory use
                val mnemonicBytes = walletKey.mnemonic.toByteArray()
                val secureMnemonic = SecureByteArray(mnemonicBytes.size)
                secureMnemonic.copyFrom(mnemonicBytes)
                mnemonicBytes.fill(0) // Wipe intermediate

                val walletState = WalletState(
                    name = metadata.name,
                    mnemonic = secureMnemonic,
                    derivationPath = derivationPath,
                    fingerprint = walletResult.fingerprint,
                    masterPrivateKey = walletResult.masterPrivateKey,
                    accountPrivateKey = walletResult.accountPrivateKey,
                    accountPublicKey = walletResult.accountPublicKey
                )

                if (!keepLoaded(walletId, walletState, since)) return@withContext Pair(false, null)
                AppLog.d(TAG) { "Wallet loaded" }
                Pair(true, walletState)
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Failed to load wallet: ${e.message}" }
                Pair(false, null)
            }
        }

    /**
     * Keeps [loaded] as [walletId]'s in-memory state, unless every wallet was unloaded after
     * [since] ([unloadCount]) was read: then its keys are wiped and false is returned.
     */
    internal fun keepLoaded(walletId: String, loaded: WalletState, since: Long): Boolean {
        val kept = synchronized(unloadLock) {
            if (unloads == since) walletStates[walletId] = loaded
            unloads == since
        }
        if (!kept) {
            loaded.wipe()
            AppLog.d(TAG) { "Wallets unloaded while one was loading - not kept" }
        }
        return kept
    }

    /** Wipes and forgets every loaded wallet, and stops the loads in progress. Returns how many. */
    private fun unloadAllStates(): Int {
        val unloaded = synchronized(unloadLock) {
            unloads++
            walletStates.values.toList().also { walletStates.clear() }
        }
        unloaded.forEach { it.wipe() }
        return unloaded.size
    }

    /**
     * Gets the current active wallet state.
     * Returns null if no wallet is active or wallet is multisig.
     */
    fun getActiveWalletState(activeWalletId: String?): WalletState? =
        activeWalletId?.let { walletStates[it] }

    /**
     * Runs a [change] to the open vault off the main thread. Which vault that is gets decided
     * once, before it starts: a lock in the middle resets the mode to main.
     */
    private suspend fun inThisVault(change: suspend (isDecoy: Boolean) -> Boolean): Boolean {
        val isDecoy = getIsDecoyMode()
        return withContext(Dispatchers.IO) { change(isDecoy) }
    }

    /**
     * Deletes a wallet and its associated keys from storage.
     * Unloads the wallet from memory first.
     * Cleans up keys that are no longer referenced by any wallet.
     */
    suspend fun deleteWallet(walletId: String): Boolean = inThisVault { isDecoy ->
        try {
            // Get metadata before deletion to check keyIds
            val keyIds = secureStorage.loadWalletMetadata(walletId, isDecoy)?.keyIds.orEmpty()

            // Delete the wallet, and the keys no other wallet references. If that didn't reach the
            // disk the wallet is still there, so it stays listed
            unloadWallet(walletId)
            if (!secureStorage.deleteWallet(walletId, isDecoy)) return@inThisVault false
            walletList.remove(walletId)

            // A key still in use drops a passphrase that was saved for the deleted wallet alone
            for (keyId in keyIds) passphraseManager.dropUnneededPassphrase(keyId, isDecoy)

            AppLog.d(TAG) { "Wallet deleted" }
            true
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to delete wallet: ${e.message}" }
            false
        }
    }

    /**
     * Deletes a saved key, along with every wallet that can't sign without it. A multisig wallet
     * that can ([signsWithout]) stays and just loses this key.
     */
    suspend fun deleteKey(key: WalletKeys): Boolean = inThisVault { isDecoy ->
        try {
            val [losingKey, deleted] = secureStorage.loadAllWalletMetadata(isDecoy)
                .filter { key.keyId in it.keyIds }
                .partition { it.signsWithout(key.keyId) }
            val updated = losingKey.map { it.without(key) }

            deleted.forEach { unloadWallet(it.id) }
            val done = secureStorage.deleteWalletKey(key.keyId, deleted.map { it.id }.toSet(), updated, isDecoy)
            if (done) {
                deleted.forEach { walletList.remove(it.id) }
                updated.forEach { walletList.replace(it) }
                AppLog.d(TAG) { "Key deleted with ${deleted.size} wallet(s)" }
            }
            done
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to delete key: ${e.message}" }
            false
        }
    }

    /**
     * Renames a wallet.
     * Updates both storage and in-memory state.
     */
    suspend fun renameWallet(walletId: String, newName: String): Boolean =
        inThisVault { isDecoy ->
            try {
                val metadata = walletList.find(walletId) ?: return@inThisVault false

                val updated = metadata.copy(name = newName)
                if (secureStorage.updateWalletMetadata(updated, isDecoy)) {
                    walletList.replace(updated)
                    walletStates[walletId]?.rename(newName)
                    AppLog.d(TAG) { "Wallet renamed" }
                    true
                } else false
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Failed to rename wallet: ${e.message}" }
                false
            }
        }

    /**
     * Swaps the order of two wallets in the list.
     * Does not persist - call saveWalletListOrder() to persist.
     */
    fun swapWallets(index1: Int, index2: Int) {
        if (walletList.swap(index1, index2)) {
            AppLog.d(TAG) { "Wallets swapped: index $index1 <-> $index2" }
        }
    }

    /**
     * Persists the current wallet order to storage.
     * Call after swapping wallets to save the new order.
     */
    suspend fun saveWalletListOrder(): Boolean = inThisVault { isDecoy ->
        try {
            val orderedIds = walletList.current.map { it.id }
            val success = secureStorage.saveWalletOrder(orderedIds, isDecoy)
            if (success) AppLog.d(TAG) { "Wallet order saved" }
            success
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to save wallet order: ${e.message}" }
            false
        }
    }

    /**
     * Unloads a single wallet from memory.
     * Wipes sensitive data (keys, mnemonic).
     * Clears active wallet if this was the active wallet.
     */
    fun unloadWallet(walletId: String) {
        walletStates[walletId]?.wipe()
        walletStates.remove(walletId)
        AppLog.d(TAG) { "Wallet unloaded" }
    }

    /**
     * Wipes all wallet keys from memory but keeps metadata list.
     * Use when navigating away from wallet screens (security).
     * Resets RAM to same state as fresh app launch.
     */
    fun unloadAllWalletKeys() {
        val count = unloadAllStates()
        passphraseManager.clearAll()  // Clear all passphrase-derived seeds
        AppLog.d(TAG) { "Wiped $count wallet key(s) + session seeds from memory" }
    }

    /**
     * Full session wipe - clears both keys AND metadata.
     * Use for lock/logout/emergency wipe.
     */
    fun unloadAllWallets() {
        val metadataCount = walletList.current.size
        val keyCount = unloadAllStates()
        walletList.clear()
        AppLog.d(TAG) { "Full session wipe: $keyCount keys + $metadataCount metadata cleared" }
    }

}

/**
 * Whether this wallet can still sign once [keyId] is deleted: a multisig with another local key,
 * or with a cosigner whose seed the user scans to sign (even one this key also holds).
 */
internal fun WalletMetadata.signsWithout(keyId: String): Boolean =
    isMultisig && (keyIds.any { it != keyId } || multisigConfig?.cosigners?.any { it.isExternal } == true)

/** This multisig wallet once [key] is deleted: the cosigner stays, but no longer signs here. */
private fun WalletMetadata.without(key: WalletKeys): WalletMetadata {
    val config = multisigConfig?.let { config ->
        config.copy(
            cosigners = config.cosigners.map {
                if (it.keyId == key.keyId) it.copy(isLocal = false, keyId = null) else it
            },
            localKeyFingerprints = config.localKeyFingerprints.filterNot { it.equals(key.fingerprint, ignoreCase = true) }
        )
    }
    // The wallet's fingerprint was this key's: take the next signer's
    val nextSigner = config?.cosigners?.let { cosigners ->
        cosigners.firstOrNull { it.isLocal } ?: cosigners.firstOrNull { it.isExternal }
    }
    return copy(
        keyIds = keyIds - key.keyId,
        multisigConfig = config,
        masterFingerprint = nextSigner?.fingerprint
            ?.takeIf { masterFingerprint.equals(key.fingerprint, ignoreCase = true) }
            ?: masterFingerprint
    )
}
