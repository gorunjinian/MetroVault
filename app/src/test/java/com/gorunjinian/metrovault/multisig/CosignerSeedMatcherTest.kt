package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseSeeds
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeed
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatch
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatcher
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A multisig cosigner whose seed stays off the phone: a scanned seed signs only once it proves to
 * derive exactly the key the registered setup lists for that cosigner, the way a 2-of-3 council
 * member signs with a SeedQR card. The fingerprint alone (4 bytes) never decides.
 */
class CosignerSeedMatcherTest {

    private val accountPath = KeyPath("m/48'/1'/0'/2'")

    private inner class Signer(phrase: String, passphrase: String = "", rule: PassphraseRule = PassphraseRule.BIP39) {
        val words = phrase.split(" ")
        val master = DeterministicWallet.generate(PassphraseSeeds.seed(words, passphrase, rule))
        val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
        val account = master.derivePrivateKey(accountPath).extendedPublicKey
        fun key(branch: Long, index: Long): PublicKey = account.derivePublicKey(listOf(branch, index)).publicKey
        fun cosigner(path: String = "48h/1h/0h/2h", prefix: Int = DeterministicWallet.tpub) = CosignerInfo(
            xpub = DeterministicWallet.encode(account, prefix),
            fingerprint = Descriptor.formatFingerprint(fingerprint),
            derivationPath = path,
            isLocal = false,
            isExternal = true
        )
    }

    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val c = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

    private fun match(signer: Signer, candidates: List<CosignerInfo>, passphrase: String = "") =
        CosignerSeedMatcher.match(signer.words, passphrase, candidates)

    @Test
    fun aSeedMatchesTheCosignerItDerives() {
        val result = match(a, listOf(b.cosigner(), a.cosigner()))
        assertTrue("$result", result is CosignerSeedMatch.Found)
        assertEquals(a.cosigner(), (result as CosignerSeedMatch.Found).key.cosigner)
    }

    @Test
    fun slip132KeysAndEveryPathSpellingMatch() {
        for (cosigner in listOf(
            a.cosigner("m/48'/1'/0'/2'", DeterministicWallet.Vpub),
            a.cosigner("48H/1H/0H/2H", DeterministicWallet.tpub),
            a.cosigner("48'/1'/0'/2'", DeterministicWallet.xpub)
        )) {
            assertTrue("${cosigner.derivationPath} ${cosigner.xpub.take(4)}", match(a, listOf(cosigner)) is CosignerSeedMatch.Found)
        }
    }

    @Test
    fun aParsedCoordinatorDescriptorMatchesItsSeed() {
        // The import screen's path: checksummed descriptor text, as Sparrow exports it, through the parser
        for ((origin, prefix) in listOf("48h/1h/0h/2h" to DeterministicWallet.tpub, "48'/1'/0'/2'" to DeterministicWallet.Vpub)) {
            val keys = listOf(a, b).map { signer ->
                "[${Descriptor.formatFingerprint(signer.fingerprint)}/$origin]${DeterministicWallet.encode(signer.account, prefix)}/<0;1>/*"
            }
            val body = "wsh(sortedmulti(2,${keys.joinToString(",")}))"
            val parsed = MultisigDescriptorParser().parse("$body#${Descriptor.checksum(body)}", emptyList())
            val cosigners = (parsed as Result.Success).value.config.cosigners

            val found = match(b, cosigners) as CosignerSeedMatch.Found
            assertEquals(Descriptor.formatFingerprint(b.fingerprint), found.key.cosigner.fingerprint)
        }
    }

    /**
     * A cosigner made in MetroVault before v4.0.0 with a passphrase NFKD changes: that version
     * hashed it as typed (#111). Read that way, the seed derives the listed key, so it signs.
     */
    @Test
    fun aCosignerMadeBeforeV4MatchesWithThePassphraseItWasMadeWith() {
        val passphrase = "caf\u00e9"
        val preV4 = Signer(b.words.joinToString(" "), passphrase, PassphraseRule.PRE_V4)
        val bip39 = Signer(b.words.joinToString(" "), passphrase)
        assertTrue("premise: the rules give different keys", preV4.fingerprint != bip39.fingerprint)

        val found = match(preV4, listOf(a.cosigner(), preV4.cosigner()), passphrase) as CosignerSeedMatch.Found
        assertEquals(preV4.cosigner(), found.key.cosigner)

        // A cosigner made since v4.0.0 still matches under BIP-39 only
        val current = match(bip39, listOf(bip39.cosigner()), passphrase) as CosignerSeedMatch.Found
        assertEquals(bip39.cosigner(), current.key.cosigner)
        // and neither reading is a cosigner the wallet doesn't list: the BIP-39 fingerprint is reported
        assertEquals(
            CosignerSeedMatch.NotACosigner(Descriptor.formatFingerprint(bip39.fingerprint)),
            match(bip39, listOf(a.cosigner()), passphrase)
        )
    }

