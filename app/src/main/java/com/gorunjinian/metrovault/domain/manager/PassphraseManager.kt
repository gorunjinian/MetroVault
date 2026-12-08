package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.core.crypto.SecureSeedCache
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.vaultovich.MnemonicCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Manages passphrase input and session seed caching.
 * Handles both single-sig wallet passphrases and multi-sig key passphrases.
 * 
 * Session seeds are cached by keyId (not walletId) because:
 * - The seed is fundamentally tied to a key (mnemonic + passphrase), not a wallet
 * - Multiple wallets can share the same key
 * - Multi-sig signing needs to access seeds by keyId
 * 
 * Security model:
 * - Passphrases are never stored on disk
 * - Session seeds are computed from mnemonic + passphrase
 * - Seeds are held in SecureSeedCache for the duration of the session
 * - All seeds are wiped when session ends or app backgrounds
 *
 * A key's stored seed is either its full seed (mnemonic + passphrase) or, when the passphrase must
 * not be kept on the device, its base seed (mnemonic alone). Its fingerprint is always the full
 * one, so [storedSeedMatches] tells the two apart. A key gets the full seed when a wallet that
 * saves its passphrase is created on it, keeps it while [storedSeedInUse], and is put back on the
 * base seed by [dropUnneededPassphrase] after. All wallets on a key must agree on which seed it
 * holds: a new wallet that doesn't is refused ([passphraseModeConflicts]), and so is any new
 * wallet on a key whose wallets already disagree ([storedPassphraseConflict]).
 */
