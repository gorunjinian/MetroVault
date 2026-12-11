package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.vaultovich.*
import com.gorunjinian.vaultovich.utils.Either
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.SigningResult
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils

/**
 * Handles PSBT signing operations.
 */
internal object PsbtSigner {
    private const val TAG = "PsbtSigner"

    /**
     * Signs a PSBT using BIP-174 compliant approach with path-agnostic fallback:
     * 1. First tries to use derivation path metadata from the PSBT (fast, reliable)
     * 2. If fingerprint matches but pubkey doesn't, tries standard alternative paths
     * 3. Falls back to address scanning if no metadata available
     *
     * @param psbtBase64 Base64 encoded PSBT
     * @param masterPrivateKey Master private key for full path derivation (BIP-174)
     * @param accountPrivateKey Account-level private key for fallback address scanning
     * @param scriptType Script type for address generation in fallback
     * @param isTestnet Whether this is a testnet wallet
     * @param trustWitnessUtxo Sign segwit v0 inputs that carry only PSBT_IN_WITNESS_UTXO even when
     *   the transaction has several inputs. Off by default; see [signParsedPsbt].
     * @param acceptNothingToSign See [signParsedPsbt]
     * @param scope See [signParsedPsbt]
     * @return the signed PSBT and diagnostics, or the per-input refusals that prevented signing
     *   (empty when the PSBT could not be parsed or signing failed, and when nothing in it was ours
     *   unless [acceptNothingToSign])
     */
    fun signPsbt(
        psbtBase64: String,
        masterPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        accountPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        scriptType: ScriptType,
        isTestnet: Boolean = false,
        accountPath: KeyPath,
        trustWitnessUtxo: Boolean = false,
        acceptNothingToSign: Boolean = false,
        scope: SingleSigSigningScope? = null,
    ): Either<List<InputSigningRefusal>, SigningResult> {
        return try {
            val psbtBytes = android.util.Base64.decode(psbtBase64, android.util.Base64.NO_WRAP)

            // Try parsing, with fallback to stripped xpubs
            val psbt = when (val psbtResult = Psbt.read(psbtBytes)) {
                is Either.Right -> psbtResult.value
                is Either.Left -> {
                    // Retry with stripped global xpubs
                    val strippedBytes = PsbtUtils.stripGlobalXpubs(psbtBytes)
                        ?: return Either.Left(emptyList())
                    when (val retryResult = Psbt.read(strippedBytes)) {
                        is Either.Right -> retryResult.value
                        is Either.Left -> return Either.Left(emptyList())
                    }
                }
            }

            signParsedPsbt(
                psbt, masterPrivateKey, accountPrivateKey, scriptType, isTestnet, accountPath, trustWitnessUtxo,
                acceptNothingToSign, scope
            ).map { signed ->
                val signedBytes = Psbt.write(signed.psbt).toByteArray()
                SigningResult(
                    signedPsbt = android.util.Base64.encodeToString(signedBytes, android.util.Base64.NO_WRAP),
                    usedAlternativePath = signed.alternativePathsUsed.isNotEmpty(),
                    alternativePathsUsed = signed.alternativePathsUsed,
                    usedAddressLookupFallback = signed.addressLookupInputIndices.isNotEmpty(),
                    addressLookupInputIndices = signed.addressLookupInputIndices,
                    // Carried on the success path too: a partially-signed PSBT otherwise looks
                    // like a clean success while silently omitting an input.
                    refusals = signed.refusals,
                )
            }
        } catch (e: Exception) {
            // Keep internal exception text out of the UI; the detail is in the debug log.
            AppLog.e(TAG, e) { "Exception during PSBT signing: ${e.message}" }
            Either.Left(emptyList())
        }
    }

    /** What [signParsedPsbt] produces: the signed psbt plus the diagnostics [SigningResult] surfaces. */
    internal data class ParsedSigningResult(
        val psbt: Psbt,
        val alternativePathsUsed: List<String>,
        val addressLookupInputIndices: List<Int>,
        val refusals: List<InputSigningRefusal>,
    )

