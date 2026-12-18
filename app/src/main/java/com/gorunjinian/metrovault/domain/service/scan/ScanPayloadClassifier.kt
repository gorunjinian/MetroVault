package com.gorunjinian.metrovault.domain.service.scan

import com.gorunjinian.bbqr.FileType
import com.gorunjinian.bcur.CborItem
import com.gorunjinian.bcur.UR
import com.gorunjinian.bcur.registry.CryptoAccount
import com.gorunjinian.bcur.registry.CryptoBip39
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoECKey
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoOutput
import com.gorunjinian.bcur.registry.MultiKey
import com.gorunjinian.bcur.registry.URAccountDescriptor
import com.gorunjinian.bcur.registry.URHDKey
import com.gorunjinian.bcur.registry.UROutputDescriptor
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.qr.AssembledQR
import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.core.qr.SeedQRUtils
import com.gorunjinian.metrovault.core.qr.URDescriptors
import com.gorunjinian.metrovault.domain.service.bitcoin.SignMessageRequest
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.vaultovich.BIP39Wordlist
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.utils.Either
import java.math.BigDecimal
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import com.gorunjinian.vaultovich.silentpayments.SilentPaymentAddress as SilentPaymentCodec

/**
 * Decides what an assembled scan is, from its content alone: a PSBT, an address, a signature, a
 * seed, a multisig setup, keys, a transaction, or plain text. No wallet is consulted and nothing
 * is signed or stored; [ScanRouter] turns the result into an action.
 *
 * Every path is defensive: malformed input becomes [ScannedPayload.Invalid] (when it clearly
 * meant to be a known kind) or [ScannedPayload.Text], never an exception.
 */
object ScanPayloadClassifier {

    /** Classify a scan from [com.gorunjinian.metrovault.core.qr.QRFrameAssembler]. */
    fun classify(assembled: AssembledQR): ScannedPayload = when (assembled) {
        // A plain PSBT QR gets a modern UR reply, as the Sign PSBT screen has always chosen.
        is AssembledQR.Text -> classifyText(assembled.text, assembled.byteSegment, OutputFormat.UR_MODERN)
        is AssembledQR.Ur -> classifyUr(assembled.ur)
        is AssembledQR.BBQr -> classifyBBQr(assembled.fileType, assembled.data)
    }

    /**
     * Classify text, in order of how specific each form is. A seed, and then any other secret,
     * comes before every kind whose text a screen shows or signs.
     *
     * @param byteSegment The single byte-mode segment of a plain QR, needed only for CompactSeedQR
     * @param psbtReplyFormat The reply format for a PSBT found in the text
     */
    fun classifyText(
        text: String,
        byteSegment: ByteArray? = null,
        psbtReplyFormat: OutputFormat = OutputFormat.UR_MODERN
    ): ScannedPayload {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ScannedPayload.Text(text)

        psbtFromText(trimmed, psbtReplyFormat)?.let { return it }

        // Nothing below claims seed words, SeedQR digits or unreadable bytes, so a seed loses nothing by going first
        classifySeed(trimmed, text, byteSegment)?.let { return it }
        ScannedSecrets.find(trimmed)?.let { return it }

        if (SignedMessageArmor.isArmored(text)) {
            return SignedMessageArmor.parse(text) ?: ScannedPayload.Invalid(
                InvalidKind.SIGNED_MESSAGE,
                "This signed message is incomplete. It needs the message, the address and the signature."
            )
        }

        // Not `trimmed`: the message runs to the end of the text, and every character is signed.
        if (SignMessageRequest.looksLikeRequest(text)) {
            return SignMessageRequest.parse(text)?.let { ScannedPayload.SignRequest(it) }
                ?: ScannedPayload.Invalid(
                    InvalidKind.SIGN_REQUEST,
                    "This message-signing request couldn't be read. Check its derivation path and address format."
                )
        }

        if (trimmed.startsWith(BIP21_SCHEME, ignoreCase = true)) return classifyBip21(trimmed)

        if (trimmed.none { it.isWhitespace() }) {
            classifyAddress(trimmed)?.let { return it }
        }

        classifyMultisig(trimmed, walletName = null)?.let { return it }
        classifyExtendedKeys(trimmed)?.let { return it }
        transactionFromHex(trimmed)?.let { return it }
        classifySignature(trimmed)?.let { return it }

        return ScannedPayload.Text(text)
    }