    @Test
    fun anotherSeedIsNotACosignerAndSaysItsFingerprint() {
        val result = match(c, listOf(a.cosigner(), b.cosigner()))
        assertEquals(CosignerSeedMatch.NotACosigner(Descriptor.formatFingerprint(c.fingerprint)), result)
    }

    @Test
    fun onlyTheCosignersAskedForCount() {
        // a is a cosigner of the wallet, but a saved key signs for it, so it isn't asked for
        assertTrue(match(a, listOf(b.cosigner())) is CosignerSeedMatch.NotACosigner)
    }

    @Test
    fun theRightFingerprintWithAnotherKeyIsWrongKey() {
        // The setup claims a's fingerprint for b's key: a fingerprint is no proof
        val forged = b.cosigner().copy(fingerprint = a.cosigner().fingerprint)
        assertEquals(CosignerSeedMatch.WrongKey(forged), match(a, listOf(forged)))

        // a's own key, but listed under another account than the one it was exported from
        val wrongPath = a.cosigner("48h/1h/1h/2h")
        assertEquals(CosignerSeedMatch.WrongKey(wrongPath), match(a, listOf(wrongPath)))
    }

    @Test
    fun halfOfTheListedKeyIsWrongKey() {
        // An xpub is a public key and a chain code, and both decide the wallet's addresses. A setup
        // with either one swapped is another wallet's, whatever the other half says
        val halves = mapOf(
            "another chain code" to a.account.copy(chaincode = b.account.chaincode),
            "another public key" to a.account.copy(publickeybytes = b.account.publickeybytes),
        )
        for ((label, forgedKey) in halves) {
            val forged = a.cosigner().copy(xpub = DeterministicWallet.encode(forgedKey, DeterministicWallet.tpub))
            assertEquals(label, CosignerSeedMatch.WrongKey(forged), match(a, listOf(forged)))
        }
    }

    @Test
    fun anUnreadableSetupKeyNeverMatches() {
        val broken = a.cosigner().copy(xpub = "not-an-xpub")
        assertEquals(CosignerSeedMatch.WrongKey(broken), match(a, listOf(broken)))
    }

    @Test
    fun aPassphraseSeedMatchesOnlyWithItsPassphrase() {
        val withPassphrase = Signer(a.words.joinToString(" "), passphrase = "council")
        val cosigner = withPassphrase.cosigner()

        assertTrue(match(a, listOf(cosigner)) is CosignerSeedMatch.NotACosigner)
        assertTrue(match(a, listOf(cosigner), passphrase = "Council") is CosignerSeedMatch.NotACosigner)
        assertTrue(match(a, listOf(cosigner), passphrase = "council") is CosignerSeedMatch.Found)
    }

    /** A 2-of-3 wsh(sortedmulti) spend of the receive address at index 0, naming all three keys. */
    private fun councilSpend(): Psbt {
        val signers = listOf(a, b, c)
        val witnessScript = Script.createMultiSigMofN(2, signers.map { it.key(0, 0) }.sortedBy { it.value.toHex() })
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffeL)),
            listOf(TxOut(Satoshi(90_000), Script.pay2wpkh(c.key(1, 0)))),
            0
        )
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            TxOut(Satoshi(100_000), Script.pay2wsh(witnessScript)), null, null, emptyMap(),
            signers.associate { it.key(0, 0) to KeyPathWithMaster(it.fingerprint, accountPath.append(listOf(0L, 0L))) },
            null, witnessScript, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        return Psbt(
            Global(0, tx, emptyList(), emptyList()),
            listOf(input),
            listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()))
        )
    }

    @Test
    fun theMatchedKeySignsAsItsCosignerOnly() {
        val found = match(a, listOf(a.cosigner(), b.cosigner())) as CosignerSeedMatch.Found

        val result = found.key.sign(councilSpend(), trustWitnessUtxo = false)

        assertTrue("$result", result is Either.Right)
        val signed = (result as Either.Right).value
        assertTrue(signed.refusals.isEmpty())
        assertEquals(setOf(a.key(0, 0)), signed.psbt.inputs.single().partialSigs.keys)
    }

    @Test
    fun aSeedNeverPrintsItsWordsOrPassphrase() {
        val text = CosignerSeed(a.words, "council").toString()
        assertFalse(a.words.any { it in text })
        assertFalse("council" in text)

        val found = match(a, listOf(a.cosigner())) as CosignerSeedMatch.Found
        assertFalse(a.words.any { it in found.key.toString() })
    }
}