    /**
     * The per-input signing loop over an already-parsed PSBT. Kept separate from [signPsbt] so
     * it can be exercised directly: `android.util.Base64` is stubbed out under unit tests.
     *
     * @param trustWitnessUtxo the user's explicit override for a multi-input transaction whose
     *   segwit v0 inputs omit their previous transactions; see the policy note in the body.
     * @param acceptNothingToSign Return [psbt] unchanged, as a success, when none of its inputs is
     *   this wallet's to sign or to refuse. For a caller that has signed inputs itself (the
     *   silent-payment pre-stage): "nothing else to sign" is then a result, which an empty refusal
     *   list, also what a parse failure or an exception gives, cannot tell apart.
     * @param scope Which inputs this session may sign, and with which keys. Every key resolved for
     *   an input is checked against it before that input is signed; an input it declines is
     *   refused with its reason, and the others are still signed. An input that spends a received
     *   silent payment is skipped, as the receive pre-stage signs it. A single-sig wallet passes its
     *   own (`WalletSigningService.signSingleSig`). Null signs with any key the resolution finds:
     *   a multisig wallet's inputs are checked by `MultisigChangeValidator` before and after
     *   signing, and Sign Message signs with the key a message request names.
     * @return the signed psbt and diagnostics, or the refusals recorded for inputs that matched
     *   this wallet — when no input was signed, or when a refusal is one the user may override, in
     *   which case any signatures already produced are withheld as well.
     */
    internal fun signParsedPsbt(
        psbt: Psbt,
        masterPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        accountPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        scriptType: ScriptType,
        isTestnet: Boolean,
        accountPath: KeyPath,
        trustWitnessUtxo: Boolean = false,
        acceptNothingToSign: Boolean = false,
        scope: SingleSigSigningScope? = null,
    ): Either<List<InputSigningRefusal>, ParsedSigningResult> {
        // Compute wallet fingerprint for BIP-174 matching
        val walletFingerprint = BitcoinUtils.computeFingerprintLong(masterPrivateKey.publicKey)

        // vaultovich's default policy refuses a segwit v0 input that lacks PSBT_IN_NON_WITNESS_UTXO:
        // without the previous transaction the *other* inputs' amounts, and so the fee, cannot be
        // verified (the BIP-143 fee attack, CVE-2020-14199). That attack needs two or more inputs
        // and two signing rounds; with a single input the one signature commits to the only amount
        // there is. Sparrow omits previous transactions for segwit wallets over QR, so demanding
        // them for single-input spends would refuse every ordinary transaction for no gain. Multi-
        // input spends need the caller's explicit [trustWitnessUtxo], which the UI grants only
        // after telling the user what it gives up.
        val policy = SignPolicy(trustWitnessUtxo = trustWitnessUtxo || psbt.inputs.size == 1)

        // Build address lookup for fallback (lazy - only used if BIP-174 fails)
        val addressToKeyInfo by lazy {
            PsbtKeyResolver.buildAddressLookup(accountPrivateKey, scriptType)
        }

        var signedPsbt = psbt
        var signedCount = 0
        val alternativePathsUsed = mutableListOf<String>()  // Track when alternative paths are used (Stage 2)
        val addressLookupInputIndices = mutableListOf<Int>()  // Track when Stage 3 fallback was used
        // Inputs we matched to this wallet but then declined to sign. Recorded only when key
        // resolution succeeded, so a non-empty list means "yours, but refused" — never "not yours".
        val refusals = mutableListOf<InputSigningRefusal>()
        val signedInputs = mutableListOf<Int>()  // For the whole-transaction amount check below

        AppLog.d(TAG) { "Signing PSBT with ${psbt.inputs.size} inputs" }

        psbt.inputs.forEachIndexed { index, input ->
            // An already-finalized input carries its final scriptSig/witness and needs nothing from
            // us. Without this skip, Stage 3 would still match one of ours by scriptPubKey and
            // `Psbt.sign` would decline it as "already finalized" — which the UI would then report
            // as a partial signature on a transaction that is in fact complete.
            if (input.isFinalized) {
                AppLog.d(TAG) { "Input $index already finalized, skipping" }
                return@forEachIndexed
            }
            if (scope?.isReceivedSilentPayment(input) == true) {
                AppLog.d(TAG) { "Input $index spends a received silent payment, signed before this stage" }
                return@forEachIndexed
            }
            AppLog.d(TAG) { "Processing input $index, derivationPaths: ${input.derivationPaths.size}, taprootPaths: ${input.taprootDerivationPaths.size}" }
            // Try BIP-174 derivation path first (with path-agnostic fallback)
            val signResult = trySignWithDerivationPath(
                signedPsbt, index, input, masterPrivateKey, walletFingerprint, isTestnet, policy, scope
            )
            if (signResult is SignAttempt.Signed) {
                signedPsbt = signResult.psbt
                signedCount++
                signedInputs += index
                if (signResult.alternativePath != null) {
                    AppLog.d(TAG) { "Input $index signed via alternative path" }
                    alternativePathsUsed.add(signResult.alternativePath)
                } else {
                    AppLog.d(TAG) { "Input $index signed via BIP-174" }
                }
            } else {
                // Stage 1 resolves by the PSBT's declared derivation metadata; Stage 3 resolves
                // by scriptPubKey against our own addresses. Those can land on *different* keys,
                // so a Stage 1 refusal must still fall through — a PSBT that declares the wrong
                // path under our fingerprint is exactly what Stage 3 exists to rescue.
                AppLog.d(TAG) { "Input $index not signed via BIP-174, trying address lookup" }
                val fallback = signInputWithAddressLookup(
                    signedPsbt, index, input, accountPrivateKey, addressToKeyInfo,
                    accountPath, walletFingerprint, policy, scope,
                )
                when {
                    fallback is SignAttempt.Signed -> {
                        signedPsbt = fallback.psbt
                        signedCount++
                        signedInputs += index
                        addressLookupInputIndices.add(index)
                        AppLog.w(TAG) {
                            "Input $index signed via address lookup (Stage 3 fallback) — " +
                                "PSBT did not declare this input via PSBT_IN_BIP32_DERIVATION with a matching fingerprint"
                        }
                    }
                    // Neither stage produced a signature. Report a reason only if some stage
                    // actually resolved a key and then declined — prefer Stage 3's, which was
                    // reached via the scriptPubKey and so describes the real output being spent.
                    else -> {
                        val refusal = (fallback as? SignAttempt.Refused)?.refusal
                            ?: (signResult as? SignAttempt.Refused)?.refusal
                        if (refusal != null) {
                            AppLog.w(TAG) { "Input $index refused: $refusal" }
                            refusals.add(refusal)
                        } else {
                            AppLog.d(TAG) { "Input $index: no signature possible" }
                        }
                    }
                }
            }
        }

        AppLog.d(TAG) { "Signed $signedCount of ${psbt.inputs.size} inputs" }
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
        if (signedCount > 0) {
            TransactionValidity.invalidReason(psbt)?.let { reason ->
                AppLog.w(TAG) { "Withholding $signedCount signature(s): $reason" }
                val invalid = signedInputs.map { InputSigningRefusal.Other(it, reason) }
                return Either.Left(
                    (refusals.filterNot { it is InputSigningRefusal.MissingPreviousTransaction } + invalid)
                        .sortedBy { it.inputIndex }
                )
            }
        }
        // A missing previous transaction is the one refusal the user may override. Until they do,
        // no signature may leave the device: a PSBT with some inputs signed is exactly the first
        // half of the two-round fee attack, so the attempt is reported as refused rather than as a
        // partial success. The override re-runs the whole attempt under the relaxed policy.
        val heldBack = refusals.any { it is InputSigningRefusal.MissingPreviousTransaction }
        if (signedCount == 0 && refusals.isEmpty() && acceptNothingToSign) {
            AppLog.d(TAG) { "Nothing of this wallet's to sign" }
            return Either.Right(ParsedSigningResult(psbt, emptyList(), emptyList(), emptyList()))
        }
        if (signedCount == 0 || heldBack) {
            if (heldBack && signedCount > 0) {
                AppLog.w(TAG) { "Withholding $signedCount signature(s): previous transactions missing" }
            }
            return Either.Left(refusals)
        }

        return Either.Right(
            ParsedSigningResult(
                psbt = signedPsbt,
                alternativePathsUsed = alternativePathsUsed,
                addressLookupInputIndices = addressLookupInputIndices,
                refusals = refusals,
            )
        )
    }

