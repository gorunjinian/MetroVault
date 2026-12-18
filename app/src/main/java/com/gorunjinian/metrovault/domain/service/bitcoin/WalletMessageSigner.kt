package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.psbt.MessageSigningShape
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.BlockHash
import com.gorunjinian.vaultovich.MessageSigning
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.utils.Either

/**
 * Wallet-level message signing and verification — the orchestration behind the Sign/Verify
 * Message screen.
 *
 * This is deliberately a separate layer from the protocol primitives in `vaultovich`:
 * [MessageSigning] (ECDSA Electrum/BIP-137) and [Bip322] operate on bare keys and know nothing
 * about wallets. This object owns everything that requires the active [Wallet]: locating an
 * address on the BIP-32 tree and resolving its private key, dispatching to the right protocol for
 * the selected format, and the BIP-322 *message PSBT* flow — how a watching wallet (Sparrow)
 * requests a message signature from an air-gapped signer, and the only signing path for
 * silent-payment addresses (their one-off key tweak never exists on this device).
 */
object WalletMessageSigner {

    /** Result of signing a scanned BIP-322 message-signing PSBT. */
    data class SignedMessagePsbt(
        val address: String,
        val message: String,
        val signature: String,
        val signedPsbtBase64: String,
    )

    /** Outcome of a signature verification, with the format that matched (for display). */
    data class VerifyOutcome(
        val isValid: Boolean,
        val detectedFormat: MessageSigning.SignatureFormat?,
    )

    /**
     * Sign [message] with the key behind [address], using the selected [format].
     *
     * Silent-payment wallets cannot sign from an address alone: the per-payment key is
     * `d = b_spend + t_k`, and the tweak `t_k` exists only in the watching wallet — the user is
     * pointed to message-PSBT QR (handled by [signMessagePsbt]) instead.
     */
    fun signWithAddress(
        wallet: Wallet,
        address: String,
        message: String,
        format: MessageSigning.SignatureFormat,
        isSilentPayment: Boolean,
    ): Result<String> {
        refuseSecret(message)?.let { return it }
        if (isSilentPayment) {
            return Result.failure(
                Exception(
                    "Silent payment addresses can't be signed from the address alone — the per-payment " +
                    "key tweak only exists in the watching wallet. Open Sign/Verify Message " +
                    "and choose Show QR, then scan that QR here."
                )
            )
        }

        val trimmedAddress = address.trim()
        val addressKey = resolveAddressKey(wallet, trimmedAddress).getOrElse { return Result.failure(it) }
        return sign(trimmedAddress, message, addressKey, format)
    }

    /**
     * The address a scanned text [request] asks a signature for, derived from its path with the
     * active wallet's master key. Null when the wallet has no single-sig key to derive from.
     */
    fun resolveRequestAddress(wallet: Wallet, request: SignMessageRequest): String? =
        resolveRequest(wallet, request)?.address

    /**
     * Sign [message] for a scanned text [request] with the key at the request's own derivation
     * path. Unlike [signWithAddress] this never searches the active account for the address: the
     * requester named the key, which may sit in another account or script type of the same seed.
     */
    fun signRequest(
        wallet: Wallet,
        request: SignMessageRequest,
        message: String,
        format: MessageSigning.SignatureFormat,
    ): Result<String> {
        refuseSecret(message)?.let { return it }
        val resolved = resolveRequest(wallet, request)
            ?: return Result.failure(Exception("This wallet has no key to sign with at ${request.displayPath}"))
        return sign(resolved.address, message, resolved.privateKey, format)
    }

    /** A failure saying why [message] is not signed, if it holds a secret ([MessageSecretCheck]). */
    private fun refuseSecret(message: String): Result<Nothing>? =
        MessageSecretCheck.refusal(message)?.let { Result.failure(Exception(it)) }

    private fun resolveRequest(wallet: Wallet, request: SignMessageRequest): SignMessageRequest.ResolvedKey? {
        return try {
            val masterPrivateKey = wallet.getActiveWalletState()?.getMasterPrivateKey() ?: return null
            request.resolve(masterPrivateKey, walletChainHash(wallet))
        } catch (_: Exception) {
            null
        }
    }

