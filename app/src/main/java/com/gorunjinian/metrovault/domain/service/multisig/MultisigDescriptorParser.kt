package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.util.NetworkUtils
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.scan.ScannedSecrets
import com.gorunjinian.vaultovich.DeterministicWallet
import org.json.JSONObject

/**
 * Parser for multisig wallet configurations.
 *
 * Single content-format router for everything the import screen can receive
 * (after the QR transport layer has already unwrapped UR/BBQr to text):
 * - Plain output descriptors, read by [MultisigDescriptor] and accepted only in the forms
 *   MetroVault represents exactly; with comment lines, several descriptors of one wallet, or as
 *   a JSON export's "descriptor"
 * - BSMS (BIP-0129) descriptor records, delegated to [BSMS]
 * - ColdCard multisig setup files (`Name:`/`Policy:`/`Derivation:` text), delegated to
 *   [ColdCardSetupFile]
 *
 * @see BSMS
 * @see ColdCardSetupFile
 */
class MultisigDescriptorParser {

    companion object {
        private const val TAG = "MultisigDescriptorParser"

        /**
         * The longest text [parse] reads. Sixteen keys, the most MetroVault takes, written the
         * longest way an export does (Sparrow's three descriptors: receive and change, receive,
         * change) come to about 7,000 characters with BIP-48 origins, and about 12,000 with ten
         * origin steps of ten digits each. 32 KiB leaves room for comments and JSON fields while
         * keeping any text the parser reads small.
         */
        const val MAX_SETUP_LENGTH = 32 * 1024

        /** P2SH: the redeem script is one push of at most 520 bytes, 15 compressed keys. */
        private const val MAX_P2SH_KEYS = 15

        /** P2WSH: `OP_CHECKMULTISIG` takes at most 20 keys. */
        private const val MAX_WITNESS_KEYS = 20

        /** The most keys MetroVault's script builder (vaultovich `createMultiSigMofN`) writes. */
        private const val MAX_SCRIPT_KEYS = 16

        /** JSON nesting [parse] lets org.json read; it parses recursively. */
        private const val MAX_JSON_DEPTH = 8

        /** Purposes whose second path step is a coin type: BIP-44, 48, 49, 84, 86 and 87. */
        private val COIN_TYPE_PURPOSES = setOf("44", "48", "49", "84", "86", "87")

        // Regex to extract threshold from sortedmulti(m, ...) or multi(m, ...)
        private val THRESHOLD_PATTERN = Regex("""(?:sorted)?multi\((\d+),""")

        /** Shown for a setup with a private key in it; it never quotes the key. */
        private const val PRIVATE_KEY_IN_SETUP =
            "This setup contains a private key. A multisig setup lists only public keys, so " +
                "MetroVault doesn't import it. Export the setup again from your coordinator."

        /** Taproot multisig, which [parse] doesn't support but which is still a multisig setup. */
        private val TAPROOT_MULTI_PATTERN = Regex("""multi_a\(\d+,""")

        /**
         * The format [input] is written in, or null if it isn't a multisig setup at all. Anything
         * [parse] can accept is recognized; whether it is valid is for [parse] to say.
         */
        fun detectFormat(input: String): MultisigSetupFormat? = when {
            ColdCardSetupFile.isSetupFile(input) -> MultisigSetupFormat.SETUP_FILE
            BSMS.isBsms(input) -> MultisigSetupFormat.BSMS
            else -> {
                val descriptor = BSMS.extractFromInput(input).descriptor
                MultisigSetupFormat.DESCRIPTOR.takeIf {
                    THRESHOLD_PATTERN.containsMatchIn(descriptor) || TAPROOT_MULTI_PATTERN.containsMatchIn(descriptor)
                }
            }
        }
    }

