package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ABANDON
import com.gorunjinian.metrovault.multisig.TestSeed
import com.gorunjinian.metrovault.storage.RamContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The seed of an entered passphrase takes a while to derive, and the lock can clear the session
 * seeds meanwhile (#88). A seed finished after that is not kept, under either passphrase rule
 * (#111), and one finished in time is, under the rule that gives the key.
 */
class PassphraseManagerLateSeedTest {

    // The vault is never read: storeSessionSeed is given the words
    private val manager = PassphraseManager(SecureStorage(RamContext()), BitcoinService())

    private val ascii = TestSeed(ABANDON, "passphrase")
    private val accented = TestSeed(ABANDON, ACCENTED)
    private val accentedPreV4 = TestSeed(ABANDON, ACCENTED, PassphraseRule.PRE_V4)

    private fun enter(passphrase: String, seed: TestSeed, since: Long) =
        manager.storeSessionSeed(KEY, seed.words, passphrase, seed.fingerprint, since)

    @Test
    fun aSeedDerivedBeforeALockIsNotKeptAfterIt() {
        manager.clearAll() // the app is locked while the seed is derived
        enter("passphrase", ascii, since = NEVER_CLEARED)

        assertNull(manager.getSessionKeySeed(KEY))
    }

    @Test
    fun aLateSeedOfThePreV4RuleLeavesNoMarkOfTheRule() {
        manager.clearAll()
        enter(ACCENTED, accentedPreV4, since = NEVER_CLEARED)
        assertNull(manager.getSessionKeySeed(KEY))

        // The next session's seed for the key is under the BIP-39 rule, and says so
        enter(ACCENTED, accented, since = 1)
        assertEquals(accented.seedHex, manager.getSessionKeySeed(KEY))
        assertFalse(manager.usesPreV4Rule(KEY))
    }

    @Test
    fun aLateSeedLeavesTheNextSessionsSeedAlone() {
        manager.clearAll()
        enter("passphrase", ascii, since = 1)
        enter(ACCENTED, accentedPreV4, since = NEVER_CLEARED)

        assertEquals(ascii.seedHex, manager.getSessionKeySeed(KEY))
        assertFalse(manager.usesPreV4Rule(KEY))
    }

    @Test
    fun withNoLockTheSeedIsKeptUnderTheRuleThatGivesTheKey() {
        enter(ACCENTED, accented, since = NEVER_CLEARED)
        assertEquals(accented.seedHex, manager.getSessionKeySeed(KEY))
        assertFalse(manager.usesPreV4Rule(KEY))

        enter(ACCENTED, accentedPreV4, since = NEVER_CLEARED)
        assertEquals(accentedPreV4.seedHex, manager.getSessionKeySeed(KEY))
        assertTrue(manager.usesPreV4Rule(KEY))
    }

    private companion object {
        const val KEY = "key"

        /** "café" with é as one character, which NFKD changes. */
        const val ACCENTED = "caf\u00e9"

        /** The clear count of a manager whose session seeds were never cleared. */
        const val NEVER_CLEARED = 0L
    }
}