class PassphraseManager(
    private val secureStorage: SecureStorage,
    private val bitcoinService: BitcoinService
) {
    companion object {
        private const val TAG = "PassphraseManager"

        /**
         * Whether any of [wallets] that use [keyId] opens or signs from its stored seed without
         * asking: a single-sig wallet that doesn't ask for its passphrase, or any multisig
         * wallet. While one does, a passphrase saved in that seed stays. A multisig would ask
         * for the passphrase once it is dropped, but the user may rely on the saved one and no
         * longer remember it.
         */
        internal fun storedSeedInUse(keyId: String, wallets: List<WalletMetadata>): Boolean =
            wallets.any { keyId in it.keyIds && (it.isMultisig || !it.hasPassphrase) }

        /**
         * The wallets among [wallets] on [keyId] that a new wallet on the same key would
         * contradict. A key holds one stored seed for all its wallets, so they must agree on
         * whether the passphrase is kept on the device:
         * - a new wallet that saves its passphrase, on a key holding only the base seed, would
         *   need the full seed stored. Wallets that ask for the passphrase rely on it not being
         *   stored, and so does a multisig, which asks for it when it signs.
         * - a new wallet that saves its passphrase, on a key holding the full seed, adds nothing
         *   to it, but it would keep the full seed stored for as long as it exists. A single-sig
         *   wallet on the key that asks for the passphrase relies on that not happening, whatever
         *   stored the seed (an older version, or a drop cut short).
         * - a new wallet that asks for its passphrase, on a key holding the full seed, would have
         *   it stored already, for the wallets that open or sign from it without asking.
         *
         * Empty when the new wallet agrees with what the key holds and no wallet on it relies on
         * the opposite, or when no wallet relies on it at all (a key an older version left on the
         * base seed for wallets that save the passphrase takes the full seed, as they expect).
         * A key whose wallets already disagree is [storedPassphraseConflict].
         */
        internal fun passphraseModeConflicts(
            keyId: String,
            wallets: List<WalletMetadata>,
            keyHoldsFullSeed: Boolean,
            savesPassphrase: Boolean
        ): List<WalletMetadata> {
            val onKey = wallets.filter { keyId in it.keyIds }
            return when {
                savesPassphrase && keyHoldsFullSeed -> onKey.filter { !it.isMultisig && it.hasPassphrase }
                savesPassphrase -> onKey.filter { it.isMultisig || it.hasPassphrase }
                keyHoldsFullSeed -> onKey.filter { it.isMultisig || !it.hasPassphrase }
                else -> emptyList()
            }
        }

        /**
         * [keyId]'s wallets when they already disagree: the key holds the full seed, which
         * [StoredPassphraseConflict.saving] read without asking, while
         * [StoredPassphraseConflict.asking] ask for the passphrase that seed contains. Older
         * versions let a wallet that saves its passphrase join a key a wallet asked it for, and
         * the WalletKeys migration merged such wallets the same way. Null otherwise.
         *
         * Nothing is changed automatically: the wallets that save the passphrase may be the only
         * place it is still known. The user is told once, after unlock
         * ([StoredPassphraseConflict.notice]), and no wallet may join the key until one side is
         * removed.
         */
        internal fun storedPassphraseConflict(
            keyId: String,
            wallets: List<WalletMetadata>,
            keyHoldsFullSeed: Boolean
        ): StoredPassphraseConflict? {
            if (!keyHoldsFullSeed) return null
            val onKey = wallets.filter { keyId in it.keyIds }
            val asking = onKey.filter { !it.isMultisig && it.hasPassphrase }
            val saving = onKey.filter { it.isMultisig || !it.hasPassphrase }
            return if (asking.isEmpty() || saving.isEmpty()) null else StoredPassphraseConflict(keyId, asking, saving)
        }

        /**
         * Every key of [wallets] that is a [storedPassphraseConflict], given whether a key holds
         * its full seed. [keyHoldsFullSeed] is asked only about keys that have both kinds of wallet.
         */
        internal fun storedPassphraseConflicts(
            wallets: List<WalletMetadata>,
            keyHoldsFullSeed: (String) -> Boolean
        ): List<StoredPassphraseConflict> =
            wallets.flatMap { it.keyIds }.distinct().mapNotNull { keyId ->
                storedPassphraseConflict(keyId, wallets, keyHoldsFullSeed = true)
                    ?.takeIf { keyHoldsFullSeed(keyId) }
            }

        /** Wallet names with their derivation paths, since wallets often keep the wizards' default names. */
        internal fun namesOf(wallets: List<WalletMetadata>): String =
            wallets.joinToString(", ") { "“${it.name}” (${it.derivationPath})" }
    }

    /**
     * A key whose stored full seed holds the passphrase of wallets that ask for it ([asking]),
     * because other wallets on it read that seed without asking ([saving]).
     */
    data class StoredPassphraseConflict(
        val keyId: String,
        val asking: List<WalletMetadata>,
        val saving: List<WalletMetadata>
    ) {
        /** What the user is told about this key, once (Home, after unlock). */
        fun notice(): String {
            val oneAsks = asking.size == 1
            val oneSaves = saving.size == 1
            return "${namesOf(asking)} ${if (oneAsks) "asks for its" else "ask for their"} passphrase, " +
                "but the passphrase is stored on this device: ${namesOf(saving)} " +
                "${if (oneSaves) "uses" else "use"} the same seed and passphrase without asking, and " +
                "wallets with the same seed and passphrase share one stored seed. Anyone who can " +
                "unlock the app can open ${if (oneSaves) "it" else "them"} without the passphrase.\n\n" +
                "To take the passphrase off the device, remove ${namesOf(saving)}. " +
                "${namesOf(asking)} ${if (oneAsks) "keeps" else "keep"} asking for it. A copy stored " +
                "before may remain in the device's memory: if that matters, move the funds to a new " +
                "passphrase.\n\nThis notice is shown once."
        }
    }

    /** Session seeds, keyed by keyId (works for both single-sig and multi-sig) */
    private val sessionSeeds = SecureSeedCache()

    /**
     * Whether [key]'s stored seed is the one behind [fingerprint]. False when it holds only the
     * base seed, which needs the passphrase entered before it opens that wallet.
     */
    fun storedSeedMatches(key: WalletKeys, fingerprint: String): Boolean =
        bitcoinService.calculateFingerprintFromSeed(key.bip39Seed).equals(fingerprint, ignoreCase = true)

    /**
     * Checks if a single-sig wallet needs passphrase re-entry: there is no session seed for its
     * key, and either the wallet asks for its passphrase (hasPassphrase=true) or its stored seed
     * lacks it. The second case covers a wallet that saves its passphrase but shares a key that
     * an older version left holding only the base seed.
     */
    fun needsPassphraseInput(walletId: String, isDecoyMode: Boolean): Boolean {
        val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode) ?: return false
        if (metadata.isMultisig) return false
        val keyId = metadata.keyIds.firstOrNull() ?: return false
        if (sessionSeeds.containsKey(keyId)) return false
        if (metadata.hasPassphrase) return true

        // Unreadable key: opening fails anyway, since loadWalletFull checks the same seed
        val walletKey = loadKeyOrNull(keyId, isDecoyMode) ?: return false
        return !storedSeedMatches(walletKey, metadata.masterFingerprint)
    }

    /**
     * Loads a key for a passphrase check, or null when it is missing or the session ended
     * meanwhile (SecureStorage then throws), so a check started from the UI never crashes it.
     */
    private fun loadKeyOrNull(keyId: String, isDecoyMode: Boolean): WalletKeys? = try {
        secureStorage.loadWalletKey(keyId, isDecoyMode)
    } catch (e: IllegalStateException) {
        AppLog.w(TAG) { "Cannot load key: ${e.message}" }
        null
    }

    /**
     * Sets the session seed for a wallet's key by computing it from the entered passphrase.
     * Used when user re-enters passphrase after app restart, or adds one via the Passphrase
     * shortcut. Always starts from the stored mnemonic, so any locally saved passphrase (baked
     * into the stored seed) is ignored while this session seed exists.
     *
     * @param walletId Wallet ID
     * @param passphrase User-entered passphrase
     */
    suspend fun setWalletPassphrase(walletId: String, passphrase: String, isDecoyMode: Boolean) =
        withContext(Dispatchers.IO) {
            val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode) ?: return@withContext
            val keyId = metadata.keyIds.firstOrNull() ?: return@withContext
            val walletKey = secureStorage.loadWalletKey(keyId, isDecoyMode) ?: return@withContext
            val mnemonic = walletKey.mnemonic.split(" ")

            val seedBytes = MnemonicCode.toSeed(mnemonic, passphrase)
            try {
                val seedHex = seedBytes.toHexString()
                sessionSeeds.store(keyId, seedHex)
                AppLog.d(TAG) { "Session seed activated" }
            } finally {
                seedBytes.fill(0)
            }
        }

    /**
     * Gets the session seed for a wallet's key (if passphrase was entered this session).
     */
    fun getSessionSeed(walletId: String, isDecoyMode: Boolean): String? {
        val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode) ?: return null
        val keyId = metadata.keyIds.firstOrNull() ?: return null
        return sessionSeeds.get(keyId)
    }

    /**
     * Puts [keyId] back on its base seed once no wallet reads the stored one ([storedSeedInUse]):
     * every wallet still using it asks for the passphrase, so a passphrase saved for a wallet
     * that has since gone must not stay on disk. Call after a wallet stops using the key.
     *
     * A no-op when no wallet uses the key (the caller deletes it) or it already holds the base
     * seed. Best effort: a failure is logged, never thrown, since the caller's change is done;
     * [dropUnneededPassphrases] at the next login finishes the job. Call it off the main thread.
     */
    fun dropUnneededPassphrase(keyId: String, isDecoyMode: Boolean) {
        try {
            dropIfUnneeded(keyId, secureStorage.loadAllWalletMetadata(isDecoyMode), isDecoyMode)
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to drop unneeded passphrase: ${e.message}" }
        }
    }

    /**
     * The keys of this vault whose wallets disagree about the passphrase
     * ([storedPassphraseConflict]), for the notice shown after unlock. Empty when there is none
     * or the check fails: it changes nothing, so a failure costs only the notice.
     */
    fun findStoredPassphraseConflicts(isDecoyMode: Boolean): List<StoredPassphraseConflict> = try {
        storedPassphraseConflicts(secureStorage.loadAllWalletMetadata(isDecoyMode)) { keyId ->
            loadKeyOrNull(keyId, isDecoyMode)?.let { storedSeedMatches(it, it.fingerprint) } == true
        }
    } catch (e: Exception) {
        AppLog.e(TAG, e) { "Failed to check stored passphrases: ${e.message}" }
        emptyList()
    }

    /**
     * Runs [dropUnneededPassphrase] over every key in use, for drops that were interrupted (the
     * app went to the background mid-delete) or that an older version never made. Called at
     * login; cheap when there is nothing to drop.
     */
    fun dropUnneededPassphrases(isDecoyMode: Boolean) {
        try {
            val wallets = secureStorage.loadAllWalletMetadata(isDecoyMode)
            for (keyId in wallets.flatMap { it.keyIds }.toSet()) {
                dropIfUnneeded(keyId, wallets, isDecoyMode)
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to drop unneeded passphrases: ${e.message}" }
        }
    }

    private fun dropIfUnneeded(keyId: String, wallets: List<WalletMetadata>, isDecoyMode: Boolean) {
        if (wallets.none { keyId in it.keyIds } || storedSeedInUse(keyId, wallets)) return
        val walletKey = secureStorage.loadWalletKey(keyId, isDecoyMode) ?: return
        // Only a stored full seed has a passphrase to drop. Checked first, as it is much cheaper
        // than deriving the base seed
        if (!storedSeedMatches(walletKey, walletKey.fingerprint)) return

        val baseSeed = MnemonicCode.toSeed(walletKey.mnemonic.split(" "), "")
        try {
            val baseSeedHex = baseSeed.toHexString()
            if (baseSeedHex.equals(walletKey.bip39Seed, ignoreCase = true)) return  // No passphrase
            if (secureStorage.saveWalletKey(walletKey.copy(bip39Seed = baseSeedHex), isDecoyMode)) {
                AppLog.d(TAG) { "Dropped a saved passphrase no wallet uses" }
            }
        } finally {
            baseSeed.fill(0)
        }
    }

    // ==================== Multi-sig Key Passphrase Support ====================

    /**
     * Data class representing a key that needs passphrase input.
     */
    data class KeyPassphraseInfo(
        val keyId: String,
        val label: String,
        val fingerprint: String,
        val mnemonic: List<String>
    )

    /**
     * Checks if a WalletKey needs passphrase input before a multisig wallet signs with it: there
     * is no session seed for it, and its stored seed is only the base seed.
     */
    private fun keyNeedsPassphraseInput(key: WalletKeys): Boolean =
        !sessionSeeds.containsKey(key.keyId) && !storedSeedMatches(key, key.fingerprint)

    /**
     * Gets keys needing passphrase input for a multi-sig wallet.
     * Returns empty list if no keys need passphrase.
     */
    suspend fun getKeysNeedingPassphrase(
        walletId: String,
        isDecoyMode: Boolean
    ): List<KeyPassphraseInfo> = withContext(Dispatchers.IO) {
        val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode)
            ?: return@withContext emptyList()

        if (!metadata.isMultisig) return@withContext emptyList()

        metadata.keyIds.mapNotNull { keyId ->
            val walletKey = loadKeyOrNull(keyId, isDecoyMode)
            if (walletKey == null || !keyNeedsPassphraseInput(walletKey)) return@mapNotNull null
            KeyPassphraseInfo(
                keyId = keyId,
                label = walletKey.label.ifEmpty { "Key ${walletKey.fingerprint.take(8)}" },
                fingerprint = walletKey.fingerprint,
                mnemonic = walletKey.mnemonic.split(" ")
            )
        }
    }

    /**
     * Sets the session seed for a WalletKey by computing it from the entered passphrase.
     * Used when user enters passphrase for a multi-sig key.
     */
    suspend fun setKeyPassphrase(keyId: String, passphrase: String, isDecoyMode: Boolean) =
        withContext(Dispatchers.IO) {
            val walletKey = secureStorage.loadWalletKey(keyId, isDecoyMode) ?: return@withContext
            val mnemonic = walletKey.mnemonic.split(" ")

            val seedBytes = MnemonicCode.toSeed(mnemonic, passphrase)
            try {
                val seedHex = seedBytes.toHexString()
                sessionSeeds.store(keyId, seedHex)
                AppLog.d(TAG) { "Session seed activated" }
            } finally {
                seedBytes.fill(0)
            }
        }

    /**
     * Gets the session seed for a WalletKey (if passphrase was entered this session).
     */
    fun getSessionKeySeed(keyId: String): String? = sessionSeeds.get(keyId)

    /**
     * Data class representing a calculated fingerprint for a multi-sig local key.
     */
    data class CalculatedKeyFingerprint(
        val keyId: String,
        val originalFingerprint: String,
        val calculatedFingerprint: String,
        val isMismatch: Boolean
    )

    /**
     * Gets calculated fingerprints for all local keys in a multi-sig wallet.
     * If a session key seed exists (passphrase was entered), calculates fingerprint from that.
     * Otherwise, uses the stored fingerprint.
     */
    suspend fun getCalculatedKeyFingerprints(
        walletId: String,
        isDecoyMode: Boolean
    ): List<CalculatedKeyFingerprint> = withContext(Dispatchers.IO) {
        val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode) 
            ?: return@withContext emptyList()

        if (!metadata.isMultisig) return@withContext emptyList()

        metadata.keyIds.mapNotNull { keyId ->
            val walletKey = secureStorage.loadWalletKey(keyId, isDecoyMode) ?: return@mapNotNull null
            val originalFingerprint = walletKey.fingerprint.lowercase()

            val sessionSeed = sessionSeeds.get(keyId)

            val calculatedFingerprint = if (sessionSeed != null) {
                bitcoinService.calculateFingerprintFromSeed(sessionSeed)?.lowercase() 
                    ?: originalFingerprint
            } else {
                originalFingerprint
            }

            CalculatedKeyFingerprint(
                keyId = keyId,
                originalFingerprint = originalFingerprint,
                calculatedFingerprint = calculatedFingerprint,
                isMismatch = calculatedFingerprint != originalFingerprint
            )
        }
    }

    /**
     * Calculates master fingerprint from mnemonic and passphrase.
     * Used for real-time fingerprint preview in passphrase dialogs.
     */
    fun calculateFingerprint(mnemonic: List<String>, passphrase: String): String? {
        return bitcoinService.calculateFingerprint(mnemonic, passphrase)
    }

    /**
     * Gets the mnemonic for a wallet by ID (for passphrase re-entry dialog).
     */
    suspend fun getMnemonicForWallet(walletId: String, isDecoyMode: Boolean): List<String>? = 
        withContext(Dispatchers.IO) {
            try {
                val metadata = secureStorage.loadWalletMetadata(walletId, isDecoyMode) 
                    ?: return@withContext null
                val keyId = metadata.keyIds.firstOrNull() ?: return@withContext null
                val walletKey = secureStorage.loadWalletKey(keyId, isDecoyMode) 
                    ?: return@withContext null
                walletKey.mnemonic.split(" ")
            } catch (e: Exception) {
                AppLog.e(TAG) { "Failed to get mnemonic for wallet: ${e.message}" }
                null
            }
        }

    /**
     * Clears all session seeds. Call when session ends.
     */
    fun clearAll() {
        val count = sessionSeeds.size
        sessionSeeds.clear()
        AppLog.d(TAG) { "Cleared $count session seed(s)" }
    }
}
