package com.gorunjinian.metrovault.scan

import com.gorunjinian.metrovault.domain.service.scan.ExtendedKeyChecker
import com.gorunjinian.metrovault.domain.service.scan.KeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.KeyCheckWallet
import com.gorunjinian.metrovault.domain.service.scan.KeyIssue
import com.gorunjinian.metrovault.domain.service.scan.KeyOwnership
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedExtendedKey
import com.gorunjinian.metrovault.domain.service.scan.ScannedKeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.CheckedWallet
import com.gorunjinian.metrovault.feature.scan.KeyVerdictTone
import com.gorunjinian.metrovault.feature.scan.arrangeKeyChecks
import com.gorunjinian.metrovault.feature.scan.unshownReason
import com.gorunjinian.metrovault.feature.scan.verdict
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A `tr(` descriptor that adds a second key or a script tree to the wallet's key is not the
 * wallet's single-key descriptor: its addresses are other ones, which the other key or a script can
 * spend from. Key Check used to say "Matches this wallet" for it, and the key-details screen showed
 * the key's BIP-86 addresses.
 */
class TaprootDescriptorKeyCheckTest {

    // BIP-39 test vector seed, fingerprint 73c5da0a
    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), "")
    )
    private val fingerprint = "73c5da0a"
    private val other = DeterministicWallet.generate(MnemonicCode.toSeed(List(11) { "zoo" } + "wrong", ""))

    private val accountPath = KeyPath("m/86'/0'/0'")
    private val wallet = KeyCheckWallet(master, accountPath, ScriptType.P2TR, isTestnet = false)
    private val checked = CheckedWallet("Main", accountPath, fingerprint)

    private fun xpub(from: DeterministicWallet.ExtendedPrivateKey) =
        from.derivePrivateKey(accountPath).extendedPublicKey.encode(DeterministicWallet.xpub)

    private val ourKey = "[$fingerprint/86h/0h/0h]${xpub(master)}/<0;1>/*"
    private val theirKey = "${xpub(other)}/<0;1>/*"

    /** Another key as the internal key, ours in a leaf; ours as the internal key, theirs in a leaf; a tree. */
    private val withOtherSpendPaths = listOf(
        "tr($theirKey,pk($ourKey))",
        "tr($ourKey,pk($theirKey))",
        "tr($ourKey,{pk($theirKey),pk($theirKey)})",
    )
    private val singleKey = "tr($ourKey)"

    private fun keys(text: String): List<ScannedExtendedKey> {
        val payload = ScanPayloadClassifier.classifyText(text)
        assertTrue("expected keys, got $payload", payload is ScannedPayload.ExtendedKeys)
        return (payload as ScannedPayload.ExtendedKeys).keys
    }

    @Test
    fun aSecondKeyOrAScriptTreeIsFlagged() {
        for (descriptor in withOtherSpendPaths) {
            assertTrue(descriptor, keys(descriptor).all { it.otherSpendPaths })
        }
        assertFalse(keys(singleKey).single().otherSpendPaths)
        assertFalse(keys("$singleKey#${Descriptor.checksum(singleKey)}").single().otherSpendPaths)
    }

    @Test
    fun theWalletsKeyInSuchADescriptorIsNoMatch() {
        for (descriptor in withOtherSpendPaths) {
            val checks = ExtendedKeyChecker.check(keys(descriptor), wallet)
            val ours = checks.single { it.ownership is KeyOwnership.WalletAccount }
            assertEquals(descriptor, setOf(KeyIssue.OTHER_SPEND_PATHS), (ours.ownership as KeyOwnership.WalletAccount).issues)

            // Shown first, as the account key, but with the caution and why
            val shown = arrangeKeyChecks(checks).shown.first().verdict(checked)
            assertEquals(descriptor, KeyVerdictTone.CAUTION, shown.tone)
            assertTrue(shown.issues.single().contains("script"))
        }

        val single = ExtendedKeyChecker.check(keys(singleKey), wallet).single()
        assertEquals(KeyVerdictTone.MATCH, single.verdict(checked).tone)
    }

    @Test
    fun theKeyDetailsShowNoBip86Addresses() {
        for (descriptor in withOtherSpendPaths) {
            for (key in keys(descriptor)) {
                val addresses = ScannedKeyAddresses.of(key)
                assertEquals(descriptor, KeyAddresses.OtherSpendPaths, addresses)
                assertNotNull(addresses.unshownReason())
            }
        }
        assertTrue(ScannedKeyAddresses.of(keys(singleKey).single()) is KeyAddresses.Derived)
    }
}
