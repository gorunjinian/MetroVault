package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.SigningResult
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseSeeds
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Base58Check
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.utils.Either

/**
 * The seed of a cosigner key the user keeps off the phone, as scanned (and maybe given a
 * passphrase) for one signing. Never printed.
 */
class CosignerSeed(val words: List<String>, val passphrase: String) {
    override fun toString(): String = "CosignerSeed(words=${words.size})"
}

/**
 * A multisig cosigner key read from a seed the user keeps off the phone. The master key never
 * leaves this object, which can only sign as [cosigner]. Keep it no longer than one signing:
 * nothing of it is saved, and the user scans the seed again next time.
 */
class ExternalCosignerKey internal constructor(
    val cosigner: CosignerInfo,
    private val master: DeterministicWallet.ExtendedPrivateKey,
    private val accountPath: KeyPath
) {
    /**
     * Signs [psbt] with the key at the cosigner's path. The PSBT signer signs only the inputs
     * whose derivations name this key, as it does for a saved one.
     */
    fun sign(
        bitcoinService: BitcoinService,
        psbt: String,
        trustWitnessUtxo: Boolean
    ): Either<List<InputSigningRefusal>, SigningResult> = bitcoinService.signPsbt(
        psbt, master, master.derivePrivateKey(accountPath), scriptType, isTestnet, accountPath, trustWitnessUtxo
    )

    /** [sign] on a parsed PSBT, which is where it ends up; for tests, as `PsbtSigner` does. */
    internal fun signParsed(
        psbt: Psbt,
        trustWitnessUtxo: Boolean
    ): Either<List<InputSigningRefusal>, PsbtSigner.ParsedSigningResult> = PsbtSigner.signParsedPsbt(
        psbt, master, master.derivePrivateKey(accountPath), scriptType, isTestnet, accountPath, trustWitnessUtxo
    )

    /** The path as the signer's helpers read it, with its `m/`. */
    private val pathText: String get() = "m/" + cosigner.derivationPath.trim().removePrefix("m/")
    private val scriptType: ScriptType get() = DerivationPaths.getScriptType(pathText)
    private val isTestnet: Boolean get() = DerivationPaths.isTestnet(pathText)

    override fun toString(): String = "ExternalCosignerKey(${cosigner.fingerprint})"
}

/** What a scanned seed is to the cosigners a multisig wallet asks for. */
sealed interface CosignerSeedMatch {
    /** The seed gives the key the setup lists for [ExternalCosignerKey.cosigner]. */
    class Found(val key: ExternalCosignerKey) : CosignerSeedMatch

    /**
     * The seed has [cosigner]'s fingerprint, but at the cosigner's path it doesn't give the key
     * the setup lists. A passphrase can't explain this, since it would change the fingerprint
     * too: the setup names another path or key than this seed has.
     */
    data class WrongKey(val cosigner: CosignerInfo) : CosignerSeedMatch

    /** None of the cosigners asked for has this seed's [fingerprint] (lowercase hex). */
    data class NotACosigner(val fingerprint: String) : CosignerSeedMatch
}

/**
 * Proves that a seed is one of a multisig wallet's cosigners. The fingerprint only says which
 * cosigner to try: a match means the seed derives exactly the extended public key the setup
 * lists, at the path it lists. That also guards against a misread CompactSeedQR, which has no
 * checksum and decodes to a valid seed whatever its bytes.
 */
object CosignerSeedMatcher {

    /**
     * Matches the seed of [words] and [passphrase]; the seed bytes are wiped before returning.
     *
     * When the BIP-39 seed is none of [candidates], the passphrase is also read as MetroVault did
     * before v4.0.0, which a key made then needs (#111). That seed counts only when it has a
     * candidate's fingerprint, and it is held to the same proof: the exact xpub at the listed path.
     */
    fun match(words: List<String>, passphrase: String, candidates: List<CosignerInfo>): CosignerSeedMatch {
        val bip39 = match(masterOf(words, passphrase, PassphraseRule.BIP39), candidates)
        if (bip39 !is CosignerSeedMatch.NotACosigner || !PassphraseSeeds.rulesDiffer(passphrase)) return bip39
        val preV4 = match(masterOf(words, passphrase, PassphraseRule.PRE_V4), candidates)
        return if (preV4 is CosignerSeedMatch.NotACosigner) bip39 else preV4
    }

    private fun masterOf(words: List<String>, passphrase: String, rule: PassphraseRule): DeterministicWallet.ExtendedPrivateKey {
        val seed = PassphraseSeeds.seed(words, passphrase, rule)
        // The ByteArray overload hashes the seed in place, so zeroing it leaves no copy behind
        return try {
            DeterministicWallet.generate(seed)
        } finally {
            seed.fill(0)
        }
    }

    fun match(master: DeterministicWallet.ExtendedPrivateKey, candidates: List<CosignerInfo>): CosignerSeedMatch {
        val fingerprint = BitcoinUtils.computeFingerprintHex(master.publicKey)
        val sameFingerprint = candidates.filter { it.fingerprint.trim().equals(fingerprint, ignoreCase = true) }
        for (cosigner in sameFingerprint) {
            val path = accountPath(cosigner) ?: continue
            val derived = runCatching { master.derivePrivateKey(path).extendedPublicKey }.getOrNull() ?: continue
            if (listsKey(cosigner.xpub, derived)) {
                return CosignerSeedMatch.Found(ExternalCosignerKey(cosigner, master, path))
            }
        }
        return sameFingerprint.firstOrNull()?.let { CosignerSeedMatch.WrongKey(it) }
            ?: CosignerSeedMatch.NotACosigner(fingerprint)
    }

    private fun accountPath(cosigner: CosignerInfo): KeyPath? =
        runCatching { KeyPath(cosigner.derivationPath.trim().replace('H', 'h')) }.getOrNull()

    /**
     * Whether [xpub] holds [key]'s public key and chain code, the only fields derivation reads.
     * Version bytes (SLIP-132 or not) and depth are left out, as `MultisigAddressService` does.
     */
    private fun listsKey(xpub: String, key: DeterministicWallet.ExtendedPublicKey): Boolean {
        val (_, data) = runCatching { Base58Check.decodeWithIntPrefix(xpub.trim()) }.getOrNull() ?: return false
        return data.size == EXTENDED_KEY_PAYLOAD_SIZE && data.copyOfRange(9, 41).contentEquals(key.chaincode.toByteArray()) &&
                data.copyOfRange(41, 74).contentEquals(key.publickeybytes.toByteArray())
    }

    /** Version bytes excluded: depth, parent, child number, chain code and key. */
    private const val EXTENDED_KEY_PAYLOAD_SIZE = 74
}
