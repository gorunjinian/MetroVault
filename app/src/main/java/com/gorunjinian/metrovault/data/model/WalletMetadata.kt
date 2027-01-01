package com.gorunjinian.metrovault.data.model

/**
 * Wallet metadata - non-sensitive data for display.
 * Stored as plain JSON within AppStorage, which encrypts it.
 * 
 * FIELD DEFINITIONS:
 * - hasPassphrase: Controls wallet unlock behavior
 *   - false: Opens directly using stored BIP39 seed (no passphrase entry needed)
 *   - true: Passphrase entry required on open (stored seed is base seed without passphrase)
 * 
 * MIGRATION (from v1.x format):
 * Old format had two fields:
 *   - hasPassphrase: true if wallet was created with a passphrase
 *   - savePassphraseLocally: true if passphrase was saved to disk
 * 
 * New format has only:
 *   - hasPassphrase: true ONLY if passphrase needs to be entered on wallet open
 * 
 * Migration formula: new.hasPassphrase = old.hasPassphrase && !old.savePassphraseLocally
 * 
 * EXAMPLE MIGRATIONS:
 * | Old hasPassphrase | Old saveLocally | → New hasPassphrase | Behavior              |
 * |-------------------|-----------------|---------------------|-----------------------|
 * | false             | true            | false               | Opens directly        |
 * | true              | true            | false               | Opens directly        |
 * | true              | false           | true                | Prompts for passphrase|
 */
