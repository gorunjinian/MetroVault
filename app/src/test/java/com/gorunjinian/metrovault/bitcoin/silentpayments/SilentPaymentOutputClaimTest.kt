package com.gorunjinian.metrovault.bitcoin.silentpayments

import com.gorunjinian.metrovault.data.model.SilentPaymentError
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
import com.gorunjinian.vaultovich.ScriptType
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
 * else about it. An output that pays a silent-payment address but already holds another script, or
 * carries key derivations, is refused: the review reads that script and those derivations, and
 * would show the output as the wallet's change while the signed transaction paid the recipient.
 */
class SilentPaymentOutputClaimTest {
    private val standardAddress =
        "sp1qqgste7k9hx0qftg6qmwlkqtwuy6cycyavzmzj85c6qdfhjdpdjtdgqjuexzk6murw56suy3e0rd2cgqvycxttddwsvgxe2usfpxumr70xc9pkqwv"

    private val seed = MnemonicCode.toSeed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), ""
    )
    private val master = DeterministicWallet.generate(seed)
    private val accountKey = master.derivePrivateKey(KeyPath("m/84'/1'/0'"))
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

    private fun resolve(psbt: Psbt) = SilentPaymentSender.resolve(psbt, master, accountKey, ScriptType.P2WPKH, isTestnet = true)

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
        assertEquals(SilentPaymentError.OutputHasKeyDerivations(1), refusal(resolve(psbt(changeScript, claim(1, 0)))))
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
    fun aSilentPaymentOutputWithKeyDerivationsIsRefusedEvenWithoutAScript() {
        assertEquals("BIP-32 derivation", SilentPaymentError.OutputHasKeyDerivations(1), refusal(resolve(psbt(ByteVector.empty, claim(1, 0)))))
        val internal = key(1, 0).publicKey.xOnly()
        val taproot = mapOf(internal to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath("m/84'/1'/0'/1/0")))
        assertEquals(
            "taproot derivation", SilentPaymentError.OutputHasKeyDerivations(1),
            refusal(resolve(psbt(ByteVector.empty, taprootDerivations = taproot)))
        )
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
}