    /**
     * Classify a file the user picked, which may hold only a PSBT: binary (BIP-174), or its base64
     * or hex text. The content decides, never the file's name. Returns a [ScannedPayload.Psbt], a
     * [ScannedPayload.MessagePsbt], an [ScannedPayload.Invalid] for a PSBT that can't be read, a
     * [ScannedPayload.RawTransaction] for a finished transaction (hex text or binary), only to say
     * that the file holds one, or null for anything else: a file is no way in for a seed, a key, a
     * setup or text, so it isn't looked into any further.
     */
    fun classifyPsbtFile(bytes: ByteArray): ScannedPayload? {
        if (bytes.hasPsbtMagic()) return classifyPsbtBytes(bytes, OutputFormat.UR_MODERN)
        // Binary can be valid UTF-8 too, so a transaction's bytes are tried whatever the decoding
        val text = decodeUtf8(bytes)?.trim()
        return text?.let { psbtFromText(it, OutputFormat.UR_MODERN) }
            ?: text?.let { transactionFromHex(it) }
            ?: transactionFromBytes(bytes)
    }

    // ==================== Transports ====================

    private fun classifyUr(ur: UR): ScannedPayload {
        val type = ur.type.lowercase()
        return try {
            when (type) {
                "crypto-psbt" -> classifyPsbtBytes(ur.toBytes(), OutputFormat.UR_LEGACY)
                "psbt" -> classifyPsbtBytes(ur.toBytes(), OutputFormat.UR_MODERN)
                "bytes" -> classifyBytes(ur.toBytes(), OutputFormat.UR_MODERN)
                "crypto-output" -> {
                    val item = cbor(ur)
                    val output = CryptoOutput.fromCbor(item)
                    val keys = listOfNotNull(output.hdKey, output.ecKey) +
                        output.multiKey?.let { it.hdKeys + it.ecKeys }.orEmpty()
                    privateKeyRecord(keys)?.let { return it }
                    incompleteMultisigKeys(item, output)?.let { return it }
                    output.multiKey?.let { unusableCosignerKey(it.hdKeys) }?.let { return it }
                    keyWithoutChainCode(listOfNotNull(output.hdKey))?.let { return it }
                    val descriptor = URDescriptors.fromCryptoOutput(output)
                        ?: return unsupported("This output descriptor has no usable keys.")
                    classifyDescriptor(descriptor, walletName = null)
                }
                "output-descriptor" -> {
                    val record = UROutputDescriptor.fromCbor(cbor(ur))
                    privateKeyRecord(record.keys.orEmpty())?.let { return it }
                    // The name becomes the wallet's suggested name, so it is no place for a secret either
                    record.name?.let { ScannedSecrets.privateKey(it) }?.let { return it }
                    val hdKeys = URDescriptors.hdKeysInSourceOrder(record)
                    if (URDescriptors.isMultisig(record)) {
                        // Numbered as the import numbers them, by place in the descriptor text
                        unusableCosignerKey(hdKeys)?.let { return it }
                    } else {
                        keyWithoutChainCode(hdKeys.filterNotNull())?.let { return it }
                    }
                    classifyDescriptor(
                        URDescriptors.fromOutputDescriptor(record),
                        walletName = record.name?.trim()?.takeIf { it.isNotEmpty() }
                    )
                }
                "crypto-hdkey" -> hdKeysPayload(listOf(CryptoHDKey.fromCbor(cbor(ur))), fallbackFingerprint = null)
                "hdkey" -> hdKeysPayload(listOf(URHDKey.fromCbor(cbor(ur))), fallbackFingerprint = null)
                "crypto-account" -> {
                    val account = CryptoAccount.fromCbor(cbor(ur))
                    keyWithoutChainCode(account.outputDescriptors.flatMap { listOfNotNull(it.hdKey) + it.multiKey?.hdKeys.orEmpty() })
                        ?.let { return it }
                    accountPayload(account.outputDescriptors.map { URDescriptors.fromCryptoOutput(it) }, account.masterFingerprint)
                }
                "account-descriptor" -> {
                    val account = URAccountDescriptor.fromCbor(cbor(ur))
                    keyWithoutChainCode(account.outputDescriptors.flatMap { URDescriptors.hdKeysInSourceOrder(it).filterNotNull() })
                        ?.let { return it }
                    accountPayload(account.outputDescriptors.map { URDescriptors.fromOutputDescriptor(it) }, account.masterFingerprint)
                }
                "crypto-bip39" -> seedFromWords(CryptoBip39.fromCbor(cbor(ur)).words, SeedFormat.UR_BIP39)
                else -> unsupported("ur:$type QR codes aren't supported.")
            }
        } catch (_: Throwable) {
            // bcur's CBOR parser recurses without a depth limit: deep nesting overflows the stack
            unsupported("The ur:$type QR code couldn't be decoded.")
        }
    }

    private fun classifyBBQr(fileType: FileType, data: ByteArray): ScannedPayload = when (fileType) {
        FileType.Psbt -> classifyPsbtBytes(data, OutputFormat.BBQR)
        FileType.Transaction -> transactionFromBytes(data)
            ?: ScannedPayload.Invalid(InvalidKind.TRANSACTION, "The transaction in this BBQr couldn't be decoded.")
        FileType.Json, FileType.UnicodeText -> decodeUtf8(data)?.let { classifyText(it, null, OutputFormat.BBQR) }
            ?: unsupported("The text in this BBQr isn't valid UTF-8.")
        FileType.Cbor -> unsupported("BBQr CBOR payloads aren't supported.")
    }

