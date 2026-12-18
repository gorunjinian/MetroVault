package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.data.model.PsbtInput
import com.gorunjinian.metrovault.data.model.PsbtOutput
import com.gorunjinian.metrovault.data.model.SilentPaymentRecipient
import com.gorunjinian.metrovault.data.model.SilentPaymentResolution
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentDisplayContext
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentSender
import com.gorunjinian.vaultovich.*
import com.gorunjinian.vaultovich.silentpayments.silentPaymentInfo
import com.gorunjinian.vaultovich.utils.Either
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils

/**
 * Handles PSBT analysis, signature checking, and details extraction.
 */
internal object PsbtAnalyzer {
    private const val TAG = "PsbtAnalyzer"

    /**
     * Checks if a PSBT can be finalized; see the [Psbt] overload.
     *
     * @param psbtBase64 Base64 encoded PSBT
     * @return true if the PSBT has all required signatures and can be finalized
     */
    fun canFinalize(psbtBase64: String): Boolean {
        return try {
            val psbt = PsbtUtils.parsePsbt(psbtBase64) ?: return false
            canFinalize(psbt)
        } catch (e: Exception) {
            AppLog.e(TAG) { "Failed to check if PSBT can be finalized: ${e.message}" }
            false
        }
    }

    /**
     * Whether [psbt] is complete. Every input must have what [analyzeInputSignatures] counts as
     * enough, the same count the review screen shows, all of it signatures that verify:
     * - Single-sig: a signature by the key its P2WPKH or P2PKH script pays to (or a taproot key-path signature)
     * - Multi-sig: at least m signatures by keys in its m-of-n script, which the spent output must hash
     * - Already finalized: a final scriptSig and witness that spend its output
     * - Missing UTXO data: never
     *
     * Then [PsbtFinalizer] must turn it into a transaction that passes standard script validation.
     * The count can't tell whether the finalizer can build an input's script: it can't for a
     * segwit input known only by its previous transaction, which vaultovich reads as a non-witness
     * input that takes no witness.
     */
    internal fun canFinalize(psbt: Psbt): Boolean =
        psbt.inputs.indices.all { index ->
            val info = analyzeInputSignatures(psbt, index)
            info.currentSignatures >= info.requiredSignatures
        } && PsbtFinalizer.finalizePsbt(psbt) is PsbtFinalizer.FinalizePsbtResult.Success

    /**
     * Extracts details from a PSBT for display purposes.
     *
     * @param silentPaymentContext when provided and the PSBT pays to silent-payment recipients,
     *   resolves the derived `bc1p…` outputs (Option A) so the confirmation screen can show the
     *   nominal→derived mapping the user is committing to.
     */
    fun getPsbtDetails(
        psbtBase64: String,
        isTestnet: Boolean = false,
        silentPaymentContext: SilentPaymentDisplayContext? = null,
    ): PsbtDetails? {
        AppLog.d(TAG) { "getPsbtDetails called, base64 length: ${psbtBase64.length}" }
        val psbt = try { PsbtUtils.parsePsbt(psbtBase64) } catch (_: Exception) { null } ?: return null
        return getPsbtDetails(psbt, isTestnet, silentPaymentContext)
    }

