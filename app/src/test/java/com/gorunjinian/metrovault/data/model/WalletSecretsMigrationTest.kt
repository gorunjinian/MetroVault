@file:Suppress("DEPRECATION")

package com.gorunjinian.metrovault.data.model

import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseSeeds
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The oldest secrets format (v1.0.0 to v3.0.5) stored a saved passphrase in plain text, and the
 * migration turns it into a seed. Those versions hashed it as typed, so the seed must be the one
 * that gives the wallet's own fingerprint, not always the BIP-39 one (#111).
 */
class WalletSecretsMigrationTest {

    private val mnemonic = (List(11) { "abandon" } + "about").joinToString(" ")
    private val words = mnemonic.split(" ")

    private fun oldFormat(passphrase: String) =
        JSONObject().put("mnemonic", mnemonic).put("passphrase", passphrase).toString()

    private fun seedHex(passphrase: String, rule: PassphraseRule) =
        PassphraseSeeds.seed(words, passphrase, rule).toHexString()

    @Test
    fun aPassphraseSavedBeforeV4KeepsTheWalletsSeed() {
        // é as one character gave fingerprint bce5986c in those versions (PassphraseRuleTest)
        val migrated = WalletSecrets.fromJson(oldFormat("é"), expectedFingerprint = "bce5986c")
        assertEquals(seedHex("é", PassphraseRule.PRE_V4), migrated.bip39Seed)
        assertEquals(mnemonic, migrated.mnemonic)
    }

    @Test
    fun aPassphraseBothRulesAgreeOnIsUnchanged() {
        val migrated = WalletSecrets.fromJson(oldFormat("TREZOR"), expectedFingerprint = "b4e3f5ed")
        assertEquals(seedHex("TREZOR", PassphraseRule.BIP39), migrated.bip39Seed)
    }

    @Test
    fun withoutTheWalletsFingerprintThePassphraseIsReadAsBip39() {
        assertEquals(seedHex("é", PassphraseRule.BIP39), WalletSecrets.fromJson(oldFormat("é")).bip39Seed)
    }

    @Test
    fun theNewFormatIsReadAsStored() {
        val json = JSONObject().put("mnemonic", mnemonic).put("bip39Seed", "ab".repeat(64)).toString()
        assertEquals("ab".repeat(64), WalletSecrets.fromJson(json, expectedFingerprint = "bce5986c").bip39Seed)
    }
}
