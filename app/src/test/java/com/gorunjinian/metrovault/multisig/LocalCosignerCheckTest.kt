package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.domain.manager.LocalCosignerCheck
import com.gorunjinian.metrovault.domain.manager.LocalCosigners
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ABANDON
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ACCOUNT_1
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.FORGED_FIRST_ADDRESS
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.HONEST_FIRST_ADDRESS
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.LEGAL
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.PASSPHRASE
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.STRANGER
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ZOO
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.parseSetup
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.wsh
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which cosigners of a multisig setup are keys saved on this phone. Import Multisig shows a
 * cosigner as "Local", and wallet creation registers the saved key for it, only when the saved
 * key's seed gives the extended public key the setup lists, at the path it lists: a setup can
 * write any key beside a saved key's fingerprint. Keys are the public BIP-39 test vectors.
 */
class LocalCosignerCheckTest {

    private val abandon = TestSeed(ABANDON)
    private val legal = TestSeed(LEGAL)
    private val zoo = TestSeed(ZOO)
    private val stranger = TestSeed(STRANGER)
    private val legalWithPassphrase = TestSeed(LEGAL, PASSPHRASE)

    private val savedAbandon = abandon.saved("key-abandon")

    private val honest = wsh(abandon.key(), legal.key(), zoo.key())

    /** ABANDON's fingerprint and path, beside STRANGER's key. */
    private val forged = wsh(abandon.key(xpub = stranger.xpub()), legal.key(), zoo.key())

    private fun parse(text: String, savedFingerprints: List<String> = listOf(abandon.fingerprint)) =
        parseSetup(text, savedFingerprints)

    private fun check(config: MultisigConfig, keys: List<WalletKeys>, sessionSeeds: Map<String, String> = emptyMap()) =
        LocalCosigners.check(config, keys, sessionSeeds::get)

    private fun proven(result: LocalCosignerCheck): MultisigConfig =
        (result as? LocalCosignerCheck.Proven)?.config ?: throw AssertionError("expected Proven, got $result")

    private fun firstAddress(config: MultisigConfig): String =
        when (val result = MultisigAddressService().generateMultisigAddress(config, 0, isChange = false, isTestnet = false)) {
            is Result.Success -> result.value.address
            is Result.Error -> throw AssertionError(result.error)
        }

    // ==================== Saved keys without a passphrase to ask for ====================

    @Test
    fun anHonestSetupShowsTheSavedKeyAsLocalWithItsAddresses() {
        val config = proven(check(parse(honest), listOf(savedAbandon)))

        assertEquals(listOf(true, false, false), config.cosigners.map { it.isLocal })
        assertEquals(listOf("key-abandon", null, null), config.cosigners.map { it.keyId })
        assertEquals(listOf(abandon.fingerprint), config.localKeyFingerprints)
        assertTrue(config.canSignHere)
        assertEquals(HONEST_FIRST_ADDRESS, firstAddress(config))
    }

    @Test
    fun aSavedKeysFingerprintBesideAnotherKeyIsRefused() {
        val parsed = parse(forged)
        // The parser goes by fingerprint alone, and the forged setup's addresses lack ABANDON's key
        assertTrue("premise", parsed.cosigners[0].isLocal)
        assertEquals("premise", FORGED_FIRST_ADDRESS, firstAddress(parsed))

        val result = check(parsed, listOf(savedAbandon))

        assertEquals(LocalCosignerCheck.WrongKey(parsed.cosigners[0]), result)
        assertEquals(
            "Key 73C5DA0A is saved on this phone, but it doesn't give the public key this setup lists " +
                "for it at m/48h/0h/0h/2h. Check the setup with your coordinator.",
            (result as LocalCosignerCheck.WrongKey).message
        )
    }

    @Test
    fun theSavedKeyListedAtAnotherPathIsRefused() {
        // ABANDON's account-0 key, written as account 1
        val atAccount1 = wsh(abandon.key(origin = "48h/0h/1h/2h"), legal.key(), zoo.key())
        assertTrue(check(parse(atAccount1), listOf(savedAbandon)) is LocalCosignerCheck.WrongKey)

        // ABANDON's account-1 key, written as account 0
        val account1Key = wsh(abandon.key(xpub = abandon.xpub(ACCOUNT_1)), legal.key(), zoo.key())
        assertTrue(check(parse(account1Key), listOf(savedAbandon)) is LocalCosignerCheck.WrongKey)
    }