    /** [getPsbtDetails] once decoded: what runs after `android.util.Base64`, which JVM tests lack. */
    internal fun getPsbtDetails(
        psbt: Psbt,
        isTestnet: Boolean = false,
        silentPaymentContext: SilentPaymentDisplayContext? = null,
    ): PsbtDetails? {
        return try {
            val chainHash = BitcoinUtils.getChainHash(isTestnet)

            val sp = resolveSilentPaymentsForDisplay(psbt, isTestnet, chainHash, silentPaymentContext)
            val tx = sp.effectiveTx

            // Track multisig info across inputs
            var isMultisig = false
            var requiredSignatures = 1
            var totalSigners = 1
            // For multisig, we track the MINIMUM signature count across all multisig inputs
            // (since all inputs need signatures from the same signers)
            var minMultisigSignatures: Int? = null
            var allInputsSigned = true

            val inputs = tx.txIn.mapIndexed { index, txIn ->
                val input = psbt.inputs.getOrNull(index)
                val inputValue = PsbtUtils.getInputValue(input)

                // The spent script's address, written as for an output (see PsbtUtils.describeScript)
                val inputAddress = input?.let { PsbtUtils.getInputScriptPubKey(it) }
                    ?.let { PsbtUtils.describeScript(it, chainHash) } ?: "Unknown"

                // Analyze input for multisig and signature count, against the PSBT's own
                // transaction: signatures sign it, not the one with silent payments resolved
                val (inputIsMultisig, inputM, inputN, sigCount) = analyzeInputSignatures(psbt, index)

                if (inputIsMultisig) {
                    isMultisig = true
                    requiredSignatures = inputM
                    totalSigners = inputN
                    // Track minimum signature count across all multisig inputs
                    minMultisigSignatures = minOf(minMultisigSignatures ?: sigCount, sigCount)
                }

                // Check if this input has sufficient signatures
                val inputSigned = if (inputIsMultisig) {
                    sigCount >= inputM
                } else {
                    sigCount >= 1
                }
                if (!inputSigned) allInputsSigned = false

                PsbtInput(
                    address = inputAddress,
                    prevTxHash = txIn.outPoint.txid.toString(),
                    prevTxIndex = txIn.outPoint.index.toInt(),
                    value = inputValue,
                    signatureCount = sigCount,
                    isMultisig = inputIsMultisig
                )
            }


            val outputs = tx.txOut.mapIndexed { index, txOut ->
                val address = PsbtUtils.extractAddressFromOutput(txOut, chainHash)
                PsbtOutput(
                    address = address,
                    value = txOut.amount.toLong(),
                    silentPaymentNominal = sp.nominalByIndex[index]
                )
            }

            // Summed as the signer sums them, null past 21 million BTC: `sumOf` would wrap, and enough
            // outputs of up to 21 million BTC each could add up to an ordinary-looking total and fee
            val totalInput = TransactionValidity.moneyTotal(inputs.map { it.value })
            val totalOutput = TransactionValidity.moneyTotal(outputs.map { it.value })
            // What the declared amounts give; null when an input declares none, which would count as 0.
            // Unverified when a signature could be spent with a different fee (several inputs, not all
            // taproot, one without its previous transaction): the screen shows it marked as such.
            // Inputs that all declare 0 (a BIP-322 message PSBT) give a fee of 0, not an unknown one.
            val declaresEveryAmount = psbt.inputs.all { it.witnessUtxo != null || it.nonWitnessUtxo != null }
            val fee = if (psbt.inputs.isNotEmpty() && declaresEveryAmount && totalInput != null && totalOutput != null) {
                totalInput - totalOutput
            } else {
                null
            }
            val feeVerified = fee != null && FeeVerification.isFeeVerifiable(psbt)

            val virtualSize = PsbtSizeCalculator.calculateVirtualSize(psbt, tx)

            PsbtDetails(
                inputs = inputs,
                outputs = outputs,
                fee = fee,
                feeVerified = feeVerified,
                amountsInRange = totalInput != null && totalOutput != null,
                virtualSize = virtualSize,
                isMultisig = isMultisig,
                requiredSignatures = requiredSignatures,
                totalSigners = totalSigners,
                currentSignatures = minMultisigSignatures ?: 0,
                isReadyToBroadcast = allInputsSigned,
                silentPaymentResolutions = sp.resolutions
            )
        } catch (_: Exception) {
            null
        }
    }

    internal data class SilentPaymentDisplayResult(
        val effectiveTx: Transaction,
        val nominalByIndex: Map<Int, String>,
        val resolutions: List<SilentPaymentResolution>,
    )

    /**
     * Resolves silent-payment recipient outputs for display. The nominal `sp1q…` address is
     * derivable from the PSBT field alone; the derived `bc1p…` requires the wallet keys (Option A),
     * so when [context] is present we run [SilentPaymentSender.resolve] and report the spliced tx.
     * If resolution fails, we degrade gracefully to nominal-only (the signing path surfaces the
     * actual error when the user attempts to sign).
     *
     * Without [context] (a multisig wallet, which can't send silent payments) nothing on this
     * device derives the outputs' scripts, so no `sp1q…` address is shown: beside the PSBT's own
     * script it would vouch for an output nothing checked. They show as ordinary payments, and the
     * fields are not parsed, so a malformed one still lets the review open and show the signing
     * gate's refusal.
     */
    internal fun resolveSilentPaymentsForDisplay(
        psbt: Psbt,
        isTestnet: Boolean,
        chainHash: BlockHash,
        context: SilentPaymentDisplayContext?,
    ): SilentPaymentDisplayResult {
        if (context == null) return SilentPaymentDisplayResult(psbt.global.tx, emptyMap(), emptyList())
        val spOutputs = psbt.outputs.mapIndexedNotNull { idx, output ->
            output.silentPaymentInfo?.let { idx to it }
        }
        if (spOutputs.isEmpty()) {
            return SilentPaymentDisplayResult(psbt.global.tx, emptyMap(), emptyList())
        }

        val nominalByIndex = spOutputs.associate { (idx, info) -> idx to info.encode(isTestnet) }

        val resolved = SilentPaymentSender.resolve(
            psbt, context.masterPrivateKey, context.accountPrivateKey, context.scriptType, isTestnet,
            context.spendPrivateKey, context.scope
        )
        if (resolved is Either.Right) {
            val resolvedTx = resolved.value.global.tx
            val resolutions = spOutputs.mapIndexed { k, (idx, info) ->
                SilentPaymentResolution(
                    outputIndex = idx,
                    recipient = SilentPaymentRecipient(info.scanPubKey, info.spendPubKey, nominalByIndex.getValue(idx), k),
                    derivedOutputAddress = PsbtUtils.extractAddressFromOutput(resolvedTx.txOut[idx], chainHash),
                )
            }
            return SilentPaymentDisplayResult(resolvedTx, nominalByIndex, resolutions)
        }
        AppLog.w(TAG) { "Silent payment display resolution failed; showing nominal address only" }

        return SilentPaymentDisplayResult(psbt.global.tx, nominalByIndex, emptyList())
    }

