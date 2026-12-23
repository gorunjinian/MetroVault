package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.psbt.SigningError
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.SpSpendingError
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeed
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatch
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatcher
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.psbt.PsbtNetworkCheck
import com.gorunjinian.metrovault.domain.service.psbt.SingleSigSigningScope
import com.gorunjinian.metrovault.domain.service.psbt.TransactionValidity
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentReceiveSigner
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentSender
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.utils.Either

/**
 * Orchestrates PSBT signing for both single-sig and multi-sig wallets.
 *
 * Extracted from Wallet.kt to follow single responsibility principle.
 *
 * Signing strategy:
 * 1. For single-sig: Use loaded wallet state directly
 * 2. For multi-sig: Iterate through all local keys and sign with each, derived from its own seed at
 *    the cosigner path the registered setup lists for it
 */
class WalletSigningService(
    private val secureStorage: SecureStorage,
    private val bitcoinService: BitcoinService,
    private val multisigChangeValidator: MultisigChangeValidator
) {
    companion object {
        private const val TAG = "WalletSigningService"

        /**
         * A refusal for each input of [psbt] that needs a key of this seed on the network the wallet
         * at [account] isn't set to, when the wallet signs none of its inputs; empty otherwise.
         * Only what the PSBT declares is checked: the review has looked through the addresses, and
         * the signer finds no key for such an input either way.
         */
        internal fun otherNetworkRefusals(psbt: Psbt, account: SeedAccount): List<InputSigningRefusal> =
            PsbtNetworkCheck(account).otherNetworkKeys(psbt, searchAddresses = false).map {
                InputSigningRefusal.OtherNetwork(it.inputIndex, it.keyPath.toString(), keyIsTestnet = !account.isTestnet)
            }
    }

    /**
     * Signs a PSBT for a single-sig wallet: only inputs this wallet owns, with keys on its own
     * receive and change branches, in its own address type ([SingleSigSigningScope]). An input
     * that needs another key of the seed is refused with the key's path.
     *
     * @param trustWitnessUtxo The user's explicit override for a multi-input segwit v0 PSBT that
     *   omits its previous transactions; see [com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner].
     * @param messageSigning True only from Sign Message, for a BIP-322 message PSBT it has checked.
     *   Its signature cannot spend, and it signs with the key the request names, as a text request
     *   does, so it is not limited to this wallet's account.
     */
    fun signSingleSig(
        psbt: Psbt,
        account: SeedAccount,
        trustWitnessUtxo: Boolean = false,
        messageSigning: Boolean = false,
    ): SigningResult {
        // Before the silent-payment stages, which would refuse such a PSBT without saying why
        val otherNetwork = otherNetworkRefusals(psbt, account)
        if (otherNetwork.isNotEmpty()) {
            return SigningResult.Failure(SigningError.OTHER_NETWORK, InputSigningRefusal.describe(otherNetwork), otherNetwork)
        }

        // One scope for both stages: the silent-payment sender sums only keys the signer will use.
        // A BIP-322 message request may name any key of the seed: its signature can't spend.
        val scope = account.scope.takeUnless { messageSigning }

        // Silent-payments send pre-stage: if the PSBT pays to one or more sp1q… recipients, derive
        // the real taproot outputs from our input keys and splice them in before signing. The
        // output scripts are committed to in every input's sighash, so this must run first.
        // Single-sig only: with several signers it needs every cosigner's input keys.
        val resolved = when (val result = SilentPaymentSender.resolve(psbt, account, scope)) {
            is Either.Left -> return silentPaymentFailure(result.value.message)
            is Either.Right -> result.value
        }

        // Silent-payments receive pre-stage: if the PSBT spends a received SP output (carries
        // PSBT_IN_SP_TWEAK), sign those inputs with d = b_spend + tweak. Runs before the normal
        // signer, which then handles any remaining (non-SP) inputs in a mixed transaction.
        val spendsReceived = SilentPaymentReceiveSigner.hasSilentPaymentTweaks(resolved)
        val received = if (!spendsReceived) resolved else {
            val spendKey = account.spendKey ?: return silentPaymentFailure(SpSpendingError.NotSilentPaymentWallet.message)
            // These signatures leave the device even when PsbtSigner signs nothing after them, so they
            // need the check PsbtSigner applies to its own: none for a transaction that can never be valid.
            TransactionValidity.invalidReason(resolved)?.let { return silentPaymentFailure("Could not be signed: $it") }
            when (val result = SilentPaymentReceiveSigner.signTweakedInputs(resolved, spendKey)) {
                is Either.Left -> return silentPaymentFailure(result.value.message)
                is Either.Right -> result.value
            }
        }

        // Once the SP inputs are signed, the normal signer finding nothing else of ours (a pure
        // silent-payment spend), or only inputs for the other network, is a success, which it
        // reports explicitly. Anything it does not report as one fails the whole attempt and holds
        // back the SP signatures too: any other refusal (a missing previous transaction above all),
        // and also an empty refusal list, which is what an exception gives.
        return when (val signed = PsbtSigner.signPsbt(received, account, trustWitnessUtxo, acceptNothingToSign = spendsReceived, scope)) {
            is Either.Right -> signed.value
            is Either.Left -> SigningResult.Failure(SigningError.SIGNING_FAILED, describeSigningFailure(signed.value), signed.value)
        }
    }

    private fun silentPaymentFailure(message: String): SigningResult.Failure {
        AppLog.w(TAG) { "Silent payment signing rejected: $message" }
        return SigningResult.Failure(SigningError.SILENT_PAYMENT_REJECTED, message)
    }

    /**
     * Build the user-facing message for a failed signing attempt.
     *
     * A refusal is only ever recorded for an input we matched to this wallet, so its presence flips
     * the meaning of the failure entirely: not "this isn't your transaction" but "this is yours and
     * MetroVault would not sign it". The refusal text says which inputs and why, and carries that
     * meaning on its own; a preamble restating it only pushed the reason further down the card.
     */
    private fun describeSigningFailure(refusals: List<InputSigningRefusal>): String =
        if (refusals.isEmpty()) "Failed to sign PSBT. The transaction may not contain inputs for this wallet."
        else InputSigningRefusal.describe(refusals)

    /**
     * Signs a PSBT for a multi-sig wallet.
     * Iterates through all local keys and signs with each, then with [cosignerSeed] if given.
     * The signatures are returned only when every input they sign spends from this wallet
     * ([MultisigChangeValidator.signedForeignInput]).
     *
     * Each saved key signs as the cosigner the setup lists for it: derived at that cosigner's path,
     * on that path's network. Never with a single-sig wallet of the same seed that happens to be
     * loaded: that wallet's account and network are its own, and with a network other than this
     * wallet's the key would not find this wallet's own inputs.
     *
     * @param metadata The wallet metadata
     * @param isDecoyMode Whether we're in decoy mode
     * @param getSessionKeySeed Function to get session seed for a key (for passphrase wallets)
     * @param trustWitnessUtxo The user's explicit override for a multi-input segwit v0 PSBT that
     *   omits its previous transactions; see [com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner]
     * @param cosignerSeed The seed of one of the wallet's external cosigners, scanned for this
     *   signing. Nothing is signed unless it proves to be one ([CosignerSeedMatcher]).
     */
    fun signMultiSig(
        psbt: Psbt,
        metadata: WalletMetadata,
        isDecoyMode: Boolean,
        getSessionKeySeed: (String) -> String?,
        trustWitnessUtxo: Boolean = false,
        cosignerSeed: CosignerSeed? = null,
    ): SigningResult {
        val keyIds = metadata.keyIds
        AppLog.d(TAG) { "Multisig signing: ${keyIds.size} local key(s), external seed: ${cosignerSeed != null}" }

        val config = metadata.multisigConfig
        if (config == null) {
            AppLog.e(TAG) { "No multisigConfig found" }
            return SigningResult.Failure(
                SigningError.INVALID_MULTISIG_CONFIG,
                "Multisig configuration is missing. Re-import the wallet descriptor."
            )
        }

        // Checked before any saved key signs, so a wrong seed never yields a partial signature
        val externalKey = cosignerSeed?.let { seed ->
            when (val match = CosignerSeedMatcher.match(seed.words, seed.passphrase, config.externalCosigners)) {
                is CosignerSeedMatch.Found -> match.key
                is CosignerSeedMatch.WrongKey -> return SigningResult.Failure(
                    SigningError.SEED_KEY_MISMATCH,
                    "That seed is key ${match.cosigner.fingerprint.uppercase()}, but it doesn't give the " +
                        "public key this wallet's setup lists for it at m/${match.cosigner.derivationPath.removePrefix("m/")}. " +
                        "Check the setup with your coordinator."
                )
                is CosignerSeedMatch.NotACosigner -> return SigningResult.Failure(
                    SigningError.SEED_NOT_A_COSIGNER,
                    "That seed's fingerprint is ${match.fingerprint.uppercase()}. " +
                        expectedCosigners(config.externalCosigners)
                )
            }
        }

        if (keyIds.isEmpty() && externalKey == null) {
            AppLog.e(TAG) { "No keyIds found for multisig wallet" }
            return SigningResult.Failure(
                SigningError.NO_LOCAL_KEYS,
                "This multisig wallet has no local signing keys. Import a key that matches one of the cosigner fingerprints."
            )
        }

        var signedPsbt = psbt
        val signatures = mutableListOf<SigningResult.Success>()
        val failedKeys = mutableListOf<String>()
        // Deduplicated across keys: each local key runs over the whole PSBT, so an input this
        // wallet refuses would otherwise be reported once per key.
        val allRefusals = LinkedHashMap<String, InputSigningRefusal>()

        /** Takes one key's signatures into the PSBT the next key signs. */
        fun take(result: Either<List<InputSigningRefusal>, SigningResult.Success>) {
            val refusals = when (result) {
                is Either.Right -> {
                    signedPsbt = result.value.psbt
                    signatures += result.value
                    result.value.refusals
                }
                // This key signed nothing. Keep its refusals: if no key signs anything, they are
                // the only way the failure message can say *why* rather than "not your inputs".
                is Either.Left -> result.value
            }
            refusals.forEach { allRefusals["${it.inputIndex}:${it::class.simpleName}"] = it }
        }

        for (keyId in keyIds) {
            AppLog.d(TAG) { "Processing local key" }
            val key = secureStorage.loadWalletKey(keyId, isDecoyMode)
            if (key == null) {
                AppLog.e(TAG) { "Failed to load WalletKey" }
                failedKeys.add(keyId)
                continue
            }

            take(signWithSavedKey(signedPsbt, key, config, getSessionKeySeed(keyId), trustWitnessUtxo))
        }
        externalKey?.let { take(it.sign(signedPsbt, trustWitnessUtxo)) }
        AppLog.d(TAG) { "Multisig signing: ${signatures.size} of ${keyIds.size + listOfNotNull(externalKey).size} keys signed" }

        val refusals = allRefusals.values.toList()
        if (signatures.isEmpty()) {
            val errorMsg = when {
                failedKeys.isNotEmpty() ->
                    "Failed to load ${failedKeys.size} key(s). Ensure the wallet is properly loaded."
                refusals.isNotEmpty() -> describeSigningFailure(refusals)
                else -> "No inputs could be signed. The PSBT may not contain inputs for your keys."
            }
            return SigningResult.Failure(SigningError.SIGNING_FAILED, errorMsg, refusals)
        }
        // Each key signed every input it found a key for, at any declared path and by address
        // lookup; keep the signatures only if all of them are on this wallet's own inputs
        multisigChangeValidator.signedForeignInput(psbt, signedPsbt, config)?.let { index ->
            return SigningResult.Failure(
                SigningError.INPUT_NOT_IN_WALLET,
                "Input #$index doesn't spend from this multisig wallet, but one of your keys " +
                    "would sign it. Signing refused."
            )
        }
        return SigningResult.Success(
            signedPsbt,
            signatures.flatMap { it.alternativePathsUsed },
            signatures.flatMap { it.addressLookupInputIndices }.distinct().sorted(),
            refusals,
        )
    }

    /** Which fingerprints a cosigner seed should have, for a seed that has none of them. */
    private fun expectedCosigners(cosigners: List<CosignerInfo>): String {
        val fingerprints = cosigners.map { it.fingerprint.uppercase() }
        return when (fingerprints.size) {
            0 -> "This wallet signs with no key scanned at signing time."
            1 -> "This wallet expects ${fingerprints.first()}."
            else -> "This wallet expects one of ${fingerprints.joinToString(", ")}."
        }
    }

    /**
     * Signs with a saved [key], derived at the path the setup lists for its cosigner. The seed is the
     * session's when a passphrase was entered for the key. Session seeds are kept per key, so this
     * is the seed a loaded wallet of the same key holds too.
     */
    private fun signWithSavedKey(
        psbt: Psbt,
        key: WalletKeys,
        config: MultisigConfig,
        sessionSeed: String?,
        trustWitnessUtxo: Boolean,
    ): Either<List<InputSigningRefusal>, SigningResult.Success> {
        val path = config.cosigners.find { it.fingerprint.equals(key.fingerprint, ignoreCase = true) }
            ?.derivationPath?.let { if (it.startsWith("m/")) it else "m/$it" }
        val keys = path?.let { bitcoinService.createWalletFromSeed(sessionSeed ?: key.bip39Seed, it) }
        if (path == null || keys == null) {
            AppLog.e(TAG) { "No cosigner of the setup, or no key at its path, for a saved key" }
            return Either.Left(emptyList())
        }
        return PsbtSigner.signPsbt(psbt, SeedAccount(keys.masterPrivateKey, path, keys.accountPrivateKey), trustWitnessUtxo)
    }
}