    private fun sign(
        address: String,
        message: String,
        privateKey: PrivateKey,
        format: MessageSigning.SignatureFormat,
    ): Result<String> {
        return try {
            val signature = if (format == MessageSigning.SignatureFormat.BIP322) {
                Bip322.signSimple(address, message, privateKey, chainHashForAddress(address))
            } else {
                MessageSigning.signMessage(message, privateKey, format, addressTypeOf(address))
            }
            Result.success(signature)
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "Failed to sign message"))
        }
    }

    /**
     * Verify [signature] over [message] for [address]. BIP-322 verifies against that protocol
     * alone; the ECDSA path auto-detects between Electrum and BIP-137.
     */
    fun verify(
        address: String,
        message: String,
        signature: String,
        format: MessageSigning.SignatureFormat,
    ): VerifyOutcome {
        val trimmedAddress = address.trim()
        val chainHash = chainHashForAddress(trimmedAddress)
        return if (format == MessageSigning.SignatureFormat.BIP322) {
            val valid = Bip322.verifySimple(trimmedAddress, message, signature.trim(), chainHash)
            VerifyOutcome(valid, MessageSigning.SignatureFormat.BIP322.takeIf { valid })
        } else {
            val result = MessageSigning.verifyMessage(message, signature.trim(), trimmedAddress, chainHash)
            VerifyOutcome(result.isValid, result.detectedFormat)
        }
    }

    /**
     * Decode and validate a scanned BIP-322 message-signing PSBT *without signing it*, so the UI
     * can show the request (address + message) and wait for the user's explicit consent to sign.
     * The validation proves the input spends only the virtual `to_spend` recomputed from the
     * declared address and message — nothing real can be spent.
     */
    fun parseMessagePsbtRequest(wallet: Wallet, psbtBase64: String): Result<Bip322.MessagePsbtRequest> {
        val psbtBytes = try {
            android.util.Base64.decode(psbtBase64, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            return Result.failure(Exception("Could not decode the scanned PSBT"))
        }
        val parsed = (Psbt.read(psbtBytes) as? Either.Right)?.value
            ?: return Result.failure(Exception("Could not parse the scanned PSBT"))
        return messagePsbtRequest(parsed, walletChainHash(wallet))
    }

    /**
     * The request [psbt] makes, for [parseMessagePsbtRequest]. A PSBT without the message field is
     * a transaction for Sign PSBT, unless it is shaped like a message-signing request
     * ([MessageSigningShape]): Sign PSBT refuses that one, so the user is told what is missing
     * rather than sent there. A request whose message holds a secret ([MessageSecretCheck]) is
     * refused too: the scanner never looks inside a PSBT, so this is where its message is checked,
     * both before it is shown and when [signMessagePsbt] reads it again.
     *
     * The address shown is vaultovich's name for the `to_spend` output's script, picked by the
     * script's shape ([OutputScripts]). It is shown only when it pays exactly that script; a script
     * that merely looks like an address, such as `OP_0 OP_PUSHDATA1 0x14 <20 bytes>`, is refused.
     */
    internal fun messagePsbtRequest(psbt: Psbt, chainHash: BlockHash): Result<Bip322.MessagePsbtRequest> {
        val request = try {
            Bip322.parseMessagePsbt(psbt, chainHash)
        } catch (e: IllegalArgumentException) {
            return Result.failure(Exception(e.message ?: "Invalid message-signing PSBT"))
        } ?: return Result.failure(
            Exception(
                if (MessageSigningShape.matches(psbt)) MessageSigningShape.NO_MESSAGE
                else "The scanned PSBT is a transaction, not a message-signing request — use Sign PSBT instead."
            )
        )
        val toSpendScript = psbt.inputs.firstOrNull()?.witnessUtxo?.publicKeyScript
        if (toSpendScript == null || OutputScripts.addressOf(toSpendScript, chainHash) != request.address) {
            return Result.failure(
                Exception(
                    "This message-signing request is for a non-standard script " +
                        "(${toSpendScript?.toHex().orEmpty()}), not an address. It can't be signed."
                )
            )
        }
        refuseSecret(request.message)?.let { return it }
        return Result.success(request)
    }

    /**
     * Sign a validated BIP-322 message-signing PSBT (Sparrow's Sign Message QR for air-gapped
     * signers) through the regular wallet signing pipeline (which routes SP-tweaked inputs to the
     * receive signer). Returns the extracted BIP-322 signature plus the signed PSBT to show back
     * to the watching wallet.
     */
    fun signMessagePsbt(wallet: Wallet, psbtBase64: String): Result<SignedMessagePsbt> {
        val request = parseMessagePsbtRequest(wallet, psbtBase64).getOrElse { return Result.failure(it) }
        val chainHash = walletChainHash(wallet)

        // Exempt from Sign PSBT's refusal of message-signing requests: the request was just checked
        // against the address and message shown
        val signResult = wallet.signPsbt(psbtBase64, messageSigning = true)
        if (signResult !is Wallet.PsbtSigningResult.Success) {
            val message = (signResult as? Wallet.PsbtSigningResult.Failure)?.message
            return Result.failure(Exception(message ?: "Failed to sign the message PSBT"))
        }

        val signedParsed = (Psbt.read(android.util.Base64.decode(signResult.signedPsbt, android.util.Base64.DEFAULT)) as? Either.Right)?.value
            ?: return Result.failure(Exception("Could not parse the signed PSBT"))
        val signature = Bip322.signatureFromSignedMessagePsbt(signedParsed)
            ?: return Result.failure(Exception("Signing produced no message signature"))
        if (!Bip322.verifySimple(request.address, request.message, signature, chainHash)) {
            return Result.failure(Exception("The produced signature failed verification"))
        }

        return Result.success(SignedMessagePsbt(request.address, request.message, signature, signResult.signedPsbt))
    }

    /**
     * Resolve the private key behind one of the active wallet's own addresses by locating it on
     * the BIP-32 tree (receive/change branches up to the gap limit).
     */
    private fun resolveAddressKey(wallet: Wallet, address: String): Result<PrivateKey> {
        val addressCheck = wallet.checkAddressBelongsToWallet(address)
            ?: return Result.failure(Exception("Could not check address"))
        if (!addressCheck.belongs) {
            return Result.failure(Exception("Address does not belong to this wallet"))
        }
        val index = addressCheck.index
            ?: return Result.failure(Exception("Could not determine address index"))
        val isChange = addressCheck.isChange ?: false

        val walletState = wallet.getActiveWalletState()
            ?: return Result.failure(Exception("No active wallet"))
        val masterPrivateKey = walletState.getMasterPrivateKey()
            ?: return Result.failure(Exception("Master private key not available"))

        val addressPrivateKey = masterPrivateKey
            .derivePrivateKey(walletState.derivationPath)
            .derivePrivateKey(if (isChange) 1L else 0L)
            .derivePrivateKey(index.toLong())
        return Result.success(addressPrivateKey.privateKey)
    }

    /** The chain of the active wallet, from its derivation path coin type. */
    private fun walletChainHash(wallet: Wallet): BlockHash =
        if (DerivationPaths.isTestnet(wallet.getActiveWalletDerivationPath())) Block.Testnet4GenesisBlock.hash
        else Block.LivenetGenesisBlock.hash

    /** Infer the chain from the address prefix (testnet: tb1…, 2…, m…, n…). */
    private fun chainHashForAddress(address: String): BlockHash = when {
        address.startsWith("tb1") ||
        address.startsWith("2") ||
        address.startsWith("m") ||
        address.startsWith("n") -> Block.Testnet4GenesisBlock.hash
        else -> Block.LivenetGenesisBlock.hash
    }

    /** Address type for the BIP-137 header byte. */
    private fun addressTypeOf(address: String): MessageSigning.AddressType = when {
        address.startsWith("bc1q") || address.startsWith("tb1q") -> MessageSigning.AddressType.P2WPKH
        address.startsWith("bc1p") || address.startsWith("tb1p") -> MessageSigning.AddressType.P2TR
        address.startsWith("3") || address.startsWith("2") -> MessageSigning.AddressType.P2SH_P2WPKH
        else -> MessageSigning.AddressType.P2PKH
    }
}