    /**
     * A `crypto-output` multisig that the library would read short, or null. bcur-kotlin keeps
     * only key items tagged as an HD key (303) or an EC key (306), in two separate lists, and
     * doesn't compare the threshold with the number of keys; the descriptor is built from the HD
     * keys. A key under any other tag, untagged, or an EC key would leave the wallet without
     * saying so. So the raw key list of [item] is read too: every item an HD key, all of them
     * read, and the threshold between 1 and their number. A key that is read but can't be a
     * cosigner's (no chain code, not a public key) is refused next ([unusableCosignerKey]); one
     * without an origin, by the multisig import.
     */
    private fun incompleteMultisigKeys(item: CborItem, output: CryptoOutput): ScannedPayload.Invalid? {
        val multiKey = output.multiKey ?: return null
        val keys = ((item as? CborItem.Map)?.get(MultiKey.KEYS_KEY) as? CborItem.Array)?.items.orEmpty()
        val allRead = keys.isNotEmpty() &&
            keys.all { it.tags == listOf(HD_KEY_TAG) } &&
            multiKey.hdKeys.size == keys.size &&
            multiKey.ecKeys.isEmpty()
        if (!allRead) {
            AppLog.w(TAG) { "crypto-output multisig: ${keys.size} key item(s), ${multiKey.hdKeys.size} read as HD keys" }
            return unsupported(
                "This multisig QR code lists keys MetroVault can't read in full, so a cosigner could " +
                    "drop out of the wallet. Export the setup again as a descriptor or a BSMS record."
            )
        }
        if (multiKey.threshold !in 1..keys.size) {
            return unsupported(
                "This multisig QR code's threshold, ${multiKey.threshold}, isn't between 1 and its " +
                    "number of keys, ${keys.size}."
            )
        }
        return null
    }

    /**
     * The refusal for the first HD key in a multisig record's [keys] that can't be a cosigner's, or
     * null. Key data that isn't a compressed point on the curve is no public key, and a key without
     * a chain code is one nothing may be derived from (BCR-2020-007), while a cosigner's addresses
     * are. [URDescriptors] can write neither, and the empty place it leaves in the descriptor
     * text would reach the import as a key without an origin, so the key is named here instead.
     * [keys] are in the order the descriptor text lists them, numbered from 1 as the import numbers
     * them; a null is a key of another kind.
     */
    private fun unusableCosignerKey(keys: List<CryptoHDKey?>): ScannedPayload.Invalid? {
        keys.forEachIndexed { index, key ->
            val problem = when {
                key == null -> null
                !Crypto.isPubKeyCompressed(key.key) || !Crypto.isPubKeyValid(key.key) -> "isn't a valid public key"
                key.chainCode == null -> "has no chain code, so no addresses can be derived from it"
                else -> null
            }
            if (problem != null) {
                return unsupported(
                    "Key ${index + 1} of this multisig QR code $problem. Export the setup again from your coordinator."
                )
            }
        }
        return null
    }

    /**
     * The refusal for a single-key record among [keys] that has no chain code, or null. Such a key
     * is one nothing may be derived from (BCR-2020-007), so it isn't an extended public key:
     * neither its addresses nor whether it is a wallet's own can be worked out from it.
     * [URDescriptors.formatHDKey] writes no key for it; refused here so the reason is named.
     */
    private fun keyWithoutChainCode(keys: List<CryptoHDKey>): ScannedPayload.Invalid? {
        if (keys.none { it.chainCode == null }) return null
        return ScannedPayload.Invalid(
            InvalidKind.EXTENDED_KEY,
            "A key in this QR code has no chain code, so it isn't an extended public key and no " +
                "addresses can be derived from it. Export the key again from its wallet."
        )
    }

    /** `ur:bytes` is generic: sniff for a PSBT, then a transaction, then text. */
    private fun classifyBytes(bytes: ByteArray, replyFormat: OutputFormat): ScannedPayload {
        if (bytes.hasPsbtMagic()) return classifyPsbtBytes(bytes, replyFormat)
        transactionFromBytes(bytes)?.let { return it }
        val text = decodeUtf8(bytes) ?: return unsupported("This QR code holds binary data MetroVault doesn't recognize.")
        return classifyText(text, null, replyFormat)
    }

    // ==================== PSBT ====================

    private fun psbtFromText(trimmed: String, replyFormat: OutputFormat): ScannedPayload? {
        val bytes = when {
            trimmed.startsWith(PSBT_BASE64_PREFIX) ->
                runCatching { Base64.getMimeDecoder().decode(trimmed) }.getOrNull()
            trimmed.startsWith(PSBT_HEX_PREFIX, ignoreCase = true) -> hexToBytes(trimmed)
            else -> return null
        } ?: return ScannedPayload.Invalid(InvalidKind.PSBT, "This PSBT's encoding is damaged.")
        return classifyPsbtBytes(bytes, replyFormat)
    }

