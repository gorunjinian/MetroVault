package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.DerivedWalletKeys
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.DeterministicWallet

/** Mnemonics and seeds, and the keys a wallet opens with from either. */
class BitcoinService {

    private val mnemonicService = MnemonicService()

    fun generateMnemonicWithUserEntropy(wordCount: Int = 24, userEntropy: ByteArray?): List<String> =
        mnemonicService.generateMnemonicWithUserEntropy(wordCount, userEntropy)

    fun validateMnemonic(words: List<String>): Boolean = mnemonicService.validateMnemonic(words)

    fun calculateFingerprint(mnemonicWords: List<String>, passphrase: String): String? =
        mnemonicService.calculateFingerprint(mnemonicWords, passphrase)

    /** The master fingerprint (8 hex characters) of a hex-encoded BIP-39 seed, or null on error. */
    fun calculateFingerprintFromSeed(seedHex: String): String? = try {
        BitcoinUtils.computeFingerprintHex(masterKey(seedHex.hexToByteArray()).publicKey)
    } catch (e: Exception) {
        AppLog.e(TAG) { "Failed to calculate fingerprint from seed: ${e.message}" }
        null
    }

    /**
     * Keys of [mnemonicWords] + [passphrase] at [derivationPath]. [rule] is BIP-39 for anything
     * new; [PassphraseRule.PRE_V4] only reopens a wallet made before v4.0.0 (#111).
     */
    fun createWalletFromMnemonic(
        mnemonicWords: List<String>,
        passphrase: String = "",
        derivationPath: String,
        rule: PassphraseRule = PassphraseRule.BIP39
    ): DerivedWalletKeys? = walletKeys(derivationPath) { PassphraseSeeds.seed(mnemonicWords, passphrase, rule) }

    /** Keys of a hex-encoded BIP-39 seed at [derivationPath]. */
    fun createWalletFromSeed(seedHex: String, derivationPath: String): DerivedWalletKeys? =
        walletKeys(derivationPath) { seedHex.hexToByteArray() }

    private fun walletKeys(derivationPath: String, seed: () -> ByteArray): DerivedWalletKeys? = try {
        val master = masterKey(seed())
        val account = master.derivePrivateKey(BitcoinUtils.parseDerivationPath(derivationPath))
        DerivedWalletKeys(master, account, account.extendedPublicKey, BitcoinUtils.computeFingerprintHex(master.publicKey))
    } catch (e: Exception) {
        AppLog.e(TAG, e) { "Failed to derive wallet keys" }
        null
    }

    /**
     * The master key of [seed], which is zeroed. The ByteArray overload hashes the seed in place;
     * the ByteVector one would copy it into an array nothing zeroes.
     */
    private fun masterKey(seed: ByteArray): DeterministicWallet.ExtendedPrivateKey = try {
        DeterministicWallet.generate(seed)
    } finally {
        seed.fill(0)
    }

    private companion object {
        const val TAG = "BitcoinService"
    }
}
