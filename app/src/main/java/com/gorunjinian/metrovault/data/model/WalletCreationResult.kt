package com.gorunjinian.metrovault.data.model

/**
 * Result type for wallet creation operations.
 */
sealed class WalletCreationResult {
    data class Success(val metadata: WalletMetadata) : WalletCreationResult()

    /** [message] is what the user is shown: [reason]'s own, or one that names the wallets involved. */
    data class Error(
        val reason: WalletCreationError,
        val message: String = reason.message
    ) : WalletCreationResult()
}

/**
 * Enumeration of wallet creation error types with user-friendly messages.
 */
enum class WalletCreationError(val message: String) {
    NOT_AUTHENTICATED("Session not authenticated. Please unlock the app first."),
    INVALID_MNEMONIC("Invalid mnemonic phrase. Please check and try again."),
    WALLET_CREATION_FAILED("Failed to create wallet from mnemonic."),
    STORAGE_FAILED("Failed to save wallet to secure storage."),
    UNKNOWN_ERROR("An unexpected error occurred."),
    PASSPHRASE_MODE_CONFLICT("A wallet with this seed and passphrase uses the other passphrase setting.")
}