    private fun classifyPsbtBytes(bytes: ByteArray, replyFormat: OutputFormat): ScannedPayload {
        if (!bytes.hasPsbtMagic()) {
            return ScannedPayload.Invalid(InvalidKind.PSBT, "The scanned data isn't a PSBT.")
        }
        // Read the way signing reads it, so the two can't disagree; the scan keeps the original bytes
        val psbt = PsbtUtils.readPsbt(bytes) ?: return ScannedPayload.Invalid(
            InvalidKind.PSBT,
            "This PSBT couldn't be read. It may be damaged or of an unsupported version."
        )

        val base64 = Base64.getEncoder().encodeToString(bytes)
        val fingerprints = psbt.inputs.flatMap { input ->
            input.derivationPaths.values.map { it.masterKeyFingerprint } +
                input.taprootDerivationPaths.values.map { it.masterKeyFingerprint }
        }.mapTo(mutableSetOf()) { Descriptor.formatFingerprint(it) }

        val isMessageRequest = psbt.global.unknown.any {
            it.key.size() == 1 && it.key[0] == Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE
        }
        return if (isMessageRequest) {
            ScannedPayload.MessagePsbt(base64, replyFormat, fingerprints)
        } else {
            ScannedPayload.Psbt(base64, replyFormat, fingerprints)
        }
    }

    // ==================== Addresses ====================

    private fun classifyBip21(uri: String): ScannedPayload {
        val rest = uri.substring(BIP21_SCHEME.length)
        val target = normalizeBech32Case(rest.substringBefore('?').trim())
        val params = parseQuery(rest.substringAfter('?', ""))

        if (target.isEmpty()) {
            // BIP-352 lets a payment link carry only a silent payment address.
            val sp = params["sp"]?.let { normalizeBech32Case(it.trim()) }
                ?: return ScannedPayload.Invalid(InvalidKind.ADDRESS, "This bitcoin: link has no address.")
            return silentPaymentAddress(sp)
                ?: ScannedPayload.Invalid(InvalidKind.ADDRESS, "This bitcoin: link has an invalid silent payment address.")
        }
        if (looksLikeSilentPayment(target)) {
            return silentPaymentAddress(target)
                ?: ScannedPayload.Invalid(InvalidKind.ADDRESS, "This bitcoin: link has an invalid silent payment address.")
        }
        val network = addressNetwork(target)
            ?: return ScannedPayload.Invalid(InvalidKind.ADDRESS, "This bitcoin: link has an invalid address.")
        return ScannedPayload.Address(
            address = target,
            network = network,
            amountSats = params["amount"]?.let { btcToSats(it) },
            label = params["label"]?.takeIf { it.isNotBlank() },
            message = params["message"]?.takeIf { it.isNotBlank() }
        )
    }

    /** A bare address, or null when [token] isn't one (so later checks can claim it). */
    private fun classifyAddress(token: String): ScannedPayload? {
        val candidate = normalizeBech32Case(token)
        if (looksLikeSilentPayment(candidate)) {
            return silentPaymentAddress(candidate)
                ?: ScannedPayload.Invalid(InvalidKind.ADDRESS, "This silent payment address is invalid.")
        }
        if (candidate.length !in 14..100) return null
        return addressNetwork(candidate)?.let { ScannedPayload.Address(candidate, it) }
    }

    private fun addressNetwork(address: String): ScanNetwork? = ADDRESS_CHAINS.firstOrNull { (_, chainHash) ->
        Bitcoin.addressToPublicKeyScript(chainHash, address) is Either.Right
    }?.first

    private fun looksLikeSilentPayment(candidate: String): Boolean {
        val lower = candidate.lowercase()
        return (lower.startsWith("sp1") || lower.startsWith("tsp1")) && candidate.length >= 100
    }

    private fun silentPaymentAddress(candidate: String): ScannedPayload.SilentPaymentAddress? {
        val lower = candidate.lowercase()
        val network = when {
            lower.startsWith("sp1") -> ScanNetwork.MAINNET
            lower.startsWith("tsp1") -> ScanNetwork.TESTNET
            else -> return null
        }
        val decoded = runCatching { SilentPaymentCodec.decode(lower) }.getOrNull() ?: return null
        return ScannedPayload.SilentPaymentAddress(
            address = lower,
            network = network,
            scanPubKeyHex = decoded.scanPubKey.value.toHex().lowercase(),
            spendPubKeyHex = decoded.spendPubKey.value.toHex().lowercase()
        )
    }

