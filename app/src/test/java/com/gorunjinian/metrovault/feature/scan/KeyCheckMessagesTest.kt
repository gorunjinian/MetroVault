package com.gorunjinian.metrovault.feature.scan

import com.gorunjinian.metrovault.domain.service.scan.KeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.KeyCheck
import com.gorunjinian.metrovault.domain.service.scan.KeyDetailsReason
import com.gorunjinian.metrovault.domain.service.scan.KeyIssue
import com.gorunjinian.metrovault.domain.service.scan.KeyOwnership
import com.gorunjinian.metrovault.domain.service.scan.ScanNetwork
import com.gorunjinian.metrovault.domain.service.scan.ScannedExtendedKey
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the key-check screen says about each scanned key, and in what order it shows them. */
class KeyCheckMessagesTest {

    private val wallet = CheckedWallet("Savings", KeyPath("m/84'/0'/0'"), "73c5da0a")

    private val zpub = "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs"
    private val accountKey = ScannedExtendedKey(zpub, "73c5da0a", "84'/0'/0'", ScanNetwork.MAINNET)

    private fun check(ownership: KeyOwnership, key: ScannedExtendedKey = accountKey) = KeyCheck(key, ownership)

    @Test
    fun `the open account's key with nothing wrong matches`() {
        val verdict = check(KeyOwnership.WalletAccount(emptySet())).verdict(wallet)
        assertEquals(KeyVerdictTone.MATCH, verdict.tone)
        assertEquals("Matches this wallet", verdict.title)
        assertEquals(
            "It's the account key of \"Savings\" at m/84'/0'/0'. A watch-only wallet built from it shows this wallet's addresses.",
            verdict.body
        )
        assertTrue(verdict.issues.isEmpty())
    }

    @Test
    fun `the open account's key with issues lists each, in a fixed order`() {
        val key = accountKey.copy(network = ScanNetwork.TESTNET, derivationPath = "84'/0'/1'")
        val verdict = check(KeyOwnership.WalletAccount(setOf(KeyIssue.ORIGIN, KeyIssue.NETWORK)), key).verdict(wallet)
        assertEquals(KeyVerdictTone.CAUTION, verdict.tone)
        assertEquals("This wallet's key, but…", verdict.title)
        assertEquals("It's the account key of \"Savings\" at m/84'/0'/0', but:", verdict.body)
        assertEquals(
            listOf(
                "It's encoded for testnet, so a watch-only wallet built from it shows testnet addresses, not mainnet ones.",
                "Its origin says [73c5da0a/84'/0'/1'], but it's [73c5da0a/84'/0'/0']. " +
                    "PSBTs built from it would point signers at the wrong key."
            ),
            verdict.issues
        )
    }

    @Test
    fun `an address type mismatch names both types`() {
        val key = accountKey.copy(descriptorScript = ScriptType.P2TR)
        val verdict = check(KeyOwnership.WalletAccount(setOf(KeyIssue.ADDRESS_TYPE)), key).verdict(wallet)
        assertEquals(
            listOf(
                "It's labeled for Taproot addresses, but its path is for Native SegWit ones, so a watch-only " +
                    "wallet would show other addresses."
            ),
            verdict.issues
        )
    }

    @Test
    fun `a branch outside receive and change is named`() {
        val key = accountKey.copy(childPath = "5/*")
        val verdict = check(KeyOwnership.WalletAccount(setOf(KeyIssue.BRANCH)), key).verdict(wallet)
        assertEquals(
            listOf(
                "It derives addresses at /5/*, outside the receive (0) and change (1) branches, so a " +
                    "watch-only wallet would show other addresses."
            ),
            verdict.issues
        )
    }

    @Test
    fun `a foreign key in the same scan cautions the match`() {
        val verdict = check(KeyOwnership.WalletAccount(setOf(KeyIssue.FOREIGN_KEY))).verdict(wallet)
        assertEquals(KeyVerdictTone.CAUTION, verdict.tone)
        assertEquals("This wallet's key, but…", verdict.title)
        assertEquals(
            listOf(
                "This QR code also holds a key that isn't from this wallet. A watch-only wallet built from the " +
                    "whole code could show addresses this wallet can't spend from."
            ),
            verdict.issues
        )
    }

    @Test
    fun `another key of the same seed says where it sits`() {
        val other = check(KeyOwnership.SameSeed(KeyPath("m/86'/0'/0'"), emptySet())).verdict(wallet)
        assertEquals(KeyVerdictTone.INFO, other.tone)
        assertEquals("From this wallet's seed", other.title)
        assertEquals(
            "It's another key of this wallet's seed, at m/86'/0'/0'. \"Savings\" uses m/84'/0'/0', so a " +
                "watch-only wallet built from this key shows other addresses.",
            other.body
        )
        assertEquals(
            "It's a multisig cosigner key of this wallet's seed, at m/48'/0'/0'/2'. \"Savings\" uses m/84'/0'/0'.",
            check(KeyOwnership.SameSeed(KeyPath("m/48'/0'/0'/2'"), emptySet())).verdict(wallet).body
        )
        assertEquals(
            "It's the master key of this wallet's seed. \"Savings\" uses m/84'/0'/0'.",
            check(KeyOwnership.SameSeed(KeyPath.empty, emptySet())).verdict(wallet).body
        )
    }