    /** True for the three finalized [Input] subtypes: nothing further can or should be signed. */
    private val Input.isFinalized: Boolean
        get() = this is Input.FinalizedInputWithoutUtxo ||
            this is Input.WitnessInput.FinalizedWitnessInput ||
            this is Input.NonWitnessInput.FinalizedNonWitnessInput

    /**
     * Attempts to sign an input using BIP-174 derivation path metadata.
     * If fingerprint matches but derived pubkey doesn't match, tries alternative standard paths.
     *
     * @return [SignAttempt.NotOurs] when no key could be resolved, [SignAttempt.Refused] when a key
     *         was resolved but signing was declined (by [scope], or by the library), otherwise the
     *         signed psbt. The alternative path is non-null only when one was used.
     */
    private fun trySignWithDerivationPath(
        psbt: Psbt,
        inputIndex: Int,
        input: Input,
        masterPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        walletFingerprint: Long,
        isTestnet: Boolean,
        policy: SignPolicy,
        scope: SingleSigSigningScope?,
    ): SignAttempt {
        val resolved = PsbtKeyResolver.resolveFromDerivationPaths(
            input, masterPrivateKey, walletFingerprint, isTestnet
        ) ?: return SignAttempt.NotOurs
        if (resolved.alternativePath != null) {
            AppLog.d(TAG) { "  Input $inputIndex resolved via alternative path" }
        }
        if (scope != null) {
            val keyPath = checkNotNull(resolved.keyPath) { "resolveFromDerivationPaths sets the key path" }
            scope.refusal(inputIndex, input, keyPath, resolved.publicKey)?.let { return SignAttempt.Refused(it) }
        }
        return when (val signed = psbt.sign(resolved.privateKey, inputIndex, policy)) {
            is Either.Right -> SignAttempt.Signed(signed.value.psbt, resolved.alternativePath)
            is Either.Left -> SignAttempt.Refused(InputSigningRefusal.from(inputIndex, signed.value))
        }
    }