    /** Bech32 is case-insensitive and QR alphanumeric mode is upper case; Base58 is left alone. */
    private fun normalizeBech32Case(candidate: String): String {
        val lower = candidate.lowercase()
        val isBech32 = BECH32_PREFIXES.any { lower.startsWith(it) }
        return if (isBech32 && candidate == candidate.uppercase()) lower else candidate
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        return query.split('&').mapNotNull { pair ->
            val key = pair.substringBefore('=').lowercase()
            if (key.isEmpty()) return@mapNotNull null
            // BIP-21 percent-encodes; a literal '+' is not a space.
            val value = runCatching {
                URLDecoder.decode(pair.substringAfter('=', "").replace("+", "%2B"), "UTF-8")
            }.getOrNull() ?: return@mapNotNull null
            key to value
        }.toMap()
    }

    /**
     * BIP-21 writes the amount in plain decimal BTC, so its shape is checked before [BigDecimal]
     * sees it. An exponent such as `1e100000000` or a string of a million digits has no place in
     * BIP-21, and refusing it here keeps the work small whatever `BigDecimal` the device has.
     */
    private fun btcToSats(amount: String): Long? {
        if (!BIP21_AMOUNT.matches(amount)) return null
        return runCatching { BigDecimal(amount).movePointRight(8).longValueExact().takeIf { it > 0 } }.getOrNull()
    }

    // ==================== Seeds ====================

    private fun classifySeed(trimmed: String, original: String, byteSegment: ByteArray?): ScannedPayload? {
        val tokens = trimmed.lowercase().split(WHITESPACE)
        if ((tokens.size == 12 || tokens.size == 24) && tokens.all { it in englishWords }) {
            return seedFromWords(tokens, SeedFormat.WORDS)
        }

        if ((trimmed.length == 48 || trimmed.length == 96) && trimmed.all { it.isDigit() }) {
            return SeedQRUtils.standardSeedQRToMnemonic(trimmed)
                ?.let { ScannedPayload.Seed(it, SeedFormat.STANDARD_SEEDQR) }
                ?: ScannedPayload.Invalid(InvalidKind.SEED, "This looks like a SeedQR, but it doesn't decode to a valid seed.")
        }

        return SeedQRUtils.decodeCompactSeedQR(original, byteSegment)
            ?.let { ScannedPayload.Seed(it, SeedFormat.COMPACT_SEEDQR) }
    }

    private fun seedFromWords(words: List<String>, format: SeedFormat): ScannedPayload {
        val normalized = words.map { it.trim().lowercase() }
        return try {
            MnemonicCode.validate(normalized)
            ScannedPayload.Seed(normalized, format)
        } catch (_: Exception) {
            ScannedSecrets.unusableWords(normalized)
        }
    }

    // ==================== Multisig setups and keys ====================

    /**
     * UR descriptors: a multisig goes to Import Multisig, a single-key one is a key check. A
     * private key anywhere in the text is refused first, as [classifyText] refuses it in a text
     * QR: a UR descriptor doesn't pass through that check, and a multisig setup is stored with
     * the wallet as it was scanned.
     */
    private fun classifyDescriptor(descriptor: String, walletName: String?): ScannedPayload =
        ScannedSecrets.privateKey(descriptor)
            ?: classifyMultisig(descriptor, walletName)
            ?: classifyExtendedKeys(descriptor)
            ?: unsupported("This output descriptor isn't supported.")

    /**
     * A refusal if any of a UR record's [keys] is a private key: flagged as one, or an EC key of
     * 32 bytes, which is a private key's size (a compressed public key has 33). The descriptor
     * text would hold an EC key's bytes as hex, which isn't a form [ScannedSecrets] recognizes.
     */
    private fun privateKeyRecord(keys: List<Any>): ScannedPayload.Invalid? = when {
        keys.any { it is CryptoHDKey && it.isPrivateKey } -> ScannedSecrets.EXTENDED_PRIVATE_KEY
        keys.any { it is CryptoECKey && (it.isPrivateKey || it.data.size == PRIVATE_KEY_SIZE) } -> ScannedPayload.Invalid(
            InvalidKind.PRIVATE_KEY,
            "This QR code holds a private key, which the scanner doesn't accept."
        )
        else -> null
    }

    private fun classifyMultisig(trimmed: String, walletName: String?): ScannedPayload.MultisigSetup? =
        MultisigDescriptorParser.detectFormat(trimmed)
            ?.let { ScannedPayload.MultisigSetup(trimmed, it, walletName) }