    @Test
    fun `a forged origin and a foreign key are told apart`() {
        val forged = check(KeyOwnership.ClaimMismatch(KeyPath("m/84'/0'/0'"))).verdict(wallet)
        assertEquals(KeyVerdictTone.MISMATCH, forged.tone)
        assertEquals(
            "Its origin says it's this wallet's key at m/84'/0'/0' (73C5DA0A), but that key is a different " +
                "one. The origin was mistyped or forged, so don't build a watch-only wallet from it.",
            forged.body
        )
        assertTrue(check(KeyOwnership.ClaimMismatch(KeyPath.empty)).verdict(wallet).body.contains("wallet's master key"))

        val foreign = check(KeyOwnership.NotOurs).verdict(wallet)
        assertEquals(KeyVerdictTone.NOT_OURS, foreign.tone)
        assertEquals("Not from this wallet", foreign.title)
    }

    @Test
    fun `the facts show the key as it was written`() {
        assertEquals(
            listOf(
                KeyFact("Key", "zpub6rFR7y4Q…2AGutZYs", isCode = true),
                KeyFact("Origin", "[73c5da0a/84'/0'/0']", isCode = true),
                KeyFact("Network", "Mainnet"),
                KeyFact("Type", "Native SegWit")
            ),
            accountKey.facts()
        )

        val bare = ScannedExtendedKey("xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz", null, null, ScanNetwork.MAINNET, childPath = "<0;1>/*")
        assertEquals(
            listOf(
                KeyFact("Key", shortKey(bare.xpub), isCode = true),
                KeyFact("Origin", "Not given"),
                KeyFact("Network", "Mainnet"),
                KeyFact("Type", "Not stated"),
                KeyFact("Derives", "/<0;1>/*")
            ),
            bare.facts()
        )
    }

    @Test
    fun `an origin is normalized, and a fingerprint alone claims the master key`() {
        assertEquals("[73c5da0a/84'/0'/0']", accountKey.copy(derivationPath = "84h/0h/0h").originText())
        assertEquals("[73c5da0a]", accountKey.copy(derivationPath = null).originText())
        assertNull(accountKey.copy(fingerprint = null).originText())
    }

    @Test
    fun `the claimed address type comes from the descriptor, then the version`() {
        assertEquals("Native SegWit", accountKey.claimedAddressType())
        assertEquals("Taproot", accountKey.copy(descriptorScript = ScriptType.P2TR).claimedAddressType())
        assertEquals("Nested SegWit", accountKey.copy(xpub = "ypub6Ww3ibxVfGzLrAH1PNcjyAWenMTbbAosGNB6VvmSEgytSER9azLDWCxoJwW7Ke7icmizBMXrzBx9979FfaHxHcrArf3zbeJJJUZPf663zsP").claimedAddressType())
        assertEquals("Native SegWit multisig", accountKey.copy(xpub = "Zpub74Jru6aftwwHxCUCWEvP6DgrfFsdA4U6ZRtQ5i8qJpMcC39yZGv3egBhQfV3MS9pZtH5z8iV5qWkJsK6ESs6mSzt4qvGhzJxPeeVS2e1zUG").claimedAddressType())
        assertNull(accountKey.copy(xpub = "xpub6example").claimedAddressType())
    }

    @Test
    fun `the open account's key comes first, the rest fold away`() {
        val sameSeed1 = check(KeyOwnership.SameSeed(KeyPath("m/44'/0'/0'"), emptySet()))
        val sameSeed2 = check(KeyOwnership.SameSeed(KeyPath("m/86'/0'/0'"), emptySet()))
        val match = check(KeyOwnership.WalletAccount(emptySet()))
        val layout = arrangeKeyChecks(listOf(sameSeed1, match, sameSeed2))
        assertEquals(listOf(match), layout.shown)
        assertEquals(listOf(sameSeed1, sameSeed2), layout.more)
        assertEquals("2 more keys from this seed", moreKeysLabel(layout.more))
    }

    @Test
    fun `a forged origin is never folded away`() {
        val match = check(KeyOwnership.WalletAccount(emptySet()))
        val forged = check(KeyOwnership.ClaimMismatch(KeyPath("m/49'/0'/0'")))
        val sameSeed = check(KeyOwnership.SameSeed(KeyPath("m/44'/0'/0'"), emptySet()))
        val layout = arrangeKeyChecks(listOf(sameSeed, forged, match))
        assertEquals(listOf(match, forged), layout.shown)
        assertEquals(listOf(sameSeed), layout.more)
        assertEquals("1 more key from this seed", moreKeysLabel(layout.more))
    }

