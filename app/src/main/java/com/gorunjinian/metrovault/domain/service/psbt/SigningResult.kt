package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.vaultovich.Psbt

/** What signing a PSBT came to, from the signer to the screen that shows it. */
sealed interface SigningResult {
    /**
     * @property alternativePathsUsed Where keys were found that the PSBT declares at another path
     * @property addressLookupInputIndices Inputs whose key the PSBT didn't declare correctly, found
     *   by looking through the wallet's addresses. The user is warned when there are any
     * @property refusals Inputs of this wallet that were not signed. When there are any, the PSBT is
     *   only partly signed, which looks like a success otherwise, so the user must be told
     */
    data class Success(
        val psbt: Psbt,
        val alternativePathsUsed: List<String> = emptyList(),
        val addressLookupInputIndices: List<Int> = emptyList(),
        val refusals: List<InputSigningRefusal> = emptyList(),
    ) : SigningResult {
        /** [psbt] in base64, as it leaves the phone. */
        val signedPsbt: String by lazy { PsbtUtils.toBase64(psbt) }
    }

    /**
     * @property message Shown to the user
     * @property refusals Why inputs of this wallet were not signed, when that is the reason
     */
    data class Failure(
        val error: SigningError,
        val message: String,
        val refusals: List<InputSigningRefusal> = emptyList(),
    ) : SigningResult
}

enum class SigningError {
    /** No wallet is currently active/loaded */
    NO_ACTIVE_WALLET,
    /** Wallet state is not loaded (keys not in memory) */
    WALLET_NOT_LOADED,
    /** Multisig wallet has no local keys configured */
    NO_LOCAL_KEYS,
    /** Multisig config is missing or invalid */
    INVALID_MULTISIG_CONFIG,
    /** PSBT signing operation failed (no inputs could be signed) */
    SIGNING_FAILED,
    /** Key derivation failed */
    KEY_DERIVATION_FAILED,
    /** A silent-payment send could not be resolved (e.g. ineligible inputs, unsafe sighash) */
    SILENT_PAYMENT_REJECTED,
    /** Multisig wallet has not been verified/registered yet — signing is blocked until it is */
    WALLET_NOT_VERIFIED,
    /** A PSBT output claims to be our change but does not derive from the registered descriptor */
    CHANGE_OUTPUT_MISMATCH,
    /**
     * A multisig PSBT output derives from the registered descriptor, but at an address index
     * past `AddressIndexBound.ADDRESS_INDEX_LIMIT`, where no wallet would find the coins
     */
    OUTPUT_AT_UNTRACKED_INDEX,
    /** The PSBT is for the network the wallet isn't on */
    OTHER_NETWORK,
    /** The PSBT is shaped like a BIP-322 message-signing request, which only Sign Message signs */
    MESSAGE_SIGNING_REQUEST,
    /**
     * The scanned cosigner seed's fingerprint is none of the external cosigners'. With an
     * empty passphrase, the seed may still need one.
     */
    SEED_NOT_A_COSIGNER,
    /** The scanned seed has an external cosigner's fingerprint but not the key the setup lists */
    SEED_KEY_MISMATCH,
    /**
     * A multisig PSBT input names, or would be signed by, a key this phone signs with but
     * doesn't spend from the registered wallet
     */
    INPUT_NOT_IN_WALLET,
    /** A PSBT_GLOBAL_XPUB names a registered cosigner but holds another key than the setup lists */
    GLOBAL_XPUB_MISMATCH
}
