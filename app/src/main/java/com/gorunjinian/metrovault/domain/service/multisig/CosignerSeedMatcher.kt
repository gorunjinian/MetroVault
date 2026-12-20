package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseSeeds
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.SerializedXpub
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Psbt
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
class ExternalCosignerKey internal constructor(val cosigner: CosignerInfo, private val account: SeedAccount) {

    /**
     * Signs [psbt] with the key at the cosigner's path. The PSBT signer signs only the inputs
     * whose derivations name this key, as it does for a saved one.
     */
    fun sign(psbt: Psbt, trustWitnessUtxo: Boolean): Either<List<InputSigningRefusal>, SigningResult.Success> =
        PsbtSigner.signPsbt(psbt, account, trustWitnessUtxo)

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
            val path = "m/" + cosigner.derivationPath.trim().removePrefix("m").removePrefix("/").replace('H', 'h')
            val account = runCatching { SeedAccount(master, path) }.getOrNull() ?: continue
            // Version bytes (SLIP-132 or not) and depth don't count, as in `MultisigAddressService`
            if (SerializedXpub.read(cosigner.xpub.trim())?.matches(account.publicKey) == true) {
                return CosignerSeedMatch.Found(ExternalCosignerKey(cosigner, account))
            }
        }
        return sameFingerprint.firstOrNull()?.let { CosignerSeedMatch.WrongKey(it) }
            ?: CosignerSeedMatch.NotACosigner(fingerprint)
    }
}