    @Test
    fun `next to a match, a foreign key is never folded away`() {
        val match = check(KeyOwnership.WalletAccount(setOf(KeyIssue.FOREIGN_KEY)))
        val foreign = check(KeyOwnership.NotOurs)
        val forged = check(KeyOwnership.ClaimMismatch(KeyPath("m/49'/0'/0'")))
        val sameSeed = check(KeyOwnership.SameSeed(KeyPath("m/44'/0'/0'"), emptySet()))
        val layout = arrangeKeyChecks(listOf(foreign, sameSeed, forged, match))
        assertEquals(listOf(match, forged, foreign), layout.shown)
        assertEquals(listOf(sameSeed), layout.more)
        assertEquals("1 more key from this seed", moreKeysLabel(layout.more))
    }

    @Test
    fun `with no match, the worst problem leads`() {
        val foreign1 = check(KeyOwnership.NotOurs)
        val foreign2 = check(KeyOwnership.NotOurs)
        val layout = arrangeKeyChecks(listOf(foreign1, foreign2))
        assertEquals(listOf(foreign1), layout.shown)
        assertEquals("1 more key, not from this wallet", moreKeysLabel(layout.more))

        val mixed = listOf(foreign2, check(KeyOwnership.SameSeed(KeyPath("m/44'/0'/0'"), emptySet())))
        assertEquals("2 more keys", moreKeysLabel(mixed))
        assertTrue(arrangeKeyChecks(emptyList()).shown.isEmpty())
    }

    // ==================== Key details, with no wallet ====================

    @Test
    fun `key details say they weren't checked, and how to check them`() {
        assertEquals(
            "Add a single-signature wallet on its network to see if it's yours.",
            keyDetailsNote(KeyDetailsReason.NO_WALLET_CAN_CHECK, several = false)
        )
        assertEquals(
            "Add a single-signature wallet on their network to see if they're yours.",
            keyDetailsNote(KeyDetailsReason.NO_WALLET_CAN_CHECK, several = true)
        )
        // Wallets could check it, but none has its fingerprint: say how to check it anyway
        assertEquals(
            "None of your wallets have the fingerprint this key names. To check it anyway, open a wallet and " +
                "scan it with that wallet's Scan button.",
            keyDetailsNote(KeyDetailsReason.NO_WALLET_HAS_FINGERPRINT, several = false)
        )
        assertEquals(
            "None of your wallets have the fingerprints these keys name. To check them anyway, open a wallet " +
                "and scan them with that wallet's Scan button.",
            keyDetailsNote(KeyDetailsReason.NO_WALLET_HAS_FINGERPRINT, several = true)
        )
    }

    @Test
    fun `missing addresses say why`() {
        assertNull(KeyAddresses.Derived("bc1qa", "bc1qb", ScriptType.P2WPKH).unshownReason())
        assertEquals(
            "This key doesn't say which address type it's for, so its addresses can't be shown.",
            KeyAddresses.UnknownType.unshownReason()
        )
        assertEquals(
            "It derives addresses at /2/*, outside the receive (0) and change (1) branches, so they aren't shown.",
            KeyAddresses.OtherBranch("2/*").unshownReason()
        )
        for (reason in listOf(KeyAddresses.Multisig, KeyAddresses.Unreadable)) {
            assertTrue("$reason", !reason.unshownReason().isNullOrBlank())
        }
    }

    @Test
    fun `an address path starts at the key's origin, when it names one`() {
        assertEquals("m/84'/0'/0'/0/0", accountKey.addressPath(branch = 0))
        assertEquals("m/84'/0'/0'/1/0", accountKey.addressPath(branch = 1))
        assertEquals("m/84'/0'/0'/0/0", accountKey.copy(derivationPath = "84h/0h/0h").addressPath(branch = 0))
        // No origin, or the master key's: relative to the key itself
        assertEquals("…/0/0", accountKey.copy(fingerprint = null, derivationPath = null).addressPath(branch = 0))
        assertEquals("…/1/0", accountKey.copy(derivationPath = null).addressPath(branch = 1))
    }

    @Test
    fun `folded keys are counted`() {
        assertEquals("1 more key", moreKeysLabel(1))
        assertEquals("3 more keys", moreKeysLabel(3))
    }

    @Test
    fun `standard paths name their address type`() {
        assertEquals("Legacy", addressTypeAt(KeyPath("m/44'/0'/0'")))
        assertEquals("Nested SegWit", addressTypeAt(KeyPath("m/49'/1'/0'")))
        assertEquals("Taproot", addressTypeAt(KeyPath("m/86'/0'/0'")))
        assertEquals("Nested SegWit multisig", addressTypeAt(KeyPath("m/48'/0'/0'/1'")))
        assertEquals("Native SegWit multisig", addressTypeAt(KeyPath("m/48'/0'/0'/2'")))
        assertNull(addressTypeAt(KeyPath("m/0'/1")))
        assertNull(addressTypeAt(KeyPath.empty))
    }
}
