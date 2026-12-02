package com.gorunjinian.metrovault.data.model

import com.gorunjinian.metrovault.core.util.NetworkUtils
import org.json.JSONArray
import org.json.JSONObject

/**
 * Multisig wallet configuration.
 * Stores all information needed to generate addresses and sign transactions.
 *
 * @property m Required number of signatures (threshold)
 * @property n Total number of cosigners
 * @property cosigners All cosigner key information
 * @property localKeyFingerprints Fingerprints of keys we have locally
 * @property scriptType Type of multisig script (P2WSH, P2SH_P2WSH, P2SH)
 * @property rawDescriptor Original descriptor string for address generation
 */
data class MultisigConfig(
    val m: Int,
    val n: Int,
    val cosigners: List<CosignerInfo>,
    val localKeyFingerprints: List<String>,
    val scriptType: MultisigScriptType,
    val rawDescriptor: String
) {

    /**
     * Whether the script sorts the cosigner keys (`sortedmulti`, BIP-67) or keeps them in
     * descriptor order (`multi`), which yields a different script and so different addresses.
     *
     * Read from [rawDescriptor], so wallets stored before this existed need no migration. Anything
     * not explicitly `multi(` is sortedmulti, which is what every wallet was treated as until then.
     */
    val sortedKeys: Boolean
        get() = !UNSORTED_MULTI.containsMatchIn(rawDescriptor.lowercase())

    /**
     * The cosigners whose seed the user scans each time this wallet signs, because no saved key
     * holds them (see [CosignerInfo.isExternal]).
     */
    val externalCosigners: List<CosignerInfo>
        get() = cosigners.filter { it.isExternal && !it.isLocal }

    /** Whether anything on this phone can sign: a saved key, or a cosigner seed scanned to sign. */
    val canSignHere: Boolean
        get() = cosigners.any { it.isLocal || it.isExternal }

    /**
     * Determines if this is a testnet multisig wallet.
     * Delegates to NetworkUtils for consistent testnet detection across the codebase.
     */
    fun isTestnet(): Boolean {
        // Check any cosigner's derivation path or xpub for testnet indicators
        for (cosigner in cosigners) {
            if (NetworkUtils.isTestnet(
                derivationPath = cosigner.derivationPath,
                xpub = cosigner.xpub
            )) {
                return true
            }
        }
        return false
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("m", m)
        put("n", n)
        put("cosigners", JSONArray(cosigners.map { it.toJson() }))
        put("localKeyFingerprints", JSONArray(localKeyFingerprints))
        put("scriptType", scriptType.name)
        put("rawDescriptor", rawDescriptor)
    }

    companion object {
        /** `multi(` that is not the tail of `sortedmulti(`. */
        private val UNSORTED_MULTI = Regex("""(?<![a-z])multi\(""")

        fun fromJson(json: JSONObject): MultisigConfig {
            val cosignersArray = json.getJSONArray("cosigners")
            val cosigners = (0 until cosignersArray.length()).map { 
                CosignerInfo.fromJson(cosignersArray.getJSONObject(it)) 
            }
            
            val fingerprintsArray = json.getJSONArray("localKeyFingerprints")
            val fingerprints = (0 until fingerprintsArray.length()).map {
                fingerprintsArray.getString(it).lowercase()  // Normalize to lowercase
            }
            
            return MultisigConfig(
                m = json.getInt("m"),
                n = json.getInt("n"),
                cosigners = cosigners,
                localKeyFingerprints = fingerprints,
                scriptType = MultisigScriptType.valueOf(json.getString("scriptType")),
                rawDescriptor = json.getString("rawDescriptor")
            )
        }
    }
}

/**
 * Information about a single cosigner in a multisig setup.
 *
 * @property xpub Extended public key (tpub/xpub/Zpub etc.)
 * @property fingerprint Master fingerprint (8 hex characters)
 * @property derivationPath BIP48 derivation path (e.g., "48h/1h/0h/2h")
 * @property isLocal True if we have this key's mnemonic locally
 * @property isExternal The user holds this key's seed off the phone (a SeedQR card, say) and
 *   scans it each time the wallet signs; nothing of it is saved. Set once a scanned seed proved
 *   to give [xpub] at [derivationPath]. A saved key for the same cosigner ([isLocal]) takes
 *   precedence, and the flag stays so the wallet can still sign if that key is deleted.
 */
data class CosignerInfo(
    val xpub: String,
    val fingerprint: String,
    val derivationPath: String,
    val isLocal: Boolean,
    val keyId: String? = null,    // Direct reference to WalletKey (if we have this key locally)
    val isExternal: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("xpub", xpub)
        put("fingerprint", fingerprint)
        put("derivationPath", derivationPath)
        put("isLocal", isLocal)
        if (keyId != null) {
            put("keyId", keyId)
        }
        if (isExternal) {
            put("isExternal", true)
        }
    }

    companion object {
        fun fromJson(json: JSONObject): CosignerInfo = CosignerInfo(
            xpub = json.getString("xpub"),
            fingerprint = json.getString("fingerprint").lowercase(),  // Normalize to lowercase
            derivationPath = json.getString("derivationPath"),
            isLocal = json.optBoolean("isLocal", false),
            keyId = json.optString("keyId", "").takeIf { it.isNotEmpty() },
            isExternal = json.optBoolean("isExternal", false)
        )
    }
}

/**
 * Script types supported for multisig wallets.
 */
enum class MultisigScriptType {
    /** Native SegWit multisig - P2WSH (bc1q.../tb1q... 62+ chars) */
    P2WSH,
    
    /** Nested SegWit multisig - P2SH-P2WSH (3.../2...) */
    P2SH_P2WSH,
    
    /** Legacy multisig - P2SH (3.../2...) */
    P2SH;

    companion object {
        /**
         * Detect script type from descriptor wrapper.
         * @param descriptor The descriptor string
         * @return The detected script type, defaults to P2WSH
         */
        fun fromDescriptor(descriptor: String): MultisigScriptType {
            val lower = descriptor.lowercase()
            return when {
                lower.startsWith("wsh(") -> P2WSH
                lower.startsWith("sh(wsh(") -> P2SH_P2WSH
                lower.startsWith("sh(") && !lower.startsWith("sh(wsh(") -> P2SH
                else -> P2WSH // Default to P2WSH for modern multisig
            }
        }
    }
}
