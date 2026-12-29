package com.gorunjinian.metrovault.core.qr

import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoECKey
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoOutput
import com.gorunjinian.bcur.registry.RegistryItem
import com.gorunjinian.bcur.registry.ScriptExpression
import com.gorunjinian.bcur.registry.UROutputDescriptor
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.byteVector32

/**
 * Rebuilds descriptor text from the BC-UR registry types that carry one: `crypto-output`,
 * `output-descriptor` and the HD keys inside them. Shared by the multisig import scanner and the
 * scan-anything classifier so the same QR always yields the same descriptor (its xpubs feed the
 * stored descriptor and checksum).
 */
object URDescriptors {

    private const val TAG = "URDescriptors"

    /**
     * Descriptor for a `crypto-output`: a multisig (`multi` / `sortedmulti`) or a single HD key,
     * wrapped in its script expressions. Null for an EC-key output, a multisig with any EC key
     * (without it, the descriptor would be another wallet's) or an output with no expressions.
     */
    fun fromCryptoOutput(output: CryptoOutput): String? {
        val expressions = output.scriptExpressions
        if (expressions.isEmpty()) return null

        val multiKey = output.multiKey
        val hdKey = output.hdKey
        val inner = when {
            multiKey != null -> {
                if (multiKey.ecKeys.isNotEmpty()) return null
                val isSorted = expressions.any { it == ScriptExpression.SORTED_MULTISIG }
                val multiFunc = if (isSorted) "sortedmulti" else "multi"
                "$multiFunc(${multiKey.threshold},${multiKey.hdKeys.joinToString(",") { formatMultisigKey(it) }})"
            }
            hdKey != null -> formatHDKey(hdKey)
            else -> return null
        }
        return wrapInScriptExpressions(inner, expressions)
    }

    /**
     * Descriptor text of an `output-descriptor` (BCR-2023-010). Its source may name keys by
     * position (`wpkh(@0)`); each `@n` is replaced with key n from the record's key list.
     * Placeholders without a matching key are left as they are. In a multisig source, an HD key
     * is a cosigner's key, read as in a `crypto-output` (see [formatMultisigKey]).
     */
    fun fromOutputDescriptor(descriptor: UROutputDescriptor): String {
        val keys = descriptor.keys.orEmpty()
        if (keys.isEmpty()) return descriptor.source
        val isMultisig = isMultisig(descriptor)
        return KEY_PLACEHOLDER.replace(descriptor.source) { match ->
            when (val key = keys.getOrNull(match.groupValues[1].toInt())) {
                is CryptoHDKey -> if (isMultisig) {
                    formatMultisigKey(key, childrenInSource = descriptor.source.getOrNull(match.range.last + 1) == '/')
                } else {
                    formatHDKey(key)
                }
                is CryptoECKey -> key.data.toHex()
                else -> match.value
            }
        }
    }

    /** Whether [descriptor]'s HD keys are cosigners' keys, written as [formatMultisigKey] writes them. */
    fun isMultisig(descriptor: UROutputDescriptor): Boolean = descriptor.source.contains("multi(")

    /**
     * The HD keys [descriptor]'s source names, in the order it names them, which is the order
     * the descriptor text lists them in; a null for a placeholder naming no HD key.
     */
    fun hdKeysInSourceOrder(descriptor: UROutputDescriptor): List<CryptoHDKey?> {
        val keys = descriptor.keys.orEmpty()
        return KEY_PLACEHOLDER.findAll(descriptor.source).map { keys.getOrNull(it.groupValues[1].toInt()) as? CryptoHDKey }.toList()
    }

    /**
     * A multisig cosigner's key expression. A key record without a children path stands for the
     * cosigner's receive and change chains: Sparrow writes its multisig keys that way and reads
     * absent children as the standard chains. Such a key is written with the step `<0;1>` and a
     * wildcard after it, so the descriptor names the chains the wallet derives rather than one
     * fixed key, unless [childrenInSource]: an output descriptor's source that writes the
     * children after the key's placeholder. A key [formatHDKey] can't write (no chain code, say)
     * is written as nothing, which the descriptor reader refuses. The scan refuses such a key
     * first and names it (`ScanPayloadClassifier.unusableCosignerKey`).
     */
    private fun formatMultisigKey(hdKey: CryptoHDKey, childrenInSource: Boolean = false): String {
        val key = formatHDKey(hdKey)
        val defaultChildren = !childrenInSource && hdKey.children?.path.isNullOrEmpty()
        return if (key.isNotEmpty() && defaultChildren) "$key/<0;1>/*" else key
    }

