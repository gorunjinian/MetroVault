package com.gorunjinian.metrovault.data.model

import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.PublicKey

/**
 * A BIP-352 silent-payment keypair derived from the seed. Short-lived and in-memory only;
 * the private keys are derived on demand at sign/export time and must not be persisted. The spend
 * private key never leaves the device.
 */
data class SilentPaymentKeys(
    val scanPrivateKey: PrivateKey,
    val scanPublicKey: PublicKey,
    val spendPrivateKey: PrivateKey,
    val spendPublicKey: PublicKey,
)

/** Typed failures when signing a spend of a received silent-payment output (receive side). */
sealed class SpSpendingError {
    abstract val message: String

    /** The PSBT carries `PSBT_IN_SP_TWEAK` but the active wallet is not a silent-payment wallet. */
    data object NotSilentPaymentWallet : SpSpendingError() {
        override val message = "This PSBT spends a silent-payment output but the active wallet is not a silent-payment wallet."
    }

    /** No input carried a silent-payment tweak, so there was nothing to sign on the SP path. */
    data object NoTweakInputs : SpSpendingError() {
        override val message = "No silent-payment inputs to sign."
    }

    /** The input is missing its UTXO, so the spent scriptPubKey/amount is unavailable. */
    data class MissingUtxo(val index: Int) : SpSpendingError() {
        override val message = "Input #$index is missing its UTXO."
    }

    /** The input being spent via a silent-payment tweak is not a P2TR output. */
    data class InputNotTaproot(val index: Int) : SpSpendingError() {
        override val message = "Input #$index carries a silent-payment tweak but is not a taproot output."
    }

    /**
     * The wallet's spend key doesn't sign the input: with the tweak the PSBT gives it isn't the
     * output's key, or the PSBT declares another spend key for it.
     */
    data class SpendKeyMismatch(val index: Int) : SpSpendingError() {
        override val message = "Input #$index spends a silent payment that this wallet's spend key does not sign. " +
            "The coin may belong to another silent-payment wallet, or the PSBT gives a wrong tweak for it."
    }

    /** The input is the wallet's, but signing it was refused as it would be for any other input. */
    data class Refused(val refusal: InputSigningRefusal) : SpSpendingError() {
        override val message = refusal.message
    }
}
