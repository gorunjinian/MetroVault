package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.data.model.PsbtInput
import com.gorunjinian.metrovault.data.model.PsbtOutput
import com.gorunjinian.metrovault.data.model.SilentPaymentRecipient
import com.gorunjinian.metrovault.data.model.SilentPaymentResolution
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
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
     * Whether [psbt] is complete. Every input must have what [analyzeInputSignatures] counts as
     * enough, the same count the review screen shows, all of it signatures that verify:
     * - Single-sig: a signature by the key its P2WPKH or P2PKH script pays to (or a taproot key-path signature)
     * - Multi-sig: at least m signatures by keys in its m-of-n script, which the spent output must hash
     * - Already finalized: a final scriptSig and witness that spend its output
     * - Missing UTXO data: never
     *
     * Then [PsbtFinalizer] must turn it into a transaction that passes standard script validation.
     * The count can't tell that: it goes by the signatures, and not by what else the input carries,
     * such as a redeem script its output has no use for, or by silent payment outputs whose scripts
     * don't check out.
     */
    fun canFinalize(psbt: Psbt): Boolean =
        psbt.inputs.indices.all { index ->
            val info = analyzeInputSignatures(psbt, index)
            info.currentSignatures >= info.requiredSignatures
        } && PsbtFinalizer.finalizePsbt(psbt).isRight

    /**
     * Extracts details from a PSBT for display purposes.
     *
     * @param account the open wallet's, when it has a single key. If the PSBT pays to
     *   silent-payment recipients, it resolves the derived `bc1p…` outputs so the confirmation
     *   screen can show the nominal→derived mapping the user is committing to.
     */
    fun getPsbtDetails(psbt: Psbt, isTestnet: Boolean = false, account: SeedAccount? = null): PsbtDetails? {
        return try {
            val chainHash = BitcoinUtils.getChainHash(isTestnet)

            val sp = resolveSilentPaymentsForDisplay(psbt, isTestnet, chainHash, account)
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

                if (sigCount < inputM) allInputsSigned = false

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
                isTestnet = isTestnet,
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
     * derivable from the PSBT field alone; the derived `bc1p…` requires the wallet keys, so with
     * [account] we run [SilentPaymentSender.resolve] as signing does, within the wallet's scope, and
     * report the spliced tx. If resolution fails, we degrade gracefully to nominal-only (the signing path surfaces the
     * actual error when the user attempts to sign).
     *
     * Without [account] (a multisig wallet, which can't send silent payments) nothing on this
     * device derives the outputs' scripts, so no `sp1q…` address is shown: beside the PSBT's own
     * script it would vouch for an output nothing checked. They show as ordinary payments, and the
     * fields are not parsed, so a malformed one still lets the review open and show the signing
     * gate's refusal.
     */
    internal fun resolveSilentPaymentsForDisplay(
        psbt: Psbt,
        isTestnet: Boolean,
        chainHash: BlockHash,
        account: SeedAccount?,
    ): SilentPaymentDisplayResult {
        if (account == null) return SilentPaymentDisplayResult(psbt.global.tx, emptyMap(), emptyList())
        val spOutputs = psbt.outputs.mapIndexedNotNull { idx, output ->
            output.silentPaymentInfo?.let { idx to it }
        }
        if (spOutputs.isEmpty()) {
            return SilentPaymentDisplayResult(psbt.global.tx, emptyMap(), emptyList())
        }

        val nominalByIndex = spOutputs.associate { (idx, info) -> idx to info.encode(isTestnet) }

        val resolved = SilentPaymentSender.resolve(psbt, account, account.scope)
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
     */
    fun analyzeInputSignatures(psbt: Psbt, index: Int): InputSignatureInfo {
        val input = psbt.inputs.getOrNull(index) ?: return InputSignatureInfo(false, 1, 1, 0)
        val claimed = when (val spent = input.asSpent) {
            is Input.WitnessInput.PartiallySignedWitnessInput -> spent.witnessScript
            is Input.NonWitnessInput.PartiallySignedNonWitnessInput -> spent.redeemScript
            else -> null
        }?.let(MultisigScript::of)
        // A multisig script the output doesn't hash says nothing about who must sign: a coordinator
        // could attach `OP_1 <stranger> OP_1 OP_CHECKMULTISIG` to any input and have the stranger's
        // signature read as "1 of 1"
        val multisig = claimed?.takeIf { PsbtSignatureVerifier.signingScript(input) != null }
        val signed = when {
            PsbtSignatureVerifier.hasSignatureOfAnotherSighashType(input) -> 0
            multisig != null -> PsbtSignatureVerifier.multisigSignatures(psbt, index).size
            claimed != null -> 0
            // Signed only if its final scriptSig and witness spend its output
            input.isFinalized -> if (PsbtSignatureVerifier.verifiesFinalScripts(psbt, index)) 1 else 0
            PsbtSignatureVerifier.verifiesKeyPathSignature(psbt, index) -> 1
            PsbtSignatureVerifier.singleKeySignature(psbt, index) != null -> 1
            else -> 0
        }
        return InputSignatureInfo(multisig != null, multisig?.required ?: 1, multisig?.keys?.size ?: 1, signed)
    }
}