data class WalletMetadata(
    val id: String,
    val name: String,
    val derivationPath: String,
    val masterFingerprint: String,
    val hasPassphrase: Boolean,  // true = passphrase entry required on open
    val createdAt: Long,
    val accounts: List<Int> = listOf(0),      // Account numbers under this wallet
    val activeAccountNumber: Int = 0,          // Currently active account number
    val accountNames: Map<Int, String> = emptyMap(),  // Custom display names (empty = use default)
    val isMultisig: Boolean = false,           // true = this is a multisig wallet
    val multisigConfig: MultisigConfig? = null, // Multisig configuration (null for single-sig)
    val keyIds: List<String> = emptyList(),     // References to WalletKey entries (1 for single-sig, 0-N for multisig)
    // Multisig registration: the user must explicitly verify & register the descriptor before signing
    // is allowed. The flag is bound to a checksum of the descriptor that was verified — if the
    // descriptor ever changes, the binding breaks and the wallet is treated as unverified again.
    val multisigVerified: Boolean = false,
    val multisigVerifiedDescriptorChecksum: String = "",
    // BIP-352 silent payments. The flag mirrors isMultisig; the pubkey hexes are the
    // PUBLIC scan/spend keys, stored so the sp1q… address can be shown without unlocking the wallet.
    // The private scan/spend keys are never stored — they're derived from the seed at sign/export time.
    val isSilentPayment: Boolean = false,
    val silentPaymentScanPubKey: String = "",   // hex of B_scan (compressed)
    val silentPaymentSpendPubKey: String = "",   // hex of B_spend (compressed)
    // Display preference for the Addresses screen: the index each chain's list opens at, keyed by
    // "<account>/<chain>" (chain 0 = receive, 1 = change) via [addressStartKey]. An absent key
    // means "start from 0". Stored as the user's normalised input; the screen snaps it to a batch.
    val addressStartIndices: Map<String, Int> = emptyMap()
) {
    /** The configured start index for [accountNumber]'s receive or change list, 0 when unset. */
    fun getAddressStartIndex(accountNumber: Int, isChange: Boolean): Int =
        addressStartIndices[addressStartKey(accountNumber, isChange)] ?: 0

    /**
     * Get the display name for an account.
     * Returns custom name if set, otherwise default "Account N" format.
     */
    fun getAccountDisplayName(accountNumber: Int): String {
        return accountNames[accountNumber] ?: "Account $accountNumber"
    }
    /**
     * Get the derivation path for the active account.
     * If activeAccountNumber differs from the stored path's account, builds a new path.
     */
    fun getActiveDerivationPath(): String {
        val pathAccount = DerivationPaths.getAccountNumber(derivationPath)
        return if (pathAccount == activeAccountNumber) {
            derivationPath
        } else {
            DerivationPaths.withAccountNumber(derivationPath, activeAccountNumber)
        }
    }

    /**
     * Whether this wallet is on testnet. A multisig's [derivationPath] is only a label
     * ("multisig/2of3"), so its cosigners say; see [MultisigConfig.isTestnet].
     */
    fun isTestnet(): Boolean = multisigConfig?.isTestnet() ?: DerivationPaths.isTestnet(derivationPath)

    /**
     * Whether this multisig wallet is currently registered/verified for signing.
     *
     * The verified flag is bound to the descriptor that was verified: the caller passes the
     * checksum of the wallet's *current* descriptor, and registration only holds if it matches
     * the checksum stored at verification time. A changed descriptor therefore auto-resets to
     * unverified. Always false for single-sig wallets.
     *
     * @param currentChecksum checksum of the current `multisigConfig.rawDescriptor`
     */
    fun isMultisigRegistered(currentChecksum: String): Boolean =
        isMultisig &&
            multisigVerified &&
            multisigVerifiedDescriptorChecksum.isNotEmpty() &&
            multisigVerifiedDescriptorChecksum == currentChecksum

    fun toJson(): String {
        return org.json.JSONObject().apply {
            put("id", id)
            put("name", name)
            put("derivationPath", derivationPath)
            put("masterFingerprint", masterFingerprint)
            put("hasPassphrase", hasPassphrase)
            put("createdAt", createdAt)
            put("accounts", org.json.JSONArray(accounts))
            put("activeAccountNumber", activeAccountNumber)
            // Serialize accountNames map
            if (accountNames.isNotEmpty()) {
                put("accountNames", org.json.JSONObject().apply {
                    accountNames.forEach { (k, v) -> put(k.toString(), v) }
                })
            }
            // Serialize multisig fields
            put("isMultisig", isMultisig)
            if (multisigConfig != null) {
                put("multisigConfig", multisigConfig.toJson())
            }
            // Serialize keyIds
            if (keyIds.isNotEmpty()) {
                put("keyIds", org.json.JSONArray(keyIds))
            }
            // Serialize multisig registration state (only when actually verified)
            if (isMultisig && multisigVerified) {
                put("multisigVerified", true)
                put("multisigVerifiedDescriptorChecksum", multisigVerifiedDescriptorChecksum)
            }
            // Serialize silent-payment fields
            if (isSilentPayment) {
                put("isSilentPayment", true)
                put("silentPaymentScanPubKey", silentPaymentScanPubKey)
                put("silentPaymentSpendPubKey", silentPaymentSpendPubKey)
            }
            // Serialize address-list start indices (only when any chain is configured)
            if (addressStartIndices.isNotEmpty()) {
                put("addressStartIndices", org.json.JSONObject().apply {
                    addressStartIndices.forEach { (k, v) -> put(k, v) }
                })
            }
        }.toString()
    }

    companion object {
        /** Map key for [addressStartIndices]: `"<account>/<chain>"`, chain 0 = receive, 1 = change. */
        fun addressStartKey(accountNumber: Int, isChange: Boolean): String =
            "$accountNumber/${if (isChange) 1 else 0}"

        /**
         * Deserializes WalletMetadata from JSON with automatic migration.
         * 
         * FORMAT DETECTION:
         * - Old format: has "savePassphraseLocally" field
         * - New format: no "savePassphraseLocally" field, hasPassphrase has new meaning
         * 
         * MIGRATION LOGIC:
         * If old format detected:
         *   hasPassphrase = legacyHasPassphrase && !legacySaveLocally
         * If new format:
         *   hasPassphrase is used directly (already has correct meaning)
         */
        fun fromJson(json: String): WalletMetadata {
            val obj = org.json.JSONObject(json)
            
            // Detect format by checking for savePassphraseLocally field
            val hasPassphrase = if (obj.has("savePassphraseLocally")) {
                // OLD FORMAT: Apply migration logic
                val legacyHasPassphrase = obj.optBoolean("hasPassphrase", false)
                val legacySaveLocally = obj.optBoolean("savePassphraseLocally", true)
                legacyHasPassphrase && !legacySaveLocally
            } else {
                // NEW FORMAT: Use hasPassphrase directly
                obj.optBoolean("hasPassphrase", false)
            }
            
            // MIGRATION: Wallets without accounts array get [0] as default
            val accounts = if (obj.has("accounts")) {
                val arr = obj.getJSONArray("accounts")
                (0 until arr.length()).map { arr.getInt(it) }
            } else {
                listOf(0)
            }
            val activeAccountNumber = obj.optInt("activeAccountNumber", 0)
            
            // MIGRATION: Parse accountNames map, default to empty for existing wallets
            val accountNames = if (obj.has("accountNames")) {
                val namesObj = obj.getJSONObject("accountNames")
                namesObj.keys().asSequence().associate { key ->
                    key.toInt() to namesObj.getString(key)
                }
            } else {
                emptyMap()
            }
            
            // MIGRATION: Parse multisig fields, default to false/null for existing wallets
            val isMultisig = obj.optBoolean("isMultisig", false)
            val multisigConfig = if (obj.has("multisigConfig")) {
                MultisigConfig.fromJson(obj.getJSONObject("multisigConfig"))
            } else {
                null
            }
            
            // MIGRATION: Parse keyIds, default to empty for existing wallets (will be populated during migration)
            val keyIds = if (obj.has("keyIds")) {
                val arr = obj.getJSONArray("keyIds")
                (0 until arr.length()).map { arr.getString(it) }
            } else {
                emptyList()
            }

            // MIGRATION: Parse addressStartIndices map, default to empty for existing wallets
            val addressStartIndices = if (obj.has("addressStartIndices")) {
                val startObj = obj.getJSONObject("addressStartIndices")
                startObj.keys().asSequence().associateWith { key -> startObj.getInt(key) }
            } else {
                emptyMap()
            }

            return WalletMetadata(
                id = obj.getString("id"),
                name = obj.getString("name"),
                derivationPath = obj.getString("derivationPath"),
                masterFingerprint = obj.optString("masterFingerprint", "").lowercase(),  // Normalize to lowercase
                hasPassphrase = hasPassphrase,
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                accounts = accounts,
                activeAccountNumber = activeAccountNumber,
                accountNames = accountNames,
                isMultisig = isMultisig,
                multisigConfig = multisigConfig,
                keyIds = keyIds,
                // MIGRATION: existing multisig wallets have no registration fields → unverified
                multisigVerified = obj.optBoolean("multisigVerified", false),
                multisigVerifiedDescriptorChecksum = obj.optString("multisigVerifiedDescriptorChecksum", ""),
                isSilentPayment = obj.optBoolean("isSilentPayment", false),
                silentPaymentScanPubKey = obj.optString("silentPaymentScanPubKey", ""),
                silentPaymentSpendPubKey = obj.optString("silentPaymentSpendPubKey", ""),
                addressStartIndices = addressStartIndices
            )
        }
    }
}

