package com.gorunjinian.metrovault.bitcoin.silentpayments

import com.gorunjinian.metrovault.data.model.SilentPaymentError
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentSender
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.silentpayments.SilentPaymentAddress
import com.gorunjinian.vaultovich.silentpayments.SilentPayments
import com.gorunjinian.vaultovich.silentpayments.SilentPayments.EligibleInputKey
import com.gorunjinian.vaultovich.silentpayments.SilentPayments.RecipientKeys
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A silent-payment output's script is derived when it is signed, so the PSBT can't say anything
 * else about it. An output that pays a silent-payment address but already holds another script is
 * refused, never given the derived one: the review could have shown that script as the wallet's
 * change while the signed transaction paid the recipient (#71).
 */
class SilentPaymentOutputClaimTest {
    private val standardAddress =
        "sp1qqgste7k9hx0qftg6qmwlkqtwuy6cycyavzmzj85c6qdfhjdpdjtdgqjuexzk6murw56suy3e0rd2cgqvycxttddwsvgxe2usfpxumr70xc9pkqwv"

    private val seed = MnemonicCode.toSeed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), ""
    )
    private val master = DeterministicWallet.generate(seed)
    private val account = SeedAccount(master, "m/84'/1'/0'")
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val recipient = SilentPaymentAddress.decode(standardAddress)
    private val op0 = OutPoint(TxId(ByteVector32("0101010101010101010101010101010101010101010101010101010101010101")), 0L)

    private fun key(branch: Int, index: Int) = master.derivePrivateKey(KeyPath("m/84'/1'/0'/$branch/$index"))
    private fun claim(branch: Int, index: Int): Map<PublicKey, KeyPathWithMaster> =
        mapOf(key(branch, index).publicKey to KeyPathWithMaster(fingerprint, KeyPath("m/84'/1'/0'/$branch/$index")))

    /** The wallet's own change script at 1/0, which output 1 claims. */
    private val changeScript = Script.write(Script.pay2wpkh(key(1, 0).publicKey)).byteVector()
    private val payment = TxOut(Satoshi(10_000), Script.pay2wpkh(DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey))

    private val walletInput: Input = Input.WitnessInput.PartiallySignedWitnessInput(
        TxOut(Satoshi(100_000), Script.write(Script.pay2wpkh(key(0, 0).publicKey)).byteVector()), null, null, emptyMap(),
        claim(0, 0), null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
    )

    private val spInfo = DataEntry(ByteVector("09"), ByteVector(recipient.scanPubKey.value.toByteArray() + recipient.spendPubKey.value.toByteArray()))

    /** Output 0 pays someone; output 1 pays [recipient] with [script] and the given derivations. */
    private fun psbt(
        script: ByteVector,
        derivations: Map<PublicKey, KeyPathWithMaster> = emptyMap(),
        taprootDerivations: Map<XonlyPublicKey, TaprootBip32DerivationPath> = emptyMap(),
    ): Psbt {
        val tx = Transaction(2, listOf(TxIn(op0, ByteVector.empty, 0xfffffffdL)), listOf(payment, TxOut(Satoshi(89_000), script)), 0)
        val outputs = listOf(
            Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()),
            Output.WitnessOutput(null, null, derivations, null, taprootDerivations, listOf(spInfo)),
        )
        return Psbt(Global(2, tx, emptyList(), emptyList(), fallbackLocktime = 0L), listOf(walletInput), outputs)
    }

    private fun resolve(psbt: Psbt) = SilentPaymentSender.resolve(psbt, account, account.scope)

    /** The script BIP-352 gives [recipient] for this transaction. */
    private val derivedScript = SilentPayments.deriveOutputs(
        listOf(EligibleInputKey(key(0, 0).privateKey, false)), listOf(op0),
        listOf(RecipientKeys(recipient.scanPubKey, recipient.spendPubKey))
    ).single().let { Script.write(Script.pay2tr(it.outputKey)).byteVector() }

    /** The error [resolve] refused with, or null when it resolved. */
    private fun refusal(result: Either<SilentPaymentError, Psbt>): SilentPaymentError? = (result as? Either.Left)?.value

    @Test
    fun anOutputWithTheWalletsChangeScriptAndDerivationThatPaysASilentPaymentAddressIsRefused() {
        // The review proves output 1 is the wallet's change from exactly these two fields; signing
        // would then have replaced its script and paid the 89,000 sat to the recipient
        val attack = psbt(changeScript, claim(1, 0))
        assertEquals(SilentPaymentError.OutputScriptMismatch(1), refusal(resolve(attack)))

        // The review names the recipient, but has no on-chain address to show for it
        val details = checkNotNull(PsbtAnalyzer.getPsbtDetails(attack, isTestnet = true, account))
        assertEquals(recipient.encode(isTestnet = true), details.outputs[1].silentPaymentNominal)
        assertTrue(details.silentPaymentResolutions.isEmpty())
    }

    @Test
    fun theRefusalTellsTheUserWhichOutputItIsAbout() {
        val result = resolve(psbt(changeScript, claim(1, 0)))
        assertTrue("expected a refusal, got $result", result is Either.Left)
        val message = (result as Either.Left).value.message
        assertTrue("the refusal names output #1: $message", message.contains("Output #1"))
    }

    @Test
    fun aScriptAlreadyInASilentPaymentOutputIsCheckedNotReplaced() {
        assertEquals("the wallet's change script", SilentPaymentError.OutputScriptMismatch(1), refusal(resolve(psbt(changeScript))))
        val anyTaproot = Script.write(Script.pay2tr(recipient.spendPubKey.xOnly())).byteVector()
        assertEquals("some other taproot script", SilentPaymentError.OutputScriptMismatch(1), refusal(resolve(psbt(anyTaproot))))
    }

    @Test
    fun keyDerivationsOnASilentPaymentOutputChangeNothing() {
        // BIP-375, Change Detection: an Updater may add the paths of the scan and spend keys
        fun spKey(path: String) = master.derivePrivateKey(KeyPath(path)).publicKey to KeyPathWithMaster(fingerprint, KeyPath(path))
        val changeDetection = mapOf(spKey("m/352'/1'/0'/1'/0"), spKey("m/352'/1'/0'/0'/0"))
        val internal = key(1, 0).publicKey.xOnly()
        val taproot = mapOf(internal to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath("m/84'/1'/0'/1/0")))
        val declared = mapOf(
            "scan and spend keys" to psbt(ByteVector.empty, changeDetection),
            "a wallet key" to psbt(ByteVector.empty, claim(1, 0)),
            "a taproot key" to psbt(ByteVector.empty, taprootDerivations = taproot),
        )
        for ((what, psbt) in declared) {
            val result = resolve(psbt)
            assertTrue("$what: expected Right, got $result", result is Either.Right)
            assertEquals(what, derivedScript, (result as Either.Right).value.global.tx.txOut[1].publicKeyScript)
        }
    }

    @Test
    fun aScriptlessSilentPaymentOutputGetsTheDerivedScriptAndTheOtherOutputIsUntouched() {
        val result = resolve(psbt(ByteVector.empty))
        assertTrue("expected Right, got $result", result is Either.Right)
        val tx = (result as Either.Right).value.global.tx
        assertEquals(derivedScript, tx.txOut[1].publicKeyScript)
        assertEquals(payment, tx.txOut[0])
    }

    @Test
    fun anOutputThatAlreadyHasTheDerivedScriptResolvesAgain() {
        // A PSBT this wallet resolved, scanned again: BIP-375's "computed output script"
        val result = resolve(psbt(derivedScript))
        assertTrue("expected Right, got $result", result is Either.Right)
        assertEquals(derivedScript, (result as Either.Right).value.global.tx.txOut[1].publicKeyScript)
    }

    // ========== BIP-375 test vectors (1.2.0), whose first wallet is this one ==========

    private fun resolveVector(base64: String) = checkNotNull(PsbtUtils.parsePsbt(base64)).let { it to resolve(it) }

    @Test
    fun aVectorWithAScriptThatIsNotTheDerivedOneIsRefused() {
        // "PSBT_OUT_SCRIPT does not match derived sp output"
        val wrongScript =
            "cHNidP8BAgQCAAAAAQQBAQEFAQEBBgEAAfsEAgAAAAABAHECAAAAARinF2Y7C6sUsSoadxMj/x5Aed1TLl3RPijqEIHHAJhKAAAAAAD+////Ar" +
            "CtAQAAAAAAFgAU7TjbCZtVOTtHiU9JCKBAQl1915ughgEAAAAAABYAFNDEo+8J6Ze26Z45flGP4+QaEYyhAAAAAAEBH6CGAQAAAAAAFgAU0MSj" +
            "7wnpl7bpnjl+UY/j5BoRjKEBAwQBAAAAIgYC56slN7XUnpcDCargbp5J82zhyf671E7I4NHMoLT5wxkYc8XaClQAAIABAACAAAAAgAAAAAAAAA" +
            "AAAQ4gJBV8HHllOP+9Onj45x9vzzwoHmp8s2t71Gtx8eBGCc8BDwQBAAAAARAE/v///yIdA0OfwjAYK0b/IgMsp64t/zKVjJoNF3x7cJbfDUtx" +
            "QeshIQIYU8t+y4/zaLEGGbkkA454cGVw7538ViMHIlg/8F7CTiIeA0OfwjAYK0b/IgMsp64t/zKVjJoNF3x7cJbfDUtxQeshQHcqM927F307xt" +
            "wQjz4XcMJo4VqLAeIxh2qngnijPo24ktWgXOZaScUJ032sRXoh6b+BwvQplzKWsqqO8uAw7Z0AAQMIGHMBAAAAAAABBCJRIM3jnYsFtJb48Y8g" +
            "sn0K+aMjMwngRyIZ4IE/87XTeH4pAQlCA0OfwjAYK0b/IgMsp64t/zKVjJoNF3x7cJbfDUtxQeshAoMwhcmnFtNrRnVSwA1qqL1C45rb6YsFvC" +
            "AxEBdxkvcCAA=="
        assertEquals(SilentPaymentError.OutputScriptMismatch(0), refusal(resolveVector(wrongScript).second))

        // "two sp outputs (same scan / different spend keys) not sorted lexicographically by spend key"
        val wrongOrder =
            "cHNidP8BAgQCAAAAAQQBAQEFAQIBBgEAAfsEAgAAAAABAHECAAAAARinF2Y7C6sUsSoadxMj/x5Aed1TLl3RPijqEIHHAJhKAAAAAAD+////Ar" +
            "CtAQAAAAAAFgAU7TjbCZtVOTtHiU9JCKBAQl1915ughgEAAAAAABYAFNDEo+8J6Ze26Z45flGP4+QaEYyhAAAAAAEBH6CGAQAAAAAAFgAU0MSj" +
            "7wnpl7bpnjl+UY/j5BoRjKEiAgLnqyU3tdSelwMJquBunknzbOHJ/rvUTsjg0cygtPnDGUcwRAIgMgoQnedEJQ/k5joUlvE7rwHyIAi2HgcFhK" +
            "nsYZFbV9MCIDcETCjWt3uMVbPgnONetVuvQ75nk38w0hsBsCnnKeNCAQEDBAEAAAAiBgLnqyU3tdSelwMJquBunknzbOHJ/rvUTsjg0cygtPnD" +
            "GRhzxdoKVAAAgAEAAIAAAACAAAAAAAAAAAABDiAkFXwceWU4/706ePjnH2/PPCgeanyza3vUa3Hx4EYJzwEPBAEAAAABEAT+////Ih0DQ5/CMB" +
            "grRv8iAyynri3/MpWMmg0XfHtwlt8NS3FB6yEhAhhTy37Lj/NosQYZuSQDjnhwZXDvnfxWIwciWD/wXsJOIh4DQ5/CMBgrRv8iAyynri3/MpWM" +
            "mg0XfHtwlt8NS3FB6yFAdyoz3bsXfTvG3BCPPhdwwmjhWosB4jGHaqeCeKM+jbiS1aBc5lpJxQnTfaxFeiHpv4HC9CmXMpayqo7y4DDtnQABAw" +
            "iQXwEAAAAAAAEEIlEg4XX5kJ8GEpiSDrf16XQ9Pp5zLiQgCzTcLb1F6OYc8LQBCUIDQ5/CMBgrRv8iAyynri3/MpWMmg0XfHtwlt8NS3FB6yEC" +
            "Rvv0QylIY0Fg8xADABzciOYPkSRgPSfZOi+/JZh+9NkAAQMIECcAAAAAAAABBCJRIDKsQg1Yty4La0eQlwtJzQH7P8R30Xa0BLel7upusu5KAQ" +
            "lCA0OfwjAYK0b/IgMsp64t/zKVjJoNF3x7cJbfDUtxQeshAnsQG1+rTJfABwlGPfOFREFOlZxW/vKPNGwfgzfqFp/8AA=="
        assertTrue(refusal(resolveVector(wrongOrder).second) is SilentPaymentError.OutputScriptMismatch)
    }

    @Test
    fun aVectorWithTheDerivedScriptsKeepsThem() {
        // "one input / two sp outputs - output 0 has no label / output 1 uses label=0 convention for sp change"
        val (psbt, result) = resolveVector(
            "cHNidP8BAgQCAAAAAQQBAQEFAQIBBgEAAfsEAgAAAAABAHECAAAAARinF2Y7C6sUsSoadxMj/x5Aed1TLl3RPijqEIHHAJhKAAAAAAD+////Av" +
            "C6BAAAAAAAFgAU7TjbCZtVOTtHiU9JCKBAQl1915vgkwQAAAAAABYAFNDEo+8J6Ze26Z45flGP4+QaEYyhAAAAAAEBH+CTBAAAAAAAFgAU0MSj" +
            "7wnpl7bpnjl+UY/j5BoRjKEiAgLnqyU3tdSelwMJquBunknzbOHJ/rvUTsjg0cygtPnDGUcwRAIgVGb3n0ts+r42qGHjHHJy/LHvvsLhuyET42" +
            "h4Zm9CqIYCIGpqBF+4PT0ERYRP2zwBhkTQTJBWpqVonr2h6FdsAdFnAQEDBAEAAAAiBgLnqyU3tdSelwMJquBunknzbOHJ/rvUTsjg0cygtPnD" +
            "GRhzxdoKVAAAgAEAAIAAAACAAAAAAAAAAAABDiDVO4TvVg6B6CNhL6Uk7yulwxT2EVTzrWdEipv7SfyAjQEPBAEAAAABEAT+////Ih0DMmLt+M" +
            "RqwHLZxxxr3A32OhFIuOtmkB47JC7XxsVUEB4hAsuGisE7V1nrUp/LSSg581BYLt/FbqdMAhyiXjgSRWxbIh0DTlsXUEk7WDMjgId4xpx2gtBM" +
            "8Z7NINDUvqJ/5j0ZDt0hAg8m085o7Dbr41G8qdZe2O37Nragz1UDLI6UicxXvjEFIh4DMmLt+MRqwHLZxxxr3A32OhFIuOtmkB47JC7XxsVUEB" +
            "5Aj1l3/rSw32pCDXWq+6IO5WmQbbEswXiZVW023matjXVZ/MgTFABGwADzPy3hNxu3INo8BP1N36Ypykfif8UWyiIeA05bF1BJO1gzI4CHeMac" +
            "doLQTPGezSDQ1L6if+Y9GQ7dQC6YKPX4kZrU6bUlxzDAm1sQsNIyiW7LzZPDMUJbE8GW0EqMYTNe3GV8kkmkvmPs795QEojcmt+JQcZrkkfshe" +
            "wAAQMIoIYBAAAAAAABBCJRIP18mgrDOFBVEa6y5DXiJEFFM2/TuIv+hG4kM2GxJNHhAQlCAzJi7fjEasBy2ccca9wN9joRSLjrZpAeOyQu18bF" +
            "VBAeAnsQG1+rTJfABwlGPfOFREFOlZxW/vKPNGwfgzfqFp/8AAEDCDDmAgAAAAAAAQQiUSDjlYdErU4T8p5eH4Fk38VhuaTJiNFNlrdLlwPqqU" +
            "IywAEJQgNOWxdQSTtYMyOAh3jGnHaC0Ezxns0g0NS+on/mPRkO3QIQV8mNoFJ18ACLJp/mOJNdykip1mF1ioAAy1vxLczTfwEKBAAAAAAA"
        )
        assertTrue("expected Right, got $result", result is Either.Right)
        assertEquals(psbt.global.tx.txOut, (result as Either.Right).value.global.tx.txOut)
    }
}