    /**
     * Result of a successful parse: the config plus format-specific metadata.
     *
     * @property config The parsed multisig configuration
     * @property sourceFormat Which content format the input was recognized as
     * @property suggestedName Wallet name carried by the input (setup files only)
     * @property verificationAddress A BSMS record's first address, already checked against [config]
     */
    data class ParsedMultisig(
        val config: MultisigConfig,
        val sourceFormat: MultisigSetupFormat,
        val suggestedName: String? = null,
        val verificationAddress: String? = null
    )

    /**
     * Parse a multisig configuration from any supported text format.
     *
     * @param input The scanned/decoded text (descriptor, BSMS record, or setup file)
     * @param localFingerprints Fingerprints of local wallets, to identify which keys we own
     */
    fun parse(input: String, localFingerprints: List<String>): Result<ParsedMultisig, String> {
        // Bounded before anything reads it, whatever arrived through the scanner
        if (input.length > MAX_SETUP_LENGTH) {
            AppLog.e(TAG) { "Multisig input of ${input.length} characters refused" }
            return Result.Error(
                "This text is too long for a multisig setup: ${input.length} characters, where " +
                    "MetroVault reads up to $MAX_SETUP_LENGTH."
            )
        }
        return try {
            AppLog.d(TAG) { "Parsing multisig input against ${localFingerprints.size} local fingerprint(s)" }

            // A setup lists public keys only. One holding a private key is refused whole, so the
            // key is never shown, stored with the wallet, or exported again with its descriptor.
            if (ScannedSecrets.privateKey(input) != null) {
                AppLog.e(TAG) { "Multisig input contains a private key" }
                return Result.Error(PRIVATE_KEY_IN_SETUP)
            }

            if (ColdCardSetupFile.isSetupFile(input)) {
                AppLog.d(TAG) { "Detected ColdCard setup file format" }
                parseSetupFile(input, localFingerprints)
            } else {
                parseDescriptorOrBsms(input, localFingerprints)
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to parse multisig input: ${e.message}" }
            Result.Error("Failed to parse descriptor: ${e.message}")
        }
    }

    // ==================== Setup File Path ====================

    private fun parseSetupFile(
        input: String,
        localFingerprints: List<String>
    ): Result<ParsedMultisig, String> {
        val parsed = when (val result = ColdCardSetupFile.parse(input)) {
            is Result.Success -> result.value
            is Result.Error -> return Result.Error(result.error)
        }

        val cosigners = parsed.keys.map { key ->
            CosignerInfo(
                xpub = key.xpub,
                fingerprint = key.fingerprint,
                derivationPath = key.derivationPath,
                isLocal = isLocalFingerprint(key.fingerprint, localFingerprints)
            )
        }

        return finalizeConfig(
            threshold = parsed.threshold,
            cosigners = cosigners,
            scriptType = parsed.scriptType,
            rawDescriptor = ColdCardSetupFile.toDescriptor(parsed)
        ).fold(
            onSuccess = { config ->
                Result.Success(
                    ParsedMultisig(
                        config = config,
                        sourceFormat = MultisigSetupFormat.SETUP_FILE,
                        suggestedName = parsed.name
                    )
                )
            },
            onError = { Result.Error(it) }
        )
    }

    // ==================== Descriptor / BSMS Path ====================

    private fun parseDescriptorOrBsms(
        input: String,
        localFingerprints: List<String>
    ): Result<ParsedMultisig, String> {
        // A BSMS record's descriptor line, or the descriptors of a plain export
        val extracted = BSMS.extractFromInput(input)
        val texts = if (extracted.isBsmsFormat) {
            AppLog.d(TAG) { "Input was BSMS format" }
            BSMS.recordError(extracted)?.let { return Result.Error(it) }
            listOf(extracted.descriptor)
        } else {
            when (val found = descriptorTexts(input)) {
                is Result.Success -> found.value
                is Result.Error -> return Result.Error(found.error)
            }
        }

        val descriptors = texts.map { text ->
            when (val read = MultisigDescriptor.read(text, allowTemplate = extracted.isBsmsFormat)) {
                is Result.Success -> read.value
                is Result.Error -> return Result.Error(read.error)
            }
        }
        val descriptor = descriptors.first()
        if (descriptors.any { !it.sameWalletAs(descriptor) }) {
            return Result.Error(
                "This text holds descriptors of different wallets: their keys, threshold or script " +
                    "differ. Export the one wallet's descriptor again."
            )
        }
        // The receive branch must be there; change at /1/* is what the wallet derives with it
        val branches = descriptors.map { it.branches }.toSet()
        if (MultisigDescriptor.Branches.RECEIVE !in branches && MultisigDescriptor.Branches.RECEIVE_AND_CHANGE !in branches) {
            return Result.Error(
                "This is a change descriptor (/1/*). Import the wallet's receive descriptor, or one " +
                    "whose keys end in /<0;1>/*."
            )
        }

        val cosigners = descriptor.keys.map { key ->
            CosignerInfo(
                xpub = key.xpub,
                fingerprint = key.fingerprint,
                derivationPath = key.path,
                isLocal = isLocalFingerprint(key.fingerprint, localFingerprints)
            )
        }

        // Stored, and exported again, as the wallet's descriptor, as the coordinator wrote it: the
        // receive-and-change descriptor if the text has one, else the receive one, never a change
        // descriptor that happens to come first. A BSMS template's keys are stored with the
        // branches they expand to, which every descriptor reader takes.
        val stored = descriptors.indexOfFirst { it.branches == MultisigDescriptor.Branches.RECEIVE_AND_CHANGE }
            .takeIf { it >= 0 }
            ?: descriptors.indexOfFirst { it.branches == MultisigDescriptor.Branches.RECEIVE }

        return finalizeConfig(
            threshold = descriptor.threshold,
            cosigners = cosigners,
            scriptType = descriptor.scriptType,
            rawDescriptor = MultisigDescriptor.withoutTemplate(texts[stored].trim())
        ).fold(
            onSuccess = { config ->
                // A BSMS record is imported only once its first address confirms the wallet
                if (extracted.isBsmsFormat) {
                    BSMS.firstAddressError(extracted, config)?.let { return Result.Error(it) }
                }
                Result.Success(
                    ParsedMultisig(
                        config = config,
                        sourceFormat = if (extracted.isBsmsFormat) MultisigSetupFormat.BSMS else MultisigSetupFormat.DESCRIPTOR,
                        verificationAddress = extracted.verificationAddress
                    )
                )
            },
            onError = { Result.Error(it) }
        )
    }

    /**
     * The descriptors of a plain export, each to be read whole: one descriptor, or several of one
     * wallet (Sparrow writes its receive-and-change, receive and change descriptors), between `#`
     * comment lines; or the "descriptor" of a JSON export. A line that is neither a comment nor a
     * descriptor is not skipped: [MultisigDescriptor.read] refuses it.
     */
    private fun descriptorTexts(input: String): Result<List<String>, String> {
        val trimmed = input.trim()
        if (trimmed.startsWith("{")) {
            val descriptor = jsonDescriptor(trimmed)
                ?: return Result.Error("This JSON has no descriptor MetroVault can read.")
            return Result.Success(listOf(descriptor))
        }
        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        if (lines.isEmpty()) return Result.Error(MultisigDescriptor.NOT_A_MULTISIG)
        return Result.Success(lines)
    }

    /**
     * A JSON export's "descriptor". The nesting check is best effort: Android's org.json also reads
     * single-quoted strings, which [jsonDepth] doesn't follow. A parse that recurses too deep
     * throws, and is refused here like any other parse failure.
     */
    private fun jsonDescriptor(json: String): String? {
        if (jsonDepth(json) > MAX_JSON_DEPTH) return null
        return runCatching { JSONObject(json).optString("descriptor") }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /** How deeply [json] nests objects and arrays, not counting brackets inside strings. */
    private fun jsonDepth(json: String): Int {
        var depth = 0
        var deepest = 0
        var inString = false
        var escaped = false
        for (c in json) {
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' || c == '[' -> deepest = maxOf(deepest, ++depth)
                c == '}' || c == ']' -> depth--
            }
        }
        return deepest
    }

    // ==================== Shared Validation ====================

    /**
     * Common validation and config construction for all content formats.
     */
    private fun finalizeConfig(
        threshold: Int,
        cosigners: List<CosignerInfo>,
        scriptType: MultisigScriptType,
        rawDescriptor: String
    ): Result<MultisigConfig, String> {
        val n = cosigners.size
        AppLog.d(TAG) { "Total cosigners (n): $n" }

        if (threshold > n) {
            return Result.Error("Threshold ($threshold) cannot be greater than number of keys ($n)")
        }
        if (threshold < 1) {
            return Result.Error("Threshold must be at least 1")
        }
        val maxKeys = if (scriptType == MultisigScriptType.P2SH) MAX_P2SH_KEYS else MAX_WITNESS_KEYS
        if (n > maxKeys) {
            return Result.Error("A $scriptType multisig holds at most $maxKeys keys; this one has $n.")
        }
        if (n > MAX_SCRIPT_KEYS) {
            return Result.Error("MetroVault takes multisig wallets of up to $MAX_SCRIPT_KEYS keys; this one has $n.")
        }
        networkError(cosigners)?.let { return Result.Error(it) }

        // A setup with no local key still parses: the import screen can prove a cosigner whose
        // seed stays off the phone, and the wallet is created only once one can sign
        val localKeys = cosigners.filter { it.isLocal }
        AppLog.d(TAG) { "Local keys found: ${localKeys.size}" }

        val config = MultisigConfig(
            m = threshold,
            n = n,
            cosigners = cosigners,
            localKeyFingerprints = localKeys.map { it.fingerprint },
            scriptType = scriptType,
            rawDescriptor = rawDescriptor
        )
        // Signing checks change outputs against this account. A setup it can't be built for would
        // show addresses, then refuse every spend with change and skip the global xpub check.
        if (MultisigAddressService().toMultisigAccount(config) == null) {
            return Result.Error(
                "MetroVault couldn't build this wallet from its keys and their origin paths. Check " +
                    "the setup with your coordinator."
            )
        }
        return Result.Success(config)
    }

    /**
     * Why the keys and their origin paths don't name one network, or null. The wallet's network
     * is read from both ([MultisigConfig.isTestnet]), so they must agree, in every format.
     */
    private fun networkError(cosigners: List<CosignerInfo>): String? {
        val networks = cosigners.mapIndexed { i, cosigner ->
            val number = i + 1
            val (prefix, _) = runCatching { DeterministicWallet.ExtendedPublicKey.decode(cosigner.xpub) }.getOrNull()
                ?: return "Key $number isn't a valid extended public key."
            val isTestnetKey = prefix in DeterministicWallet.testnetPublicPrefixes
            val path = cosigner.derivationPath
            if (NetworkUtils.isTestnetPath(path) && !isTestnetKey) {
                return "Key $number is a mainnet key at a testnet path (m/$path)."
            }
            if (isMainnetPath(path) && isTestnetKey) {
                return "Key $number is a testnet key at a mainnet path (m/$path)."
            }
            isTestnetKey
        }
        if (networks.toSet().size > 1) return "This setup mixes mainnet and testnet keys."
        return null
    }

    /** A path whose purpose has a coin type and whose coin type is 0' (bitcoin mainnet). */
    private fun isMainnetPath(path: String): Boolean {
        val steps = path.removePrefix("m/").split('/')
        if (steps.size < 2) return false
        val (purpose, coin) = steps
        return purpose.isHardenedStep() && purpose.dropLast(1) in COIN_TYPE_PURPOSES &&
            coin.isHardenedStep() && coin.dropLast(1) == "0"
    }

    private fun String.isHardenedStep() = length > 1 && last() in "'hH"

    private fun isLocalFingerprint(fingerprint: String, localFingerprints: List<String>): Boolean =
        localFingerprints.any { it.equals(fingerprint, ignoreCase = true) }
}