    /** Outcome of trying to sign one input. */
    private sealed class SignAttempt {
        /** No key for this input could be resolved — the input is not ours. */
        data object NotOurs : SignAttempt()

        /** A key was resolved, but signing was declined. This is what the user needs told. */
        data class Refused(val refusal: InputSigningRefusal) : SignAttempt()

        data class Signed(val psbt: Psbt, val alternativePath: String? = null) : SignAttempt()
    }

    /**
     * Signs an input using address lookup fallback (Stage 3).
     *
     * When the incoming PSBT does not declare an input's key via
     * PSBT_IN_BIP32_DERIVATION (or the fingerprint doesn't match), this
     * method falls back to deriving addresses from the wallet's own seed
     * and matching by scriptPubKey. Before signing, it writes the full
     * (fingerprint, derivation path) entry back into the input's
     * derivationPaths map so the resulting signed PSBT carries correct
     * provenance for downstream tools (BIP-174 §4.1.1). Without this,
     * coordinators and multisig aggregators cannot verify which key
     * produced the signature.
     *
     * @param accountPath The wallet's account-level derivation path
     *   (e.g. m/84'/0'/0'), used to build the full per-input path.
     * @param walletFingerprint The wallet's computed master fingerprint,
     *   used in the written-back KeyPathWithMaster entry.
     * @param policy The signing policy in force for this attempt.
     * @param scope Checked against the key found, as for a declared one.
     */
    private fun signInputWithAddressLookup(
        psbt: Psbt,
        inputIndex: Int,
        input: Input,
        accountPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        addressLookup: Map<ByteVector, AddressKeyInfo>,
        accountPath: KeyPath,
        walletFingerprint: Long,
        policy: SignPolicy,
        scope: SingleSigSigningScope?,
    ): SignAttempt {
        return try {
            val (resolved, keyInfo) = PsbtKeyResolver.resolveFromAddressLookup(
                input, accountPrivateKey, addressLookup
            ) ?: return SignAttempt.NotOurs
            val signingPrivateKey = resolved.privateKey

            // Build the full derivation path for the signed key so we can
            // write it back into PSBT_IN_BIP32_DERIVATION. The account path
            // is m/84'/0'/0' (or equivalent for the script type); we append
            // the change/address indices from the address-lookup match.
            val fullPath = KeyPath(
                accountPath.path + listOf(keyInfo.changeIndex, keyInfo.addressIndex)
            )
            scope?.refusal(inputIndex, input, fullPath, keyInfo.publicKey)?.let { return SignAttempt.Refused(it) }

            // Splice the derivation entry into the input BEFORE calling
            // Psbt.sign() so that (a) downstream tools can verify signing
            // provenance and (b) Psbt.sign itself sees a well-formed input.
            val inputWithDerivation = addDerivationToInput(input, keyInfo.publicKey, walletFingerprint, fullPath)
            val psbtWithDerivation = if (inputWithDerivation !== input) {
                val updatedInputs = psbt.inputs.toMutableList()
                updatedInputs[inputIndex] = inputWithDerivation
                psbt.copy(inputs = updatedInputs)
            } else {
                psbt
            }

            when (val signed = psbtWithDerivation.sign(signingPrivateKey, inputIndex, policy)) {
                is Either.Right -> SignAttempt.Signed(signed.value.psbt)
                is Either.Left -> SignAttempt.Refused(InputSigningRefusal.from(inputIndex, signed.value))
            }
        } catch (e: Exception) {
            AppLog.w(TAG, e) { "signInputWithAddressLookup: exception" }
            SignAttempt.NotOurs
        }
    }