    /**
     * A bare key expression, or single-key descriptors one per line. A descriptor with anything
     * besides its one key (a taproot script tree, a second key) is refused whole: those change its
     * addresses and who can spend from them, so no key in it says what a watch-only wallet built
     * from it would hold.
     */
    private fun classifyExtendedKeys(trimmed: String): ScannedPayload? {
        // Text was checked already; a UR account's descriptors come straight here
        ScannedSecrets.privateKey(trimmed)?.let { return it }
        KEY_EXPRESSION.matchEntire(trimmed)?.let { return extendedKeys(listOf(it to null), descriptor = null) }

        val body = descriptorBody(trimmed)
        if (SINGLE_SIG_SCRIPTS.keys.none { body.startsWith(it) } || !KEY_EXPRESSION.containsMatchIn(trimmed)) return null
        if (!descriptorChecksumsMatch(trimmed)) {
            return ScannedPayload.Invalid(
                InvalidKind.EXTENDED_KEY,
                "This descriptor's checksum doesn't match its contents. It may have been altered or " +
                    "damaged on the way here; export it again."
            )
        }
        val keys = descriptorLines(trimmed).map { line -> singleKeyDescriptor(line) ?: return notSingleKey(line) }
        return extendedKeys(keys, descriptor = trimmed)
    }

    /** Each key expression with the script of the descriptor it came in, if any. */
    private fun extendedKeys(matches: List<Pair<MatchResult, ScriptType?>>, descriptor: String?): ScannedPayload {
        val keys = matches.map { (match, script) ->
            scannedKey(
                xpub = match.groupValues[3],
                fingerprint = match.groupValues[1],
                derivationPath = match.groupValues[2],
                childPath = match.groupValues[4],
                descriptorScript = script
            ) ?: return ScannedPayload.Invalid(
                InvalidKind.EXTENDED_KEY,
                "An extended public key in this QR code is damaged or isn't a valid public key."
            )
        }
        return ScannedPayload.ExtendedKeys(keys, descriptor)
    }

    private fun hdKeysPayload(hdKeys: List<CryptoHDKey>, fallbackFingerprint: String?): ScannedPayload {
        if (hdKeys.any { it.isPrivateKey }) return ScannedSecrets.EXTENDED_PRIVATE_KEY
        keyWithoutChainCode(hdKeys)?.let { return it }
        val keys = hdKeys.map { hdKey ->
            val expression = KEY_EXPRESSION.find(URDescriptors.formatHDKey(hdKey))
                ?: return unsupported("This key record has no usable extended public key.")
            val origin = hdKey.origin
            val fingerprint = origin?.sourceFingerprint?.takeIf { it.size == 4 }?.toHex() ?: fallbackFingerprint
            ScannedExtendedKey(
                xpub = expression.groupValues[3],
                fingerprint = fingerprint,
                derivationPath = origin?.path,
                network = if (hdKey.useInfo?.resolvedNetwork == CryptoCoinInfo.Network.TESTNET) {
                    ScanNetwork.TESTNET
                } else {
                    ScanNetwork.MAINNET
                },
                childPath = expression.groupValues[4].removePrefix("/").ifEmpty { null }
            )
        }
        return ScannedPayload.ExtendedKeys(keys)
    }

    /**
     * An account export: one single-key descriptor per script type, all from one seed, and the
     * seed's multisig cosigner keys, which are left out ([isCosignerPlaceholder]). Any other
     * descriptor, a null for one that can't be written included, refuses the account: left out
     * without a word, its keys would be missing from what the key check answers for.
     */
    private fun accountPayload(descriptors: List<String?>, masterFingerprint: ByteArray): ScannedPayload {
        val accountFingerprint = masterFingerprint.takeIf { it.size == 4 }?.toHex()
        val keys = descriptors.flatMap { descriptor ->
            when (val payload = descriptor?.let { classifyExtendedKeys(it) }) {
                is ScannedPayload.ExtendedKeys -> payload.keys
                is ScannedPayload.Invalid -> return payload
                else -> if (descriptor != null && isCosignerPlaceholder(descriptor)) {
                    emptyList()
                } else {
                    return ScannedPayload.Invalid(
                        InvalidKind.EXTENDED_KEY,
                        "This account export holds a descriptor that isn't a single key's. MetroVault checks " +
                            "only single-key descriptors, so it can't check this account."
                    )
                }
            }
        }.map { key -> if (key.fingerprint == null) key.copy(fingerprint = accountFingerprint) else key }
        if (keys.isEmpty()) return unsupported("This account export has no usable keys.")
        return ScannedPayload.ExtendedKeys(keys)
    }

    /**
     * Validate [xpub] with vaultovich's decoder: its Base58 checksum, a public version, the 78-byte
     * length, a key that is a compressed point on the curve (prefix 02 or 03), and depth 0 only
     * with no parent fingerprint and child number 0. Those are the invalid keys of BIP-32 test
     * vector 5. The decoder never sees the key's origin, so a coordinator xpub whose depth
     * disagrees with its origin path, such as a depth-3 key at a four-level path, still passes.
     */
    private fun scannedKey(
        xpub: String,
        fingerprint: String,
        derivationPath: String,
        childPath: String,
        descriptorScript: ScriptType?
    ): ScannedExtendedKey? {
        val (prefix, _) = runCatching { DeterministicWallet.ExtendedPublicKey.decode(xpub) }.getOrNull() ?: return null
        val network = when (prefix) {
            in DeterministicWallet.mainnetPublicPrefixes -> ScanNetwork.MAINNET
            in DeterministicWallet.testnetPublicPrefixes -> ScanNetwork.TESTNET
            else -> return null
        }
        return ScannedExtendedKey(
            xpub = xpub,
            fingerprint = fingerprint.lowercase().ifEmpty { null },
            derivationPath = derivationPath.removePrefix("/").ifEmpty { null },
            network = network,
            childPath = childPath.removePrefix("/").ifEmpty { null },
            descriptorScript = descriptorScript
        )
    }