    @Test
    fun theCheckIgnoresTheLocalMarksItIsGiven() {
        // A config that marks the forged cosigner local, with the saved key's id, is still refused
        // (createMultisigWallet itself: MultisigKeyBindingTest)
        val marked = parse(forged).let { config ->
            config.copy(cosigners = config.cosigners.mapIndexed { i, c -> if (i == 0) c.copy(keyId = "key-abandon") else c })
        }
        assertTrue(check(marked, listOf(savedAbandon)) is LocalCosignerCheck.WrongKey)

        // ...and cosigners marked local with no saved key behind them are not
        val allMarked = parse(honest, emptyList()).let { config ->
            config.copy(
                cosigners = config.cosigners.map { it.copy(isLocal = true, keyId = "made-up") },
                localKeyFingerprints = config.cosigners.map { it.fingerprint }
            )
        }
        val config = proven(check(allMarked, listOf(savedAbandon)))
        assertEquals(listOf("key-abandon", null, null), config.cosigners.map { it.keyId })
        assertEquals(listOf(abandon.fingerprint), config.localKeyFingerprints)
    }

    @Test
    fun aSetupWithNoSavedKeyIsUnchangedButNothingIsLocal() {
        val config = proven(check(parse(forged, emptyList()), emptyList()))
        assertEquals(listOf(false, false, false), config.cosigners.map { it.isLocal })
        assertTrue(config.localKeyFingerprints.isEmpty())
    }

    @Test
    fun aSeedListedTwiceMustGiveBothKeys() {
        val bothAccounts = wsh(abandon.key(), abandon.key("48h/0h/1h/2h", abandon.xpub(ACCOUNT_1)), zoo.key())
        val config = proven(check(parse(bothAccounts), listOf(savedAbandon)))
        assertEquals(listOf("key-abandon", "key-abandon", null), config.cosigners.map { it.keyId })

        val secondForged = wsh(abandon.key(), abandon.key("48h/0h/1h/2h", stranger.xpub()), zoo.key())
        val parsed = parse(secondForged)
        assertEquals(LocalCosignerCheck.WrongKey(parsed.cosigners[1]), check(parsed, listOf(savedAbandon)))
    }

    @Test
    fun coordinatorExportsOfTheRealKeysStillProve() {
        val zpub = DeterministicWallet.Zpub
        val body = wsh(abandon.key(), legal.key(), zoo.key())
        val setups = listOf(
            // Origins with h or ', keys as xpub or SLIP-132 Zpub, children <0;1>/* or /0/*, checksums
            body,
            "$body#${Descriptor.checksum(body)}",
            wsh(abandon.key("48'/0'/0'/2'"), legal.key("48'/0'/0'/2'"), zoo.key("48'/0'/0'/2'")),
            wsh(
                abandon.key(xpub = abandon.xpub(prefix = zpub)),
                legal.key(xpub = legal.xpub(prefix = zpub)),
                zoo.key(xpub = zoo.xpub(prefix = zpub))
            ),
            wsh(abandon.key(children = "/0/*"), legal.key(children = "/0/*"), zoo.key(children = "/0/*")),
            // A Coldcard setup file, uppercase fingerprints
            listOf(abandon, legal, zoo).joinToString(
                "\n",
                prefix = "# Coldcard Multisig setup file\nName: Vault\nPolicy: 2 of 3\nFormat: P2WSH\n\n"
            ) { "Derivation: m/48'/0'/0'/2'\n${it.fingerprint.uppercase()}: ${it.xpub(prefix = zpub)}" },
            // A BSMS record
            "BSMS 1.0\n$body#${Descriptor.checksum(body)}\n/0/*,/1/*\n$HONEST_FIRST_ADDRESS"
        )
        for (setup in setups) {
            val config = (check(parse(setup), listOf(savedAbandon)) as? LocalCosignerCheck.Proven)?.config
                ?: throw AssertionError("refused: $setup")
            assertEquals(setup, listOf(true, false, false), config.cosigners.map { it.isLocal })
            assertEquals(setup, HONEST_FIRST_ADDRESS, firstAddress(config))
        }
    }

    // ==================== Saved keys whose wallets ask for the passphrase ====================

    private val withPassphraseSetup = wsh(abandon.key(), legalWithPassphrase.key(), zoo.key())

    @Test
    fun aKeyThatAsksForItsPassphraseIsLocalOnlyOnceItIsEntered() {
        val saved = legalWithPassphrase.saved("key-p", savePassphrase = false)
        val parsed = parse(withPassphraseSetup, listOf(legalWithPassphrase.fingerprint))

        val waiting = check(parsed, listOf(saved)) as LocalCosignerCheck.NeedsPassphrase
        assertEquals("key-p", waiting.key.keyId)
        assertEquals(legalWithPassphrase.fingerprint, waiting.key.fingerprint)
        assertEquals(legalWithPassphrase.words, waiting.key.mnemonic)
        assertEquals(parsed.cosigners[1], waiting.cosigner)
        assertEquals(listOf(false, false, false), waiting.config.cosigners.map { it.isLocal })
        assertTrue(waiting.config.localKeyFingerprints.isEmpty())

        // Another passphrase gives another seed, which proves nothing either way
        val otherPassphrase = TestSeed(LEGAL, "Throwaway passphrase 7")
        assertTrue(check(parsed, listOf(saved), mapOf("key-p" to otherPassphrase.seedHex)) is LocalCosignerCheck.NeedsPassphrase)

        val config = proven(check(parsed, listOf(saved), mapOf("key-p" to legalWithPassphrase.seedHex)))
        assertEquals(listOf(null, "key-p", null), config.cosigners.map { it.keyId })
        assertEquals(listOf(legalWithPassphrase.fingerprint), config.localKeyFingerprints)
    }

