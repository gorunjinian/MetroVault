package com.gorunjinian.metrovault.domain.service.silentpayments

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.SilentPaymentError
import com.gorunjinian.metrovault.domain.service.psbt.FeeVerification
import com.gorunjinian.metrovault.domain.service.psbt.PsbtKeyResolver
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.SingleSigSigningScope
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.silentpayments.Bip374Fields
import com.gorunjinian.vaultovich.silentpayments.DleqProof
import com.gorunjinian.vaultovich.silentpayments.SilentPaymentInputs
import com.gorunjinian.vaultovich.silentpayments.SilentPaymentSpending
import com.gorunjinian.vaultovich.silentpayments.silentPaymentTweak
import com.gorunjinian.vaultovich.silentpayments.SilentPaymentInputs.SpInputKind
import com.gorunjinian.vaultovich.silentpayments.SilentPayments
import com.gorunjinian.vaultovich.silentpayments.SilentPayments.EligibleInputKey
import com.gorunjinian.vaultovich.silentpayments.SilentPayments.RecipientKeys
import com.gorunjinian.vaultovich.silentpayments.silentPaymentInfo
import com.gorunjinian.vaultovich.utils.Either
import java.security.SecureRandom

/**
 * Story A orchestrator: resolves a PSBT that pays to one or more `sp1q…` recipients.
 *
 * The watching wallet declares each recipient inside the PSBT (`PSBT_OUT_SP_V0_INFO`) and puts a
 * dummy P2TR placeholder in `global.tx.txOut`. This service derives the real taproot output from
 * the spent input private keys (BIP-352), rewrites the placeholder scripts in place, attaches the
 * BIP-375 global ECDH share + DLEQ proof per scan key (so the watching wallet can verify the
 * derived scripts before broadcasting), and returns the resolved PSBT — ready for the existing
 * [com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner]
 * to sign. It is invoked from `WalletSigningService` *before* signing, because the output scripts
 * are committed to in every input's sighash.
 *
 * MetroVault is always the sole signer, so every input must be one it signs, with a key it adds to
 * the sum; if one isn't, we fail rather than produce an output the recipient can't find. Keys of
 * the seed that the open wallet doesn't sign with ([SingleSigSigningScope]) count as not ours here
 * too: the signer would refuse those inputs, so a sum over their keys would derive outputs for a
 * transaction this wallet can't complete.
 */
internal object SilentPaymentSender {
    private const val TAG = "SilentPaymentSender"

    /** Bits 0 (Inputs Modifiable) and 1 (Outputs Modifiable) of PSBT_GLOBAL_TX_MODIFIABLE (BIP-370). */
    private const val INPUTS_AND_OUTPUTS_MODIFIABLE = 0b11

    /** True if the PSBT declares at least one silent-payment recipient output. */
    fun hasSilentPaymentRecipients(psbt: Psbt): Boolean =
        psbt.outputs.any { it.silentPaymentInfo != null }