    /**
     * The multisig information and signature count of input [index] of [psbt]. Only signatures
     * that sign the transaction count ([PsbtSignatureVerifier]), and only by the keys the input's
     * script is locked to: a PSBT may carry PSBT_IN_PARTIAL_SIG entries under any key at all, with
     * any bytes as the signature, and PSBT_IN_TAP_KEY_SIG on any witness input. Counting by key, or
     * by entry, showed a stranger's signature or junk bytes as the input's own, and a multisig input
     * as "2 of 2, ready to broadcast" that no cosigner had signed (#32).
     *
     * An input that declares a sighash type and carries a signature of another type counts none:
     * BIP-174 forbids finalizing it ([PsbtSignatureVerifier.hasSignatureOfAnotherSighashType]).
     *
     * @return InputSignatureInfo with (isMultisig, m, n, currentSignatureCount)
     */
    fun analyzeInputSignatures(psbt: Psbt, index: Int): InputSignatureInfo {
        val input = psbt.inputs.getOrNull(index) ?: return InputSignatureInfo(false, 1, 1, 0)
        val info = when (input) {
            is Input.WitnessInput.PartiallySignedWitnessInput -> {
                // Check witness script for multisig pattern
                val witnessScript = input.witnessScript
                if (witnessScript != null) {
                    scriptSignatures(psbt, index, witnessScript)
                } else {
                    // Single-sig: P2WPKH, P2SH-P2WPKH or a taproot key path
                    InputSignatureInfo(false, 1, 1, singleKeySignatures(psbt, index))
                }
            }
            is Input.NonWitnessInput.PartiallySignedNonWitnessInput -> {
                // Check redeem script for multisig pattern
                val redeemScript = input.redeemScript
                if (redeemScript != null) {
                    scriptSignatures(psbt, index, redeemScript)
                } else {
                    // Single-sig P2PKH
                    InputSignatureInfo(false, 1, 1, singleKeySignatures(psbt, index))
                }
            }
            // Finalized: signed only if its final scriptSig and witness spend its output
            is Input.WitnessInput.FinalizedWitnessInput,
            is Input.NonWitnessInput.FinalizedNonWitnessInput,
            is Input.FinalizedInputWithoutUtxo ->
                InputSignatureInfo(false, 1, 1, if (PsbtSignatureVerifier.verifiesFinalScripts(psbt, index)) 1 else 0)
            is Input.PartiallySignedInputWithoutUtxo -> {
                InputSignatureInfo(false, 1, 1, 0)
            }
        }
        return if (PsbtSignatureVerifier.hasSignatureOfAnotherSighashType(input)) info.copy(currentSignatures = 0) else info
    }

    /**
     * The count for input [index], whose keys sit in [script], its witness script or else its
     * redeem script: by [multisigSignatures] when it is an m-of-n multisig the spent output hashes,
     * else as a single-key input. A multisig script the output doesn't hash says nothing about who
     * must sign: a coordinator could attach `OP_1 <stranger> OP_1 OP_CHECKMULTISIG` to any input
     * and have the stranger's signature read as "1 of 1".
     */
    private fun scriptSignatures(psbt: Psbt, index: Int, script: List<ScriptElt>): InputSignatureInfo {
        val (isMs, m, n) = parseMultisigScript(script)
        val input = psbt.inputs[index]
        return when {
            !isMs -> InputSignatureInfo(false, 1, 1, singleKeySignatures(psbt, index))
            PsbtSignatureVerifier.signingScript(input) == null -> InputSignatureInfo(false, 1, 1, 0)
            else -> InputSignatureInfo(true, m, n, multisigSignatures(psbt, index).size)
        }
    }

