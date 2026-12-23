package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseFingerprint
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseSeeds
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two ways MetroVault has hashed a BIP-39 passphrase (#111). Up to v3.9.5 it used the
 * passphrase as typed; BIP-39 ("From mnemonic to seed") and every version since v4.0.0 use it in
 * Unicode NFKD. The expected values below come from Python's hashlib.pbkdf2_hmac and a separate
 * secp256k1 implementation, not from the code under test.
 */
class PassphraseRuleTest {

    private val words = List(11) { "abandon" } + "about"

    /** The issue's reproduction: é typed as one character, U+00E9. */
    private val precomposed = "é"

    private fun hex(bytes: ByteArray) = bytes.toHexString()

    @Test
    fun aPrecomposedLetterGivesAnotherSeedUnderEachRule() {
        assertEquals(
            "f37f8652bf7004d4bd4ba7702e70e647f54965758656423dde58d64fa725c1e8" +
                "be1b0416864e10f714c0730e46f9676079b4fd4f72fcf0c09a120ae65589c091",
            hex(PassphraseSeeds.seed(words, precomposed, PassphraseRule.BIP39))
        )
        assertEquals(
            "8382db9467ed68b6e4b0df26f05c04244ba9c665473060dbd7fd44df6db812b2" +
                "61500dc134df1efab51c29d9a4ab8bd01053cd477980b333c7c7b4d0cf73731b",
            hex(PassphraseSeeds.seed(words, precomposed, PassphraseRule.PRE_V4))
        )
        assertEquals("ea49649a", PassphraseSeeds.fingerprint(words, precomposed, PassphraseRule.BIP39))
        assertEquals("bce5986c", PassphraseSeeds.fingerprint(words, precomposed, PassphraseRule.PRE_V4))
    }

    @Test
    fun theBip39RuleIsTheLibrarysToSeed() {
        assertEquals(
            hex(MnemonicCode.toSeed(words, precomposed)),
            hex(PassphraseSeeds.seed(words, precomposed, PassphraseRule.BIP39))
        )
    }

    @Test
    fun otherCharactersNfkdChangesAreAffectedToo() {
        // Ligature fi, full-width A, ohm sign: [BIP-39 fingerprint, pre-4.0 fingerprint]
        val cases = mapOf(
            "ﬁ" to ("dcb8ece4" to "51bc6a54"),
            "Ａ" to ("ce6b9d00" to "4eae3dfb"),
            "Ω" to ("4a2400ed" to "09e83a2e")
        )
        for ((passphrase, expected) in cases) {
            assertTrue(PassphraseSeeds.rulesDiffer(passphrase))
            assertEquals(expected.first, PassphraseSeeds.fingerprint(words, passphrase, PassphraseRule.BIP39))
            assertEquals(expected.second, PassphraseSeeds.fingerprint(words, passphrase, PassphraseRule.PRE_V4))
        }
    }

    @Test
    fun passphrasesNfkdLeavesAloneGiveTheSameSeedEitherWay() {
        // "TREZOR" is BIP-39's own test vector for these words
        for (passphrase in listOf("", "TREZOR", "é", "correct horse battery staple")) {
            assertFalse(passphrase, PassphraseSeeds.rulesDiffer(passphrase))
            assertEquals(
                hex(PassphraseSeeds.seed(words, passphrase, PassphraseRule.BIP39)),
                hex(PassphraseSeeds.seed(words, passphrase, PassphraseRule.PRE_V4))
            )
        }
        assertEquals("b4e3f5ed", PassphraseSeeds.fingerprint(words, "TREZOR", PassphraseRule.BIP39))
        // é already decomposed is what NFKD makes of U+00E9, so it gives the BIP-39 wallet
        assertEquals("ea49649a", PassphraseSeeds.fingerprint(words, "é", PassphraseRule.PRE_V4))
    }

    // ==================== Picking the rule a key needs ====================

    @Test
    fun aKeyMadeBeforeV4IsReachedThroughItsFingerprint() {
        val seed = PassphraseSeeds.seedFor(words, precomposed, "BCE5986C")
        assertEquals(PassphraseRule.PRE_V4, seed.rule)
        assertEquals(hex(PassphraseSeeds.seed(words, precomposed, PassphraseRule.PRE_V4)), hex(seed.bytes))

        val preview = PassphraseSeeds.fingerprintFor(words, precomposed, listOf("bce5986c"))
        assertEquals("bce5986c", preview.fingerprint)
        assertTrue(preview.isPreV4)
    }

    @Test
    fun aKeyMadeSinceV4KeepsTheBip39Rule() {
        val seed = PassphraseSeeds.seedFor(words, precomposed, "ea49649a")
        assertEquals(PassphraseRule.BIP39, seed.rule)
        assertEquals(hex(MnemonicCode.toSeed(words, precomposed)), hex(seed.bytes))

        val preview = PassphraseSeeds.fingerprintFor(words, precomposed, listOf("ea49649a"))
        assertEquals("ea49649a", preview.fingerprint)
        assertFalse(preview.isPreV4)
    }

    @Test
    fun aPassphraseThatGivesNeitherIsReadAsBip39() {
        // A wrong passphrase opens another wallet, as it always has: the BIP-39 one
        val seed = PassphraseSeeds.seedFor(words, precomposed, "73c5da0a")
        assertEquals(PassphraseRule.BIP39, seed.rule)
        assertEquals(hex(MnemonicCode.toSeed(words, precomposed)), hex(seed.bytes))

        val preview = PassphraseSeeds.fingerprintFor(words, precomposed, listOf("73c5da0a"))
        assertEquals(PassphraseFingerprint("ea49649a", PassphraseRule.BIP39), preview)
        assertEquals(
            "with nothing expected, there is nothing to reach",
            PassphraseRule.BIP39,
            PassphraseSeeds.fingerprintFor(words, precomposed, emptyList()).rule
        )
    }

    @Test
    fun anyExpectedFingerprintCanPickTheRule() {
        // A cosigner seed is checked against every cosigner the wallet asks for
        val preview = PassphraseSeeds.fingerprintFor(words, precomposed, listOf("73c5da0a", " BCE5986C "))
        assertEquals("bce5986c", preview.fingerprint)
        assertTrue(preview.isPreV4)
    }

    @Test
    fun anAsciiPassphraseNeverReportsThePreV4Rule() {
        // The rules agree, so a match is reported as BIP-39 and no second seed is derived
        val seed = PassphraseSeeds.seedFor(words, "TREZOR", "b4e3f5ed")
        assertEquals(PassphraseRule.BIP39, seed.rule)
        assertEquals(PassphraseRule.BIP39, PassphraseSeeds.fingerprintFor(words, "TREZOR", listOf("b4e3f5ed")).rule)
    }
}