    /**
     * A descriptor key expression for an HD key: `[fingerprint/origin]xpub/children`.
     *
     * The xpub is rebuilt field by field and must come out as the one the key's wallet shows: users
     * compare the two, and it feeds the stored descriptor and its checksum. Depth and child number
     * come from the origin path, the parent field from [parentFingerprint]. Hardened steps of the
     * origin are written with `h`, as Sparrow and Bitcoin Core write them. BIP-380 allows `'` too,
     * but a descriptor's checksum covers its text, so the mark decides whether the checksum can
     * match the coordinator's.
     *
     * Two kinds of key record are written as nothing:
     * - One without a chain code, from which nothing may be derived (BCR-2020-007), so it is no
     *   extended public key. A chain code of zeros in its place would make an xpub of another key:
     *   its addresses would be no one's, and a wallet would not know it as its own. The scan
     *   refuses such a key before it gets here (`ScanPayloadClassifier.keyWithoutChainCode`).
     * - One whose origin names a master key but no steps from it. Where the key sits is then
     *   unknown, and an xpub of depth 0 would claim that it is the master key.
     */
    fun formatHDKey(hdKey: CryptoHDKey): String {
        val chainCodeBytes = hdKey.chainCode ?: return ""
        val sb = StringBuilder()

        val origin = hdKey.origin
        val originPath = origin?.path.orEmpty().replace('\'', 'h')
        val originSteps = originPath.split("/").filter { it.isNotEmpty() }
        if (origin != null) {
            val fingerprint = origin.sourceFingerprint?.toHex().orEmpty()
            if (originSteps.isEmpty() && origin.sourceFingerprint.toFingerprint() != 0L) return ""
            if (originSteps.isNotEmpty()) sb.append("[$fingerprint/$originPath]")
        }

        val isTestnet = hdKey.useInfo?.resolvedNetwork == CryptoCoinInfo.Network.TESTNET

        val keyBytes = hdKey.key

        if (keyBytes.size == 33 && chainCodeBytes.size == 32) {
            try {
                val childNumber = originSteps.lastOrNull()
                    ?.let { step ->
                        val index = step.removeSuffix("h").toLongOrNull() ?: 0L
                        if (step.endsWith("h")) DeterministicWallet.hardened(index) else index
                    } ?: 0L

                val extPubKey = DeterministicWallet.ExtendedPublicKey(
                    publickeybytes = keyBytes.byteVector(),
                    chaincode = chainCodeBytes.byteVector32(),
                    depth = originSteps.size,
                    path = KeyPath(listOf(childNumber)),
                    parent = parentFingerprint(hdKey, depth = originSteps.size)
                )

                val prefix = if (isTestnet) DeterministicWallet.tpub else DeterministicWallet.xpub
                sb.append(extPubKey.encode(prefix))
            } catch (e: Exception) {
                AppLog.e(TAG) { "Failed to encode xpub: ${e.message}" }
                return ""
            }
        }

        val childPath = hdKey.children?.path
        if (!childPath.isNullOrEmpty()) {
            if (!childPath.startsWith("/")) sb.append("/")
            sb.append(childPath)
        }

        return sb.toString()
    }

    /**
     * The fingerprint of [hdKey]'s direct parent, for the BIP-32 parent field of its xpub.
     *
     * A key record has its own field for it. The origin's source fingerprint is another key's: the
     * one the origin path starts from, normally the master. It is the parent only of a key one step
     * away, whose record may leave the parent out for that reason (BCR-2020-007). Any other key
     * without the field gets 0, which names no parent, rather than a wrong one; Sparrow reads it
     * the same way. So does a key at [depth] 0, whatever its record says: BIP-32 makes an xpub of
     * depth 0 with a parent invalid.
     */
    private fun parentFingerprint(hdKey: CryptoHDKey, depth: Int): Long {
        val fingerprint = when (depth) {
            0 -> null
            1 -> hdKey.parentFingerprint ?: hdKey.origin?.sourceFingerprint
            else -> hdKey.parentFingerprint
        }
        return fingerprint.toFingerprint()
    }

    /** A record's fingerprint as BIP-32 numbers it; 0, which names no key, when it is missing. */
    private fun ByteArray?.toFingerprint(): Long = this?.let { RegistryItem.fingerprintToULong(it).toLong() } ?: 0L

    private fun wrapInScriptExpressions(inner: String, expressions: List<ScriptExpression>): String {
        var result = inner
        for (expr in expressions.reversed()) {
            result = when (expr) {
                ScriptExpression.WITNESS_SCRIPT_HASH -> "wsh($result)"
                ScriptExpression.SCRIPT_HASH -> "sh($result)"
                ScriptExpression.PUBLIC_KEY_HASH -> "pkh($result)"
                ScriptExpression.WITNESS_PUBLIC_KEY_HASH -> "wpkh($result)"
                ScriptExpression.TAPROOT -> "tr($result)"
                else -> result
            }
        }
        return result
    }

    private fun ByteArray.toHex(): String = joinToString("") { String.format("%02x", it) }

    private val KEY_PLACEHOLDER = Regex("@(\\d+)")
}