    @Test
    fun aForgedSlotUnderAPassphraseKeyIsRefusedOnceItIsEntered() {
        val saved = legalWithPassphrase.saved("key-p", savePassphrase = false)
        val parsed = parse(wsh(abandon.key(), legalWithPassphrase.key(xpub = stranger.xpub()), zoo.key()), listOf(legalWithPassphrase.fingerprint))

        assertTrue(check(parsed, listOf(saved)) is LocalCosignerCheck.NeedsPassphrase)
        assertEquals(
            LocalCosignerCheck.WrongKey(parsed.cosigners[1]),
            check(parsed, listOf(saved), mapOf("key-p" to legalWithPassphrase.seedHex))
        )
    }

    @Test
    fun aKeyThatSavesItsPassphraseIsCheckedWithoutAsking() {
        val saved = legalWithPassphrase.saved("key-p", savePassphrase = true)
        val config = proven(check(parse(withPassphraseSetup, listOf(legalWithPassphrase.fingerprint)), listOf(saved)))
        assertEquals(listOf(null, "key-p", null), config.cosigners.map { it.keyId })

        val forgedSlot = wsh(abandon.key(), legalWithPassphrase.key(xpub = stranger.xpub()), zoo.key())
        assertTrue(check(parse(forgedSlot, listOf(legalWithPassphrase.fingerprint)), listOf(saved)) is LocalCosignerCheck.WrongKey)
    }

    @Test
    fun aWrongKeyIsRefusedBeforeAnyPassphraseIsAskedFor() {
        val keys = listOf(savedAbandon, legalWithPassphrase.saved("key-p", savePassphrase = false))
        val parsed = parse(
            wsh(abandon.key(xpub = stranger.xpub()), legalWithPassphrase.key(), zoo.key()),
            keys.map { it.fingerprint }
        )
        assertEquals(LocalCosignerCheck.WrongKey(parsed.cosigners[0]), check(parsed, keys))
    }

    // ==================== The binding check and the refusal ====================

    @Test
    fun aKeyProvesOnlyTheCosignerItGives() {
        // What refreshMultisigKeyBindings is given to ask (the refresh itself: MultisigKeyBindingTest)
        val honestCosigner = parse(honest).cosigners[0]
        val forgedCosigner = parse(forged).cosigners[0]

        assertTrue(LocalCosigners.proves(savedAbandon, honestCosigner, sessionSeed = null))
        assertFalse(LocalCosigners.proves(savedAbandon, forgedCosigner, sessionSeed = null))
        assertFalse(LocalCosigners.proves(zoo.saved("key-zoo"), honestCosigner, sessionSeed = null))

        // A key that keeps only its base seed proves with the full seed it was created from
        val saved = legalWithPassphrase.saved("key-p", savePassphrase = false)
        val cosigner = parse(withPassphraseSetup).cosigners[1]
        assertFalse(LocalCosigners.proves(saved, cosigner, sessionSeed = null))
        assertTrue(LocalCosigners.proves(saved, cosigner, sessionSeed = legalWithPassphrase.seedHex))
    }

    @Test
    fun theRefusalNeverEchoesTheSetupsOriginText() {
        // The parser refuses an origin that isn't a path of indexes, but a setup stored before it did
        // may hold any text up to ']', and Verify & Register checks stored setups. The refusal names
        // only a path it read
        val honestConfig = parse(honest)
        fun refusal(origin: String) = (check(
            honestConfig.copy(cosigners = honestConfig.cosigners.mapIndexed { i, c -> if (i == 0) c.copy(derivationPath = origin) else c }),
            listOf(savedAbandon)
        ) as LocalCosignerCheck.WrongKey).message

        assertEquals(
            "Key 73C5DA0A is saved on this phone, but it doesn't give the public key this setup lists " +
                "for it. Check the setup with your coordinator.",
            refusal("48h/0h/0h/2h/Send your coins to the address below")
        )
        // No origin path at all, and a path spelled with ': the app writes what it read, with h
        assertFalse(refusal("").contains(" at "))
        assertTrue(refusal("48'/0'/1'/2'").contains(" at m/48h/0h/1h/2h."))
    }
}