    /**
     * The signature count of input [index] with a single key: 1 for a valid taproot key-path
     * signature on a P2TR output, or for a [singleKeySignature], else 0.
     */
    private fun singleKeySignatures(psbt: Psbt, index: Int): Int = when {
        PsbtSignatureVerifier.verifiesKeyPathSignature(psbt, index) -> 1
        singleKeySignature(psbt, index) != null -> 1
        else -> 0
    }

    /**
     * The valid partial signature of input [index] by the key it is locked to, with that key: the
     * key a P2WPKH or P2PKH script pays to, natively, behind P2SH or as the witness script
     * ([PsbtSignatureVerifier.signingScript]). Null when no partial signature by that key verifies.
     * Any other script, even one that pushes the key (P2PK, `<A> OP_CHECKSIGVERIFY <B> OP_CHECKSIG`,
     * a bare multisig output), has no single key whose signature completes it.
     */
    internal fun singleKeySignature(psbt: Psbt, index: Int): Pair<PublicKey, ByteVector>? {
        val input = psbt.inputs.getOrNull(index) ?: return null
        val script = PsbtSignatureVerifier.signingScript(input) ?: return null
        return input.partialSigs.entries.firstOrNull { (key, sig) ->
            paysTo(script.program, key) && PsbtSignatureVerifier.verifiesPartialSignature(psbt, index, script, key, sig)
        }?.toPair()
    }

    /**
     * The valid partial signatures of input [index] by the keys of its m-of-n multisig script, the
     * one [PsbtSignatureVerifier.signingScript] finds the spent output committing to. Empty when
     * that script is unknown or not a multisig.
     */
    internal fun multisigSignatures(psbt: Psbt, index: Int): Map<PublicKey, ByteVector> {
        val input = psbt.inputs.getOrNull(index) ?: return emptyMap()
        val script = PsbtSignatureVerifier.signingScript(input) ?: return emptyMap()
        val elements = runCatching { Script.parse(script.program) }.getOrNull() ?: return emptyMap()
        if (!parseMultisigScript(elements).first) return emptyMap()
        val keys = elements.filterIsInstance<OP_PUSHDATA>().map { it.data }.toSet()
        return input.partialSigs.filter { (key, sig) ->
            key.value in keys && PsbtSignatureVerifier.verifiesPartialSignature(psbt, index, script, key, sig)
        }
    }

    /** Whether [program], a serialized script, is exactly the P2WPKH or the P2PKH script of [key]. */
    private fun paysTo(program: ByteArray, key: PublicKey): Boolean =
        Script.write(Script.pay2wpkh(key)).contentEquals(program) ||
            Script.write(Script.pay2pkh(key)).contentEquals(program)

    /**
     * Parses a script to detect m-of-n multisig pattern.
     * Looks for exactly: OP_m <pubkey1> <pubkey2> ... <pubkeyn> OP_n OP_CHECKMULTISIG
     *
     * Anything else between OP_m and OP_n is no multisig: OP_CHECKMULTISIG would not read n keys
     * there, and an OP_CODESEPARATOR would change what its signatures hash.
     *
     * @return Triple of (isMultisig, m, n)
     */
    fun parseMultisigScript(script: List<ScriptElt>): Triple<Boolean, Int, Int> {
        return try {
            // Check for OP_CHECKMULTISIG at end
            if (script.isEmpty() || script.last() != OP_CHECKMULTISIG) {
                return Triple(false, 1, 1)
            }

            // Find OP_m at start and OP_n before OP_CHECKMULTISIG
            val m = opNumToInt(script.firstOrNull())
            val n = opNumToInt(script.getOrNull(script.size - 2))

            if (m != null && n != null && m in 1..16 && n in 1..16 && m <= n &&
                script.size == n + 3 && script.subList(1, n + 1).all { it is OP_PUSHDATA }
            ) {
                Triple(true, m, n)
            } else {
                Triple(false, 1, 1)
            }
        } catch (_: Exception) {
            Triple(false, 1, 1)
        }
    }

    /**
     * Converts an OP_N script element to its integer value.
     * Used when parsing multisig scripts to extract m and n values.
     *
     * @param op The script element (OP_0 through OP_16)
     * @return The integer value (0-16), or null if not a valid OP_N
     */
    private fun opNumToInt(op: ScriptElt?): Int? {
        if (op == null) return null
        return if (Script.isSimpleValue(op)) {
            Script.simpleValue(op).toInt()
        } else {
            null
        }
    }
}
