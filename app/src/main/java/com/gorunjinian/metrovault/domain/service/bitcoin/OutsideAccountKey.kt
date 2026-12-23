package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.utils.Either

/**
 * Whether a message-signing request wants a key that isn't the open wallet's.
 *
 * A request can name any key of the seed: another account, another address type, or the master key.
 * Sign Message signs with it, since the signature can't spend, but the signature ties that key to
 * the message. So the user is told, and asked once more, when it is not on the wallet's own receive
 * or change branches ([addressUnder], the rule a spend is held to by `SingleSigSigningScope`).
 */
internal object OutsideAccountKey {

    /** What to tell the user before the key at [keyPath] signs, or null for one of [account]'s own. */
    fun warning(keyPath: KeyPath, account: KeyPath): String? {
        if (keyPath.addressUnder(account) != null) return null
        if (keyPath.path.isEmpty()) {
            return "This request asks you to sign with your master key (m), not a key of this wallet. " +
                "The signature would tie your master public key, and so your wallet's fingerprint, to the message."
        }
        val own = account.asString('h')
        return "This request asks you to sign with the key at ${keyPath.asString('h')}, which is not one of this " +
            "wallet's own keys ($own/0/… and $own/1/…). Sign only if you expected a request for that key: " +
            "the signature ties it to the message."
    }

    /** [warning] for the key that signs [psbt], a checked message-signing request. */
    fun warning(psbt: Psbt, account: SeedAccount): String? =
        pathFor(psbt, account)?.let { warning(it, account.path) }

    /**
     * The path of the key outside [account] that would sign [psbt]; null when the wallet's own does,
     * or none. The signer is asked rather than the PSBT's declared path, which can be missing or
     * wrong while the signer still finds the key. What it signs within the account is discarded.
     */
    private fun pathFor(psbt: Psbt, account: SeedAccount): KeyPath? =
        (PsbtSigner.signPsbt(psbt, account, scope = account.scope) as? Either.Left)?.value
            ?.firstNotNullOfOrNull { it as? InputSigningRefusal.OutsideWallet }
            ?.let { KeyPath(it.keyPath) }
}
