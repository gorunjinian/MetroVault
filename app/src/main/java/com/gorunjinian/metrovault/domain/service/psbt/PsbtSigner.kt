package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.onOtherNetwork
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.SignPolicy
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either

/**
 * Handles PSBT signing operations.
 */
internal object PsbtSigner {
    private const val TAG = "PsbtSigner"

    /**
     * Signs every input of [psbt] that [account]'s seed has the key for ([PsbtKeyResolver]): with the
     * key it declares (BIP-174), at the declared path or another standard one, else with the key of
     * the account's address it spends.
     *
     * @param trustWitnessUtxo the user's explicit override for a multi-input transaction whose
     *   segwit v0 inputs omit their previous transactions; see the policy note in the body.
     * @param acceptNothingToSign Return [psbt] unchanged, as a success, when none of its inputs is
     *   this wallet's to sign or to refuse, apart from inputs for the other network, which the
     *   success lists as refused. For a caller that has signed inputs itself (the silent-payment
     *   pre-stage): "nothing else to sign" is then a result, which an empty refusal list, also what
     *   an exception gives, cannot tell apart.
     * @param scope Which inputs this session may sign, and with which keys. Every key resolved for
     *   an input is checked against it before that input is signed; an input it declines is
     *   refused with its reason, and the others are still signed. A single-sig wallet passes its
     *   own (`WalletSigningService.signSingleSig`). Null signs with any key the resolution finds:
     *   a multisig wallet's inputs are checked by `MultisigChangeValidator` before and after
     *   signing, and Sign Message signs with the key a message request names.
     * @return the signed psbt and diagnostics, or the refusals recorded for inputs that matched
     *   this wallet — when no input was signed, or when a refusal is one the user may override, in
     *   which case any signatures already produced are withheld as well.
     */
    fun signPsbt(
        psbt: Psbt,
        account: SeedAccount,
        trustWitnessUtxo: Boolean = false,
        acceptNothingToSign: Boolean = false,
        scope: SingleSigSigningScope? = null,
    ): Either<List<InputSigningRefusal>, SigningResult.Success> = try {
        sign(psbt, account, trustWitnessUtxo, acceptNothingToSign, scope)
    } catch (e: Exception) {
        // Keep internal exception text out of the UI; the detail is in the debug log.
        AppLog.e(TAG, e) { "Exception during PSBT signing: ${e.message}" }
        Either.Left(emptyList())
    }