    /**
     * Resolve all silent-payment outputs in [psbt], returning the PSBT with their placeholder
     * scripts replaced by the derived P2TR scripts. If the PSBT has no SP recipients, returns it
     * unchanged. The per-output SP fields are left intact (preserved as unknown entries) so a
     * downstream wallet can keep the nominal→derived mapping.
     *
     * @param spendPrivateKey the wallet's BIP-352 spend key (`b_spend`), required to resolve inputs
     * that spend a *received* SP output (carrying `PSBT_IN_SP_TWEAK`): their one-shot key
     * `d = b_spend + tweak` exists on no BIP-32 branch, so it must be derived from the tweak. Null
     * for non-SP wallets — a tweaked input then fails with [SilentPaymentError.MissingPrivateKey].
     * @param scope The keys the signer will sign with, as `signSingleSig` passes it. A key the PSBT
     * declares outside it falls back to the address lookup, as in `PsbtSigner`; an input still
     * outside it fails the whole payment with [SilentPaymentError.InputsOutsideWallet]. Null takes
     * any key of the seed.
     */
    fun resolve(
        psbt: Psbt,
        masterPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        accountPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        scriptType: ScriptType,
        isTestnet: Boolean,
        spendPrivateKey: PrivateKey? = null,
        scope: SingleSigSigningScope? = null,
    ): Either<SilentPaymentError, Psbt> {
        // 1. Find SP recipient outputs (txOut index -> declared recipient keys).
        val spOutputs = psbt.outputs.mapIndexedNotNull { idx, output ->
            output.silentPaymentInfo?.let { idx to it }
        }
        if (spOutputs.isEmpty()) return Either.Right(psbt)

        AppLog.d(TAG) { "Resolving ${spOutputs.size} silent-payment output(s)" }

        // 2. SIGHASH_ANYONECANPAY is unsafe for SP (input set must be fixed before signing).
        if (psbt.inputs.any { input ->
                input.sighashType?.let { (it and SigHash.SIGHASH_ANYONECANPAY) != 0 } == true
            }) {
            return Either.Left(SilentPaymentError.SighashAnyoneCanPayForbidden)
        }

        // 3. Receivers derive the shared secret from the inputs of the transaction as broadcast, so
        // the sum below must be over every one of them, with the script each really spends. Each
        // input must show the output it spends and, when there are several and not all taproot,
        // prove it with its previous transaction (FeeVerification). A taproot signature commits to
        // every input's script, so a misstated one voids it. A segwit v0 signature commits only to
        // a scriptCode (BIP-143), which P2WPKH shares with a P2WSH of the P2PKH template; receivers
        // skip that P2WSH, so a coin of the wallet's key in one, passed off as P2WPKH, puts a key in
        // the sum that they leave out. The wallet never makes that script, so such a coin is one
        // somebody else paid in: on its own it risks only itself, but beside the wallet's own coins
        // it would send those to an output the recipient never finds. PsbtSigner asks for the same
        // previous transactions, and "Sign Anyway" waives them there, but not here.
        // None may spend a SegWit v>1 output (BIP-352 ineligible; BIP-375: the signer must fail).
        fun outpointOf(index: Int) = psbt.global.tx.txIn[index].outPoint.toString()
        val scriptPubKeys = psbt.inputs.mapIndexed { index, input ->
            PsbtUtils.getInputScriptPubKey(input) ?: return Either.Left(SilentPaymentError.InputScriptUnproven(outpointOf(index)))
        }
        FeeVerification.missingPreviousTransactions(psbt, psbt.inputs.indices.toList(), emptyList()).firstOrNull()?.let {
            return Either.Left(SilentPaymentError.InputScriptUnproven(outpointOf(it.inputIndex)))
        }
        for (scriptPubKey in scriptPubKeys) {
            val witnessVersion = Script.getWitnessVersion(scriptPubKey)
            if (witnessVersion != null && witnessVersion > 1) {
                return Either.Left(SilentPaymentError.UnsupportedSegwitVersion(witnessVersion))
            }
        }

        // 4-6. Classify inputs, resolve their private keys, collect the eligible ones. As the sole
        // signer, MetroVault refuses any input it does not sign and add to the sum itself: one it
        // skipped could still be one a receiver counts, such as a P2WPKH coin declared as something
        // else, or a finalized P2SH-P2WPKH input whose redeem script is only in its scriptSig. It
        // also refuses one whose script only has the shape of the kind it is classified as
        // (isStandardScript): receivers don't count that one, so its key must not be summed either.
        val walletFingerprint = BitcoinUtils.computeFingerprintLong(masterPrivateKey.publicKey)
        val addressLookup by lazy { PsbtKeyResolver.buildAddressLookup(accountPrivateKey, scriptType) }
        val eligibleKeys = mutableListOf<EligibleInputKey>()
        val outsideWallet = mutableListOf<InputSigningRefusal>()
        val kinds = psbt.inputs.mapIndexed { index, input ->
            val redeemScript = input.redeemScript?.let { Script.write(it).byteVector() }
            SilentPaymentInputs.classify(scriptPubKeys[index], redeemScript, input.scriptWitness?.stack)
        }
        if (kinds.all { it == SpInputKind.INELIGIBLE }) return Either.Left(SilentPaymentError.NoEligibleInputs)

        psbt.inputs.forEachIndexed { index, input ->
            val scriptPubKey = scriptPubKeys[index]
            val redeemScript = input.redeemScript?.let { Script.write(it).byteVector() }
            val witnessStack = input.scriptWitness?.stack
            val kind = kinds[index]
            val outPoint = psbt.global.tx.txIn[index].outPoint
            val outpoint = outPoint.toString()
            val finalized = input is Input.WitnessInput.FinalizedWitnessInput || input is Input.NonWitnessInput.FinalizedNonWitnessInput
            if (finalized || kind == SpInputKind.INELIGIBLE || !isStandardScript(kind, scriptPubKey, redeemScript)) {
                AppLog.w(TAG) { "Input $index is finalized, non-standard, or not one this wallet signs" }
                return Either.Left(SilentPaymentError.InputNotOurs(outpoint))
            }

            // The key BIP-352 sums for this input. For a P2TR input that is the private key of the
            // taproot *output* key, never the BIP-86 internal key: a sum over the internal key
            // derives outputs the receiver can never find, i.e. an unrecoverable payment.
            val tweak = input.silentPaymentTweak
            val inputKey = if (tweak != null) {
                // An input spending a *received* SP output: its key d = b_spend + tweak exists on no
                // BIP-32 branch, so derive it from PSBT_IN_SP_TWEAK and verify it against the input's
                // taproot output key (P_k = d·G directly, no taptweak) — same check the receive signer
                // makes before signing.
                if (spendPrivateKey == null) {
                    AppLog.w(TAG) { "Input $index spends a received SP output but no spend key is available" }
                    return Either.Left(SilentPaymentError.MissingPrivateKey(outpoint))
                }
                val d = try {
                    SilentPaymentSpending.deriveSpendingPrivateKey(spendPrivateKey, tweak)
                } catch (_: IllegalArgumentException) {
                    return Either.Left(SilentPaymentError.TweakMismatch(outpoint))
                }
                val outputKey = Script.pay2trOutputKey(scriptPubKey)
                if (outputKey == null || outputKey != d.xOnlyPublicKey()) {
                    AppLog.w(TAG) { "SP tweak for input $index does not derive its output key" }
                    return Either.Left(SilentPaymentError.TweakMismatch(outpoint))
                }
                d
            } else {
                // A declared key the signer would refuse falls back to the address lookup, as in
                // PsbtSigner. The lookup holds only the wallet's own scripts on its own branches.
                val declared = PsbtKeyResolver.resolveFromDerivationPaths(input, masterPrivateKey, walletFingerprint, isTestnet)
                val declaredRefusal = if (declared != null && scope != null) {
                    val keyPath = checkNotNull(declared.keyPath) { "resolveFromDerivationPaths sets the key path" }
                    scope.refusal(index, input, keyPath, declared.publicKey)
                } else null
                val resolved = (if (declaredRefusal == null) declared else null)
                    ?: PsbtKeyResolver.resolveFromAddressLookup(input, accountPrivateKey, addressLookup)?.first
                if (resolved == null) {
                    if (declaredRefusal != null) {
                        AppLog.w(TAG) { "SP-eligible input $index needs a key outside the open wallet" }
                        outsideWallet += declaredRefusal
                        return@forEachIndexed
                    }
                    AppLog.w(TAG) { "No signing key for SP-eligible input $index" }
                    return Either.Left(SilentPaymentError.MissingPrivateKey(outpoint))
                }
                // The resolver matches taproot inputs on their internal key; BIP-352 wants d = k + t.
                if (kind == SpInputKind.P2TR) SilentPayments.taprootOutputPrivateKey(resolved.privateKey) else resolved.privateKey
            }

            // Prove the key against the script it spends before it enters the sum. The library
            // returns null for the inputs BIP-352 receivers skip (key hashes over the uncompressed
            // encoding), which this wallet never makes.
            val spent = SilentPayments.SpentInput(outPoint, inputKey, scriptPubKey, redeemScript, witnessStack)
            val eligible = try {
                SilentPayments.eligibleKey(spent)
            } catch (e: SilentPayments.SilentPaymentMathException) {
                AppLog.w(TAG) { "Input $index: ${e.message}" }
                return Either.Left(mapMathError(e, outpoint))
            }
            if (eligible == null) return Either.Left(SilentPaymentError.InputNotOurs(outpoint))
            eligibleKeys.add(eligible)
        }

        if (outsideWallet.isNotEmpty()) return Either.Left(SilentPaymentError.InputsOutsideWallet(outsideWallet))
        if (eligibleKeys.isEmpty()) return Either.Left(SilentPaymentError.NoEligibleInputs)

        // 7-10. Derive a taproot output key per recipient (input_hash, shared secrets, t_k, P_k).
        val allOutpoints = psbt.global.tx.txIn.map { it.outPoint }
        val recipients = spOutputs.map { (_, info) -> RecipientKeys(info.scanPubKey, info.spendPubKey) }
        val derived = try {
            SilentPayments.deriveOutputs(eligibleKeys, allOutpoints, recipients)
        } catch (e: SilentPayments.SilentPaymentMathException) {
            return Either.Left(mapMathError(e))
        }

        // 11. Rewrite the placeholder scripts for each SP output index in place.
        val newTxOut = psbt.global.tx.txOut.toMutableList()
        for (output in derived) {
            val txOutIndex = spOutputs[output.recipientIndex].first
            val p2trScript = Script.write(Script.pay2tr(output.outputKey)).byteVector()
            newTxOut[txOutIndex] = newTxOut[txOutIndex].copy(publicKeyScript = p2trScript)
        }

        // 12. BIP-375 proofs: attach a global ECDH share (`a·B_scan`) and DLEQ proof per scan key
        // so the watching wallet can verify the derived scripts — Sparrow refuses to extract or
        // broadcast the final transaction without them. Global (not per-input) fields suffice
        // because MetroVault is the sole signer. v2-only: BIP-375 forbids these fields in v0.
        // Re-resolution replaces any previously attached share/proof rather than duplicating it.
        var newUnknown = psbt.global.unknown
        if (psbt.global.version >= 2) {
            val summedKey = SilentPayments.summedPrivateKey(eligibleKeys)
            val random = SecureRandom()
            val proofEntries = mutableListOf<DataEntry>()
            for (scanKey in recipients.map { it.scanPubKey }.distinct()) {
                val ecdhShare = scanKey * summedKey
                val auxRand = ByteArray(32).also(random::nextBytes)
                val proof = DleqProof.generate(summedKey, scanKey, auxRand)
                if (proof == null) {
                    AppLog.w(TAG) { "DLEQ proof generation failed for a scan key" }
                    return Either.Left(SilentPaymentError.ProofGenerationFailed)
                }
                proofEntries.add(Bip374Fields.globalEcdhShareEntry(scanKey, ecdhShare))
                proofEntries.add(Bip374Fields.globalDleqProofEntry(scanKey, proof))
            }
            newUnknown = psbt.global.unknown.filterNot(Bip374Fields::isGlobalSilentPaymentProofEntry) + proofEntries
        }

        // 13. BIP-375: a Signer that sets the outputs' scripts must set the Inputs Modifiable and
        // Outputs Modifiable flags (bits 0 and 1 of PSBT_GLOBAL_TX_MODIFIABLE) to False, since another
        // input or output would change what they derive. The field is written even when the PSBT
        // leaves it out: BIP-375's reference validator reads a missing field as not cleared. Has
        // SIGHASH_SINGLE (bit 2) stays as the PSBT states it. v2-only, like the field itself.
        val txModifiable = if (psbt.global.version >= 2) {
            ((psbt.global.txModifiable?.toInt() ?: 0) and INPUTS_AND_OUTPUTS_MODIFIABLE.inv()).toByte()
        } else psbt.global.txModifiable

        val resolvedTx = psbt.global.tx.copy(txOut = newTxOut)
        return Either.Right(psbt.copy(global = psbt.global.copy(tx = resolvedTx, unknown = newUnknown, txModifiable = txModifiable)))
    }

