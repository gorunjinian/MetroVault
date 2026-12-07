package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.ScannedSecrets

/**
 * Sign Message's own check for a secret in the message it is about to show or sign. The scanner
 * refuses scanned text that holds one ([ScannedSecrets]), but two messages never reach that check:
 * the one inside a BIP-322 message-signing PSBT, which is recognized as a PSBT first, and one typed
 * or pasted into the field. A signed message is meant to be shared, and the secret would be shared
 * with it.
 *
 * [WalletMessageSigner] asks it in every signing entry, and when it reads a message PSBT's request,
 * so a message is checked however it got into the field, off the main thread.
 */
internal object MessageSecretCheck {

    /** Why [message] must not be signed, or null if it holds no private key or seed words. */
    fun refusal(message: String): String? = when (ScannedSecrets.find(message)?.kind) {
        InvalidKind.PRIVATE_KEY -> "This message holds a private key. MetroVault won't sign it: a signed message " +
            "is meant to be shared, and the key would be shared with it."
        InvalidKind.SEED -> "This message holds what look like seed words. MetroVault won't sign it: a " +
            "signed message is meant to be shared, and the seed would be shared with it."
        else -> null
    }
}