    private fun sign(
        psbt: Psbt,
        account: SeedAccount,
        trustWitnessUtxo: Boolean,
        acceptNothingToSign: Boolean,
        scope: SingleSigSigningScope?,
    ): Either<List<InputSigningRefusal>, SigningResult.Success> {
        // vaultovich's default policy refuses a segwit v0 input that lacks PSBT_IN_NON_WITNESS_UTXO:
        // without the previous transaction the *other* inputs' amounts, and so the fee, cannot be
        // verified (the BIP-143 fee attack, CVE-2020-14199). That attack needs two or more inputs
        // and two signing rounds; with a single input the one signature commits to the only amount
        // there is. Sparrow omits previous transactions for segwit wallets over QR, so demanding
        // them for single-input spends would refuse every ordinary transaction for no gain. Multi-
        // input spends need the caller's explicit [trustWitnessUtxo], which the UI grants only
        // after telling the user what it gives up.
        val policy = SignPolicy(trustWitnessUtxo = trustWitnessUtxo || psbt.inputs.size == 1)
        val keys = PsbtKeyResolver(psbt, account)

        var signedPsbt = psbt
        val signedInputs = mutableListOf<Int>()
        val alternativePathsUsed = mutableListOf<String>()
        val addressLookupInputIndices = mutableListOf<Int>()
        // Inputs we matched to this wallet but then declined to sign. Recorded only for a key the
        // seed gives, so a non-empty list means "yours, but refused" — never "not yours".
        val refusals = mutableListOf<InputSigningRefusal>()

        fun signWith(key: PsbtKeyResolver.ResolvedKey, index: Int, from: Psbt): Either<InputSigningRefusal, Psbt> {
            scope?.refusal(index, from.inputs[index], key.path, key.publicKey)?.let { return Either.Left(it) }
            return when (val signed = from.sign(key.privateKey, index, policy)) {
                is Either.Right -> Either.Right(signed.value.psbt)
                is Either.Left -> Either.Left(InputSigningRefusal.from(index, signed.value))
            }
        }

        psbt.inputs.forEachIndexed { index, input ->
            // An already-finalized input carries its final scriptSig/witness and needs nothing from
            // us. Without this skip, the address lookup would still match one of ours and
            // `Psbt.sign` would decline it as "already finalized" — which the UI would then report
            // as a partial signature on a transaction that is in fact complete.
            if (input.isFinalized) return@forEachIndexed
            // An input that spends a received silent payment (it carries PSBT_IN_SP_TWEAK) is not
            // this signer's, whatever the scope: only the wallet's spend key signs it, and
            // `signSingleSig`'s receive pre-stage has done so before calling this. Trying the key
            // the PSBT declares for it would end in a refusal, which withholds that signature. A
            // multisig wallet never gets here with one (`MultisigChangeValidator`).
            if (input.hasSilentPaymentTweak) return@forEachIndexed

            val declaredKey = keys.declared(input)
            val declared = declaredKey?.let { signWith(it, index, signedPsbt) }
            if (declared is Either.Right) {
                signedPsbt = declared.value
                signedInputs += index
                if (declaredKey.isAlternative) alternativePathsUsed += declaredKey.path.toString()
                return@forEachIndexed
            }

            // The declared key and the address's key can differ, so a refused declared key must
            // still fall through: a PSBT that declares the wrong path under our fingerprint is
            // exactly what the address lookup exists to rescue.
            val found = runCatching {
                keys.byAddress(input)?.let { signWith(it, index, signedPsbt.withDerivation(index, it, account.fingerprint)) }
            }.onFailure { AppLog.w(TAG, it) { "Address lookup failed for input $index" } }.getOrNull()
            if (found is Either.Right) {
                AppLog.w(TAG) { "Input $index signed via address lookup: the PSBT didn't declare its key" }
                signedPsbt = found.value
                signedInputs += index
                addressLookupInputIndices += index
                return@forEachIndexed
            }

            // Neither gave a signature. Report a reason only if a key was found and then declined,
            // preferring the address's, which describes the real output being spent.
            val refusal = (found as? Either.Left)?.value
                ?: (declared as? Either.Left)?.value
                // Asked last: a key declared at a path with the wrong coin type may still be the
                // wallet's own, which is found above
                ?: DeclaredKeys.onOtherNetwork(input, account)
                    ?.let { InputSigningRefusal.OtherNetwork(index, it.toString(), keyIsTestnet = !account.isTestnet) }
            AppLog.d(TAG) { "Input $index not signed: ${refusal ?: "no key"}" }
            refusal?.let(refusals::add)
        }

        AppLog.d(TAG) { "Signed ${signedInputs.size} of ${psbt.inputs.size} inputs" }
        // The policy above checks only the inputs we sign. An input of ours that the PSBT passes off
        // as someone else's is skipped as not ours while the fee shown trusts the amount it claims,
        // so a non-taproot signature in a multi-input transaction also needs every other input's
        // previous transaction (see FeeVerification). Such a refusal may name an input that is not
        // ours, but only when one of ours is signed or refused. "Sign Anyway" waives it too.
        if (!trustWitnessUtxo) {
            refusals += FeeVerification.missingPreviousTransactions(psbt, signedInputs, refusals)
            refusals.sortBy { it.inputIndex }
        }
        // No signature for a transaction that can never be valid (see TransactionValidity). "Sign
        // Anyway" cannot change that, so a pending previous-transaction refusal is not offered.
        if (signedInputs.isNotEmpty()) {
            TransactionValidity.invalidReason(psbt)?.let { reason ->
                AppLog.w(TAG) { "Withholding ${signedInputs.size} signature(s): $reason" }
                val invalid = signedInputs.map { InputSigningRefusal.Other(it, reason) }
                return Either.Left(
                    (refusals.filterNot { it is InputSigningRefusal.MissingPreviousTransaction } + invalid)
                        .sortedBy { it.inputIndex }
                )
            }
        }
        if (signedInputs.isEmpty() && acceptNothingToSign && refusals.all { it is InputSigningRefusal.OtherNetwork }) {
            return Either.Right(SigningResult.Success(psbt, refusals = refusals))
        }
        // A missing previous transaction is the one refusal the user may override. Until they do,
        // no signature may leave the device: a PSBT with some inputs signed is exactly the first
        // half of the two-round fee attack, so the attempt is reported as refused rather than as a
        // partial success. The override re-runs the whole attempt under the relaxed policy.
        if (signedInputs.isEmpty() || refusals.any { it is InputSigningRefusal.MissingPreviousTransaction }) {
            return Either.Left(refusals)
        }
        return Either.Right(SigningResult.Success(signedPsbt, alternativePathsUsed, addressLookupInputIndices, refusals))
    }

    /**
     * This PSBT with input [index] declaring [key], which it didn't (or not correctly), so that the
     * signed PSBT tells coordinators which key signed (BIP-174). A P2TR input gets the BIP-371 entry,
     * keyed by the x-only internal key, and that key's own field; coordinators go by those, and a
     * plain entry would mislead them.
     */
    private fun Psbt.withDerivation(index: Int, key: PsbtKeyResolver.ResolvedKey, fingerprint: Long): Psbt {
        val input = inputs[index]
        val declared = if (PsbtUtils.getInputScriptPubKey(input)?.let { Script.isPay2tr(it) } == true) {
            val internalKey = XonlyPublicKey(key.publicKey)
            val paths = input.taprootDerivationPaths +
                (internalKey to TaprootBip32DerivationPath(leaves = emptyList(), fingerprint, key.path))
            val declaredKey = input.taprootInternalKey ?: internalKey
            when (input) {
                is Input.WitnessInput.PartiallySignedWitnessInput ->
                    input.copy(taprootDerivationPaths = paths, taprootInternalKey = declaredKey)
                // With only its previous transaction, an input is read as this one whatever it spends
                is Input.NonWitnessInput.PartiallySignedNonWitnessInput ->
                    input.copy(taprootDerivationPaths = paths, taprootInternalKey = declaredKey)
                else -> null // As below
            }
        } else {
            val paths = input.derivationPaths + (key.publicKey to KeyPathWithMaster(fingerprint, key.path))
            when (input) {
                is Input.WitnessInput.PartiallySignedWitnessInput -> input.copy(derivationPaths = paths)
                is Input.NonWitnessInput.PartiallySignedNonWitnessInput -> input.copy(derivationPaths = paths)
                else -> null // Finalized, or with no output to have found the key by
            }
        }
        return if (declared == null) this else copy(inputs = inputs.toMutableList().also { it[index] = declared })
    }
}