    /**
     * Splices a derivation entry into an input so the signed PSBT carries provenance.
     *
     * P2TR inputs get a BIP-371 `PSBT_IN_TAP_BIP32_DERIVATION` entry keyed by the x-only
     * internal key; everything else gets the BIP-174 `PSBT_IN_BIP32_DERIVATION` entry keyed by
     * the compressed pubkey. Writing the plain BIP32 entry on a taproot input would be misleading
     * — coordinators key taproot provenance off the x-only field.
     *
     * Because [Input] is a sealed hierarchy with three un-finalized subtypes
     * (each of which stores its own derivation maps), we need a `when` over
     * the subclasses to call the correct `.copy()`. Finalized inputs cannot
     * accept new derivations and are returned unchanged — [signParsedPsbt]
     * skips them before Stage 3 runs, so the finalized branches are
     * unreachable but kept for totality.
     */
    private fun addDerivationToInput(
        input: Input,
        publicKey: PublicKey,
        walletFingerprint: Long,
        fullPath: KeyPath,
    ): Input {
        val isTaproot = PsbtUtils.getInputScriptPubKey(input)?.let { Script.isPay2tr(it) } == true

        if (isTaproot) {
            val taprootDerivation = TaprootBip32DerivationPath(
                leaves = emptyList(),  // key-path spend: no tapleaf commits to this key
                masterKeyFingerprint = walletFingerprint,
                keyPath = fullPath,
            )
            val internalKey = XonlyPublicKey(publicKey)
            val mergedTaprootPaths =
                input.taprootDerivationPaths + (internalKey to taprootDerivation)
            // Taproot is segwit v1, so a P2TR scriptPubKey always arrives as a witness input; the
            // other un-finalized subtypes don't even carry a taprootDerivationPaths field.
            return when (input) {
                is Input.WitnessInput.PartiallySignedWitnessInput ->
                    input.copy(
                        taprootDerivationPaths = mergedTaprootPaths,
                        // We no longer *require* PSBT_IN_TAP_INTERNAL_KEY to sign, but the signed
                        // PSBT should still carry it so downstream tools have full provenance.
                        taprootInternalKey = input.taprootInternalKey ?: internalKey,
                    )
                else -> {
                    AppLog.w(TAG) { "addDerivationToInput: cannot add taproot derivation to ${input::class.simpleName}" }
                    input
                }
            }
        }

        val mergedPaths = input.derivationPaths + (publicKey to KeyPathWithMaster(walletFingerprint, fullPath))
        return when (input) {
            is Input.WitnessInput.PartiallySignedWitnessInput ->
                input.copy(derivationPaths = mergedPaths)
            is Input.NonWitnessInput.PartiallySignedNonWitnessInput ->
                input.copy(derivationPaths = mergedPaths)
            is Input.PartiallySignedInputWithoutUtxo ->
                input.copy(derivationPaths = mergedPaths)
            else -> {
                AppLog.w(TAG) { "addDerivationToInput: cannot add derivation to finalized input ${input::class.simpleName}" }
                input
            }
        }
    }

}