    /**
     * [line] as exactly one single-sig wrapper around one key expression: its script and the key.
     * `tr(` with a script tree after its key, or a second key anywhere, isn't one.
     */
    private fun singleKeyDescriptor(line: String): Pair<MatchResult, ScriptType>? =
        SINGLE_SIG_SCRIPTS.firstNotNullOfOrNull { (wrapper, script) -> keyWrappedIn(wrapper, line)?.let { it to script } }

    /**
     * Whether [descriptor] only hands over a key for a multisig to be made later: `cosigner(KEY)`
     * (BCR-2023-019) in `sh()`, `wsh()` or both, or the same without `cosigner()`, as some signers
     * write it. It gives no addresses: `cosigner()` is a placeholder that derives no script, and
     * `sh()` and `wsh()` take a script, never a key (BIP-381, BIP-382).
     */
    private fun isCosignerPlaceholder(descriptor: String): Boolean {
        val line = descriptorLines(descriptor).singleOrNull() ?: return false
        return COSIGNER_WRAPPERS.any { keyWrappedIn(it, line) != null }
    }

    /** The key expression of [line] if it is exactly [wrapper], one key expression and its closing brackets. */
    private fun keyWrappedIn(wrapper: String, line: String): MatchResult? {
        // Every wrapper ends in '(' and every closer is ')', so the two never overlap
        val closers = ")".repeat(wrapper.count { it == '(' })
        if (!line.startsWith(wrapper, ignoreCase = true) || !line.endsWith(closers)) return null
        return KEY_EXPRESSION.matchEntire(line.substring(wrapper.length, line.length - closers.length))
    }

    /**
     * The taproot wording has to hold for a script tree (BIP-386), which may let another key spend
     * alone, and for `musig()` (BIP-390), an n-of-n where every key has to sign (BIP-327). Both
     * change the output key, and so the addresses.
     */
    private fun notSingleKey(line: String) = ScannedPayload.Invalid(
        InvalidKind.EXTENDED_KEY,
        if (line.startsWith("tr(", ignoreCase = true) && ',' in line) {
            "This taproot descriptor isn't just one key. The other keys or scripts in it change its " +
                "addresses and who can spend from them. MetroVault checks only single-key descriptors, so " +
                "it can't check this one."
        } else {
            "This isn't a single-key descriptor. MetroVault checks only single-key descriptors, one per " +
                "line, so it can't check this one."
        }
    )

