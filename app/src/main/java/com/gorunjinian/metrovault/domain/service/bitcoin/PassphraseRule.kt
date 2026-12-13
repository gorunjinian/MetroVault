package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.crypto.Pbkdf2

/**
 *
 * BIP-39 hashes the passphrase in Unicode NFKD ("From mnemonic to seed"). MetroVault up to v3.9.5
 * hashed it exactly as typed, so a passphrase that NFKD changes (an accented letter typed as one
 * character, a ligature, a full-width letter) gave a different seed there than it does now. The
 * two rules agree on every other passphrase, ASCII ones included.
 */
enum class PassphraseRule {
    /** BIP-39: "mnemonic" + the passphrase in NFKD. Every wallet made since v4.0.0. */
    BIP39,

    /** MetroVault up to v3.9.5: the passphrase as typed. Kept only to reach wallets made then. */
    PRE_V4
}

/** A master fingerprint (lowercase hex) and the rule that gave it. */
data class PassphraseFingerprint(val fingerprint: String, val rule: PassphraseRule) {
    val isPreV4: Boolean get() = rule == PassphraseRule.PRE_V4
}

/** A seed and the rule that gave it. The caller wipes [bytes] once done with them. */
class DerivedSeed(val bytes: ByteArray, val rule: PassphraseRule) {
    override fun toString(): String = "DerivedSeed($rule)"
}

/**
 * BIP-39 seeds under either [PassphraseRule]. Everything new uses [PassphraseRule.BIP39]. The
 * pre-4.0 rule is tried only where the app already knows which key it expects (a stored
 * fingerprint, a cosigner's xpub), and only when it is the one that gives that key, so a wallet
 * made before v4.0.0 still opens with the passphrase it was made with. Its words and passphrase
 * restore a different wallet in apps that follow BIP-39, so the user is told to move its funds.
 */
object PassphraseSeeds {

    /** Whether the two rules give different seeds for [passphrase]: NFKD changes it. */
    fun rulesDiffer(passphrase: String): Boolean = MnemonicCode.normalize(passphrase) != passphrase

    /**
     * The seed of [mnemonic] + [passphrase] under [rule]. Under [PassphraseRule.PRE_V4] this is
     * byte for byte what v3.9.5's `MnemonicCode.toSeed` returned: neither the sentence nor the
     * passphrase normalized. A stored mnemonic is English, so only the passphrase can tell.
     */
    fun seed(mnemonic: List<String>, passphrase: String, rule: PassphraseRule): ByteArray = when (rule) {
        PassphraseRule.BIP39 -> MnemonicCode.toSeed(mnemonic, passphrase)
        PassphraseRule.PRE_V4 -> Pbkdf2.withHmacSha512(
            mnemonic.joinToString(" ").encodeToByteArray(),
            "mnemonic$passphrase".encodeToByteArray(),
            BIP39_ROUNDS,
            BIP39_SEED_BYTES
        )
    }

    /** The master fingerprint (lowercase hex) of [mnemonic] + [passphrase] under [rule]. */
    fun fingerprint(mnemonic: List<String>, passphrase: String, rule: PassphraseRule): String {
        val seed = seed(mnemonic, passphrase, rule)
        return try {
            fingerprintOf(seed)
        } finally {
            seed.fill(0)
        }
    }

    /**
     * The fingerprint [mnemonic] + [passphrase] gives, for a passphrase checked against
     * [expected] (any case): the BIP-39 one, unless only the pre-4.0 rule gives one of
     * [expected]. With neither matching, the BIP-39 one, as a new wallet would get.
     */
    fun fingerprintFor(mnemonic: List<String>, passphrase: String, expected: Collection<String>): PassphraseFingerprint {
        val bip39 = PassphraseFingerprint(fingerprint(mnemonic, passphrase, PassphraseRule.BIP39), PassphraseRule.BIP39)
        if (expected.isEmpty() || matches(bip39.fingerprint, expected) || !rulesDiffer(passphrase)) return bip39
        val preV4 = PassphraseFingerprint(fingerprint(mnemonic, passphrase, PassphraseRule.PRE_V4), PassphraseRule.PRE_V4)
        return if (matches(preV4.fingerprint, expected)) preV4 else bip39
    }

    /**
     * The seed of [mnemonic] + [passphrase] for a key whose fingerprint should be
     * [expectedFingerprint], picked as [fingerprintFor] picks. The other rule's seed, if one was
     * derived, is wiped.
     */
    fun seedFor(mnemonic: List<String>, passphrase: String, expectedFingerprint: String): DerivedSeed {
        val bip39 = seed(mnemonic, passphrase, PassphraseRule.BIP39)
        if (!rulesDiffer(passphrase) || matches(fingerprintOf(bip39), listOf(expectedFingerprint))) {
            return DerivedSeed(bip39, PassphraseRule.BIP39)
        }
        val preV4 = seed(mnemonic, passphrase, PassphraseRule.PRE_V4)
        return if (matches(fingerprintOf(preV4), listOf(expectedFingerprint))) {
            bip39.fill(0)
            DerivedSeed(preV4, PassphraseRule.PRE_V4)
        } else {
            preV4.fill(0)
            DerivedSeed(bip39, PassphraseRule.BIP39)
        }
    }

    /** The master fingerprint of [seed], which is left as it is. */
    private fun fingerprintOf(seed: ByteArray): String =
        // The ByteArray overload hashes the seed in place without keeping a copy
        BitcoinUtils.computeFingerprintHex(DeterministicWallet.generate(seed).publicKey)

    private fun matches(fingerprint: String, expected: Collection<String>): Boolean =
        expected.any { it.trim().equals(fingerprint, ignoreCase = true) }

    private const val BIP39_ROUNDS = 2048
    private const val BIP39_SEED_BYTES = 64
}
