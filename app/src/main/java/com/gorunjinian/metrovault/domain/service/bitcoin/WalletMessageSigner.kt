package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.psbt.MessageSigningShape
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.BlockHash
import com.gorunjinian.vaultovich.MessageSigning
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt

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

    /**
     * The longest message signed, in UTF-16 units. The user has to be able to read all of it, so the
     * screen shows it in full. BIP-322 leaves such a limit to the signer, recommends a few kilobytes
     * at most, and says to sign a hash of anything very large.
     */
    const val MAX_MESSAGE_LENGTH = 10_000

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
        refuse(message)?.let { return it }
        if (isSilentPayment) {
            return Result.failure(
                Exception(
                    "Silent payment addresses can't be signed from the address alone — the per-payment " +
                    "key tweak only exists in the watching wallet. Open Sign/Verify Message " +
                    "and choose Show QR, then scan that QR here."
                )
            )
        }

        // The header byte and the library compare the address as text, in lower case
        val trimmedAddress = OutputScripts.normalizeBech32Case(address.trim())
        val addressKey = resolveAddressKey(wallet, trimmedAddress).getOrElse { return Result.failure(it) }
        return sign(trimmedAddress, message, addressKey, format)
    }

    /**
     * What a scanned text request asks for.
     *
     * @property address The address to sign for, derived from the request's path
     * @property keyWarning Why its key needs an extra confirmation ([OutsideAccountKey]), if it does
     */
    data class RequestedKey(val address: String, val keyWarning: String?)

    /** What [request] asks of the active wallet. Null when that has no single-sig key to derive from. */
    fun requestedKey(wallet: Wallet, request: SignMessageRequest): RequestedKey? {
        val account = activeAccount(wallet) ?: return null
        val address = resolveRequest(account, request)?.address ?: return null
        return RequestedKey(address, OutsideAccountKey.warning(request.keyPath, account.path))
    }

    /** Why the key that signs [psbt], a checked message-signing request, needs an extra confirmation, if it does. */
    fun messagePsbtKeyWarning(wallet: Wallet, psbt: Psbt): String? =
        activeAccount(wallet)?.let { OutsideAccountKey.warning(psbt, it) }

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
        refuse(message)?.let { return it }
        val resolved = activeAccount(wallet)?.let { resolveRequest(it, request) }
            ?: return Result.failure(Exception("This wallet has no key to sign with at ${request.displayPath}"))
        return sign(resolved.address, message, resolved.privateKey, format)
    }

    /**
     * Why [message] is not signed, or null when it may be: it is too long to be read first
     * ([MAX_MESSAGE_LENGTH]), or holds a secret ([MessageSecretCheck]).
     */
    fun refusal(message: String): String? =
        if (message.length > MAX_MESSAGE_LENGTH) {
            "This message is too long to review before signing: ${message.length} characters, and MetroVault " +
                "signs up to $MAX_MESSAGE_LENGTH. Sign a hash of it instead."
        } else MessageSecretCheck.refusal(message)

    private fun refuse(message: String): Result<Nothing>? = refusal(message)?.let { Result.failure(Exception(it)) }

    /** The open wallet's account; null without a single-sig one, or when a lock wipes the keys meanwhile. */
    private fun activeAccount(wallet: Wallet): SeedAccount? = runCatching { wallet.getActiveAccount() }.getOrNull()

    private fun resolveRequest(account: SeedAccount, request: SignMessageRequest): SignMessageRequest.ResolvedKey? {
        return try {
            request.resolve(account.master, BitcoinUtils.getChainHash(account.isTestnet))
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
        val trimmedAddress = OutputScripts.normalizeBech32Case(address.trim())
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
     * The request [psbt], a scanned BIP-322 message-signing PSBT, makes of [wallet], so the UI can
     * show it (address + message) and wait for the user's explicit consent to sign. The validation
     * proves the input spends only the virtual `to_spend` recomputed from the declared address and
     * message — nothing real can be spent.
     */
    fun messagePsbtRequest(wallet: Wallet, psbt: Psbt): Result<Bip322.MessagePsbtRequest> =
        messagePsbtRequest(psbt, BitcoinUtils.getChainHash(wallet.isActiveWalletTestnet()))

    /**
     * The request [psbt] makes on the chain [chainHash]. A PSBT without the message field is
     * a transaction for Sign PSBT, unless it is shaped like a message-signing request
     * ([MessageSigningShape]): Sign PSBT refuses that one, so the user is told what is missing
     * rather than sent there. A request whose message isn't signed ([refusal]) is
     * refused too: the scanner never looks inside a PSBT, so this is where its message is checked,
     * both before it is shown and when [signMessagePsbt] reads it again.
     *
     * The address shown is the one vaultovich gives the `to_spend` output's script, which it refuses
     * when that has none. It is shown only when it pays exactly that script ([OutputScripts]), so a
     * script that merely looks like an address, such as `OP_0 OP_PUSHDATA1 0x14 <20 bytes>`, is
     * refused.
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
        refuse(request.message)?.let { return it }
        return Result.success(request)
    }

    /**
     * Sign a validated BIP-322 message-signing PSBT (Sparrow's Sign Message QR for air-gapped
     * signers) through the regular wallet signing pipeline (which routes SP-tweaked inputs to the
     * receive signer). Returns the extracted BIP-322 signature plus the signed PSBT to show back
     * to the watching wallet.
     */
    fun signMessagePsbt(wallet: Wallet, psbt: Psbt): Result<SignedMessagePsbt> {
        val request = messagePsbtRequest(wallet, psbt).getOrElse { return Result.failure(it) }

        // Exempt from Sign PSBT's refusal of message-signing requests: the request was just checked
        // against the address and message shown
        val signed = when (val result = wallet.signPsbt(psbt, messageSigning = true)) {
            is SigningResult.Success -> result.signedPsbt
            is SigningResult.Failure -> return Result.failure(Exception(result.message))
        }
        // Read back as the watching wallet will read it
        val signature = PsbtUtils.parsePsbt(signed)?.let(Bip322::signatureFromSignedMessagePsbt)
            ?: return Result.failure(Exception("Signing produced no message signature"))
        if (!Bip322.verifySimple(request.address, request.message, signature, BitcoinUtils.getChainHash(wallet.isActiveWalletTestnet()))) {
            return Result.failure(Exception("The produced signature failed verification"))
        }

        return Result.success(SignedMessagePsbt(request.address, request.message, signature, signed))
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
        val account = wallet.getActiveAccount()
            ?: return Result.failure(Exception("No active wallet"))
        val branch = if (addressCheck.isChange == true) 1L else 0L
        return Result.success(account.key.derivePrivateKey(listOf(branch, index.toLong())).privateKey)
    }

    /** The chain [address] is valid on. An invalid one fails on any chain, so mainnet stands in. */
    private fun chainHashForAddress(address: String): BlockHash =
        OutputScripts.chainOf(address) ?: Block.LivenetGenesisBlock.hash

    /** Address type for the BIP-137 header byte. */
    private fun addressTypeOf(address: String): MessageSigning.AddressType = when {
        address.startsWith("bc1q") || address.startsWith("tb1q") -> MessageSigning.AddressType.P2WPKH
        address.startsWith("bc1p") || address.startsWith("tb1p") -> MessageSigning.AddressType.P2TR
        address.startsWith("3") || address.startsWith("2") -> MessageSigning.AddressType.P2SH_P2WPKH
        else -> MessageSigning.AddressType.P2PKH
    }
}