    /**
     * BIP-380: every descriptor line's `#checksum`, when present, matches the text before it. The
     * key check relies on the wrapper and child path, which a key's own Base58 checksum doesn't
     * cover. Lines are checked one by one, since an export can list several descriptors.
     */
    private fun descriptorChecksumsMatch(text: String): Boolean = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && '#' in it }
        .all { line ->
            val parts = line.split('#')
            parts.size == 2 && runCatching { Descriptor.checksum(parts[0].trim()) }.getOrNull() == parts[1].trim()
        }

    /** A descriptor's script without comment lines, checksum or whitespace, lower-cased for matching. */
    private fun descriptorBody(text: String): String = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .joinToString("")
        .substringBefore('#')
        .filterNot { it.isWhitespace() }
        .lowercase()

    /** Each descriptor of an export, comment lines left out, without its checksum or whitespace. */
    private fun descriptorLines(text: String): List<String> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { line -> line.substringBefore('#').filterNot { it.isWhitespace() } }
        .toList()

    // ==================== Transactions ====================

    private fun transactionFromHex(trimmed: String): ScannedPayload.RawTransaction? {
        if (trimmed.length < MIN_TRANSACTION_HEX_LENGTH) return null
        return hexToBytes(trimmed)?.let { transactionFromBytes(it) }
    }

    /** A transaction only if the bytes are exactly one serialized transaction with inputs and outputs. */
    private fun transactionFromBytes(bytes: ByteArray): ScannedPayload.RawTransaction? = try {
        val tx = Transaction.read(bytes)
        if (tx.txIn.isNotEmpty() && tx.txOut.isNotEmpty() && Transaction.write(tx).contentEquals(bytes)) {
            ScannedPayload.RawTransaction(hex = bytes.toHex(), txid = tx.txid.toString())
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    // ==================== Signatures ====================

    private fun classifySignature(token: String): ScannedPayload.Signature? =
        signatureEncoding(token)?.let { ScannedPayload.Signature(token, it) }

    /**
     * How [token] encodes a signature, or null if it isn't one: base64 of 65-byte recoverable ECDSA
     * with an Electrum/BIP-137 header, or of a BIP-322 simple signature (a witness stack shaped
     * like a key-path or P2WPKH spend).
     */
    fun signatureEncoding(token: String): SignatureEncoding? {
        if (token.length !in 80..400 || token.any { it.isWhitespace() }) return null
        val hasBip322Prefix = token.startsWith(Bip322.SIMPLE_PREFIX)
        val bytes = runCatching { Base64.getDecoder().decode(token.removePrefix(Bip322.SIMPLE_PREFIX)) }.getOrNull()
            ?: return null

        if (!hasBip322Prefix && bytes.size == 65 && (bytes[0].toInt() and 0xFF) in 27..42) {
            return SignatureEncoding.RECOVERABLE_ECDSA
        }
        val witness = runCatching { ScriptWitness.read(bytes) }.getOrNull() ?: return null
        val isSignatureShaped = when (witness.stack.size) {
            1 -> witness.stack[0].size() == 64 || witness.stack[0].size() == 65
            2 -> witness.stack[0].size() in 9..73 && witness.stack[1].size() == 33
            else -> false
        }
        return if (isSignatureShaped && ScriptWitness.write(witness).contentEquals(bytes)) {
            SignatureEncoding.BIP322_SIMPLE
        } else {
            null
        }
    }

    // ==================== Helpers ====================

    private fun unsupported(reason: String) = ScannedPayload.Invalid(InvalidKind.UNSUPPORTED, reason)

    private fun cbor(ur: UR): CborItem = CborItem.decode(ur.cborData)

    private fun ByteArray.hasPsbtMagic(): Boolean =
        size >= PSBT_MAGIC.size && PSBT_MAGIC.indices.all { this[it] == PSBT_MAGIC[it] }

    private fun decodeUtf8(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0 || !HEX.matches(hex)) return null
        return ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private val englishWords: Set<String> by lazy { BIP39Wordlist.getEnglishWordlist().toHashSet() }

    private const val TAG = "ScanPayloadClassifier"

    /** A secp256k1 private key's length in bytes. */
    private const val PRIVATE_KEY_SIZE = 32

    /** The CBOR tag of an HD key (BCR-2020-007 crypto-hdkey) inside a crypto-output. */
    private const val HD_KEY_TAG = 303UL
    private const val BIP21_SCHEME = "bitcoin:"

    /**
     * Decimal BTC as BIP-21's grammar allows it (`1`, `1.`, `.5`, `0.0015`). Eight digits on each
     * side of the point hold every amount up to the 21 million coin supply, to the satoshi. `[0-9]`
     * rather than `\d`, which matches every Unicode digit on Android's ICU-based regex.
     */
    private val BIP21_AMOUNT = Regex("""[0-9]{1,8}(\.[0-9]{0,8})?|\.[0-9]{1,8}""")
    private const val PSBT_BASE64_PREFIX = "cHNidP"
    private const val PSBT_HEX_PREFIX = "70736274ff"
    private val PSBT_MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte())

    /** The smallest real transaction (one input, one output) is about 60 bytes. */
    private const val MIN_TRANSACTION_HEX_LENGTH = 120

    private val ADDRESS_CHAINS = listOf(
        ScanNetwork.MAINNET to Block.LivenetGenesisBlock.hash,
        ScanNetwork.TESTNET to Block.Testnet4GenesisBlock.hash,
        ScanNetwork.REGTEST to Block.RegtestGenesisBlock.hash
    )
    private val BECH32_PREFIXES = listOf("bc1", "tb1", "bcrt1", "sp1", "tsp1")
    private val SINGLE_SIG_SCRIPTS = mapOf(
        "pkh(" to ScriptType.P2PKH,
        "wpkh(" to ScriptType.P2WPKH,
        "sh(wpkh(" to ScriptType.P2SH_P2WPKH,
        "tr(" to ScriptType.P2TR
    )
    private val COSIGNER_WRAPPERS =
        listOf("sh(", "wsh(", "sh(wsh(", "sh(cosigner(", "wsh(cosigner(", "sh(wsh(cosigner(")

    private val WHITESPACE = Regex("\\s+")
    private val HEX = Regex("^[0-9a-fA-F]+$")

    /** `[fingerprint/origin]xpub/children`, origin and children optional. Groups: 1 fp, 2 origin, 3 key, 4 children. */
    private val KEY_EXPRESSION = Regex(
        """(?:\[([0-9a-fA-F]{8})((?:/[0-9]+['hH]?)*)])?([xtyzuvYZUV]pub[1-9A-HJ-NP-Za-km-z]{100,120})((?:/(?:[0-9]+['hH]?|\*|<[0-9;]+>))*)"""
    )
}