    /**
     * Whether [scriptPubKey], and for P2SH-P2WPKH also [redeemScript], is byte for byte the standard
     * script of [kind]. vaultovich classifies a script by the length of the data it pushes, not by
     * the opcode that pushes it, so `OP_0 OP_PUSHDATA1 0x14 <20 bytes>` reads as P2WPKH and
     * `OP_1 OP_PUSHDATA1 0x20 <32 bytes>` as P2TR. Neither is a witness program on chain (BIP-141
     * takes only a direct push), and BIP-352 receivers match the exact templates, so they skip such
     * an input: a sum that includes its key derives an output they never find.
     */
    private fun isStandardScript(kind: SpInputKind, scriptPubKey: ByteVector, redeemScript: ByteVector?): Boolean {
        fun ByteArray.at(i: Int) = this[i].toInt() and 0xff
        fun isP2wpkh(s: ByteArray) = s.size == 22 && s.at(0) == 0x00 && s.at(1) == 0x14
        val s = scriptPubKey.toByteArray()
        return when (kind) {
            SpInputKind.P2WPKH -> isP2wpkh(s)
            SpInputKind.P2TR -> s.size == 34 && s.at(0) == 0x51 && s.at(1) == 0x20
            SpInputKind.P2PKH -> s.size == 25 && s.at(0) == 0x76 && s.at(1) == 0xa9 && s.at(2) == 0x14 &&
                s.at(23) == 0x88 && s.at(24) == 0xac
            SpInputKind.P2SH_P2WPKH -> s.size == 23 && s.at(0) == 0xa9 && s.at(1) == 0x14 && s.at(22) == 0x87 &&
                redeemScript != null && isP2wpkh(redeemScript.toByteArray())
            SpInputKind.INELIGIBLE -> false
        }
    }

    private fun mapMathError(
        e: SilentPayments.SilentPaymentMathException,
        outpoint: String? = null,
    ): SilentPaymentError = when (e.reason) {
        SilentPayments.FailureReason.NO_ELIGIBLE_INPUTS,
        SilentPayments.FailureReason.NO_RECIPIENTS -> SilentPaymentError.NoEligibleInputs
        SilentPayments.FailureReason.PRIVATE_KEY_SUM_ZERO -> SilentPaymentError.PrivateKeySumIsZero
        SilentPayments.FailureReason.INVALID_INPUT_HASH -> SilentPaymentError.InvalidInputHash
        SilentPayments.FailureReason.INVALID_TWEAK -> SilentPaymentError.InvalidTweak
        SilentPayments.FailureReason.GROUP_EXCEEDS_KMAX -> SilentPaymentError.GroupExceedsKMax
        SilentPayments.FailureReason.KEY_DOES_NOT_MATCH_INPUT -> SilentPaymentError.KeyDoesNotMatchInput(outpoint)
    }
}
