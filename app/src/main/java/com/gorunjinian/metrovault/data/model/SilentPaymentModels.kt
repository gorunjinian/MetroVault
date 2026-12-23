package com.gorunjinian.metrovault.data.model

import com.gorunjinian.vaultovich.PublicKey

/**
 * A silent-payment recipient declared in a PSBT output (`PSBT_OUT_SP_V0_INFO`).
 *
 * @param scanPubKey the recipient's `B_scan`.
 * @param spendPubKey the recipient's `B_spend` (already includes any label tweak for labelled addresses).
 * @param address the nominal `sp1q…` / `tsp1q…` address the user is paying.
 * @param kIndex the per-scan-key output index used when deriving this output's taproot key.
 */
data class SilentPaymentRecipient(
    val scanPubKey: PublicKey,
    val spendPubKey: PublicKey,
    val address: String,
    val kIndex: Int,
)

/**
 * The resolution of one silent-payment output: the nominal `sp1q…` recipient and the actual
 * on-chain `bc1p…` / `tb1p…` taproot address it derives to. Surfaced to the confirmation UI so the
 * user can consent to the address they're committing to before signing.
 */
data class SilentPaymentResolution(
    val outputIndex: Int,
    val recipient: SilentPaymentRecipient,
    val derivedOutputAddress: String,
)

/**
 * Typed failures when resolving a silent-payment send. Each maps to a clear, user-facing reason
 * the PSBT cannot be safely signed as an SP send.
 */
sealed class SilentPaymentError {
    abstract val message: String

    /** The PSBT declares SP recipients but no input is eligible to derive a shared secret. */
    data object NoEligibleInputs : SilentPaymentError() {
        override val message = "No silent-payment-eligible inputs in this transaction."
    }

    /** An input uses SIGHASH_ANYONECANPAY, which would let the input set change after signing. */
    data object SighashAnyoneCanPayForbidden : SilentPaymentError() {
        override val message = "Silent payments cannot be signed with SIGHASH_ANYONECANPAY."
    }

    /** An input spends a SegWit v>1 output, which is ineligible for silent payments. */
    data class UnsupportedSegwitVersion(val version: Int) : SilentPaymentError() {
        override val message = "An input spends an unsupported SegWit v$version output."
    }

    /** The sum of the eligible input private keys is zero (mod n). */
    data object PrivateKeySumIsZero : SilentPaymentError() {
        override val message = "The summed input private key is invalid for this silent payment."
    }

    /** The derived `input_hash` is an invalid scalar (zero or ≥ curve order). */
    data object InvalidInputHash : SilentPaymentError() {
        override val message = "The silent payment input hash is invalid."
    }

    /** A derived per-output tweak `t_k` is an invalid scalar. */
    data object InvalidTweak : SilentPaymentError() {
        override val message = "A derived silent payment output tweak is invalid."
    }

    /** More than K_MAX recipients share a single scan key. */
    data object GroupExceedsKMax : SilentPaymentError() {
        override val message = "Too many silent payment recipients share one scan key."
    }

    /** No private key could be resolved for an SP-eligible input. */
    data class MissingPrivateKey(val outpoint: String) : SilentPaymentError() {
        override val message = "Could not resolve the signing key for input $outpoint."
    }

    /**
     * SP-eligible inputs whose keys come from this wallet's seed but that the open wallet doesn't
     * sign: another account or address type, or its own key in a script it doesn't make. The
     * refusals are the signer's ([InputSigningRefusal.OutsideWallet],
     * [InputSigningRefusal.NotWalletScript]), from the same `SingleSigSigningScope`. The outputs
     * are derived from the keys of every eligible input together, so the whole payment is refused,
     * rather than derived from keys the signer then refuses to use.
     */
    data class InputsOutsideWallet(val refusals: List<InputSigningRefusal>) : SilentPaymentError() {
        override val message: String
            get() = InputSigningRefusal.describe(refusals) + "\n\nA silent payment's outputs are " +
                "worked out from the keys of all its inputs together, so MetroVault sends one only " +
                "when every input is this wallet's own coin, and refused this one as a whole."
    }

    /**
     * An input doesn't prove the output it spends: no UTXO data, or, in a transaction with several
     * inputs that are not all taproot, no previous transaction whose txid is its outpoint's.
     * Receivers derive the output from the scripts the inputs really spend, so an output derived
     * from a script the PSBT merely declares could be one they never find.
     */
    data class InputScriptUnproven(val outpoint: String) : SilentPaymentError() {
        override val message = "Input $outpoint doesn't include the previous transaction it spends. A " +
            "silent payment's outputs are worked out from the scripts of all its inputs, so each " +
            "must be proven. Re-export the PSBT with non-witness UTXOs included."
    }

    /**
     * An input this wallet does not sign and add to the sum: finalized already, of a kind it has no
     * key for, or with a script that only looks like a standard one (BIP-352 receivers skip it).
     * MetroVault sends a silent payment only as the sole signer.
     */
    data class InputNotOurs(val outpoint: String) : SilentPaymentError() {
        override val message = "Input $outpoint is already finalized, has a non-standard script, or is " +
            "not one this wallet signs. A silent payment can only spend this wallet's own coins."
    }

    /** BIP-374 DLEQ proof generation failed (statistically negligible for honest inputs). */
    data object ProofGenerationFailed : SilentPaymentError() {
        override val message = "Could not generate the silent payment ownership proof."
    }

    /** An input's `PSBT_IN_SP_TWEAK` does not derive the input's taproot output key. */
    data class TweakMismatch(val outpoint: String) : SilentPaymentError() {
        override val message = "The silent payment tweak for input $outpoint does not match its output key."
    }

    /**
     * The key resolved for an SP-eligible input is not the key its script commits to. A shared
     * secret derived from it would produce outputs the receiver can never find.
     */
    data class KeyDoesNotMatchInput(val outpoint: String?) : SilentPaymentError() {
        override val message = if (outpoint != null) {
            "The signing key resolved for input $outpoint does not match the script it spends."
        } else {
            "A signing key does not match the input it spends."
        }
    }

    /**
     * A silent-payment output already has a script, and it is not the one derived for it here.
     * BIP-375: a `PSBT_OUT_SCRIPT` next to `PSBT_OUT_SP_V0_INFO` is the computed output script, so it
     * is checked, never replaced. The review may have shown it as the wallet's own change (#71).
     */
    data class OutputScriptMismatch(val outputIndex: Int) : SilentPaymentError() {
        override val message = "Output #$outputIndex pays a silent-payment address, but the script it " +
            "already has is not the one this wallet derives for that address. Signing refused."
    }
}
