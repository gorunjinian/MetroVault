package com.gorunjinian.metrovault.bitcoin.silentpayments

import com.gorunjinian.metrovault.data.model.SilentPaymentError
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentSender
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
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
 * MetroVault sends a silent payment only as the sole signer: receivers derive the output from every
 * input of the transaction as broadcast, so the wallet must sum the key of every input itself. An
 * input it can't put in the sum is refused, never skipped: skipping it derives an output the
 * recipient never finds, once the coordinator adds that input's own signature.
 */
class SilentPaymentSoleSignerTest {
    private val standardAddress =
        "sp1qqgste7k9hx0qftg6qmwlkqtwuy6cycyavzmzj85c6qdfhjdpdjtdgqjuexzk6murw56suy3e0rd2cgqvycxttddwsvgxe2usfpxumr70xc9pkqwv"

    private val master = DeterministicWallet.generate(MnemonicCode.toSeed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), ""
    ))
    private val accountKey = master.derivePrivateKey(KeyPath("m/84'/1'/0'"))
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val recipient = SilentPaymentAddress.decode(standardAddress)

    /** Someone else's keys: the coordinator's coin that joins the wallet's. */
    private val other = DeterministicWallet.generate(MnemonicCode.toSeed("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong".split(" "), ""))
        .derivePrivateKey(KeyPath("m/84'/1'/0'/0/0"))

    private fun key(index: Int) = master.derivePrivateKey(KeyPath("m/84'/1'/0'/0/$index"))
    private fun taprootKey(index: Int) = master.derivePrivateKey(KeyPath("m/86'/1'/0'/0/$index"))

    /** An output on chain worth [sat], and the transaction that created it. */
    private class Coin(script: ByteVector, sat: Long, salt: Int) {
        val txOut = TxOut(Satoshi(sat), script)
        val prevTx = Transaction(2, listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), salt.toLong()), ByteVector.empty, 0xffffffffL)), listOf(txOut), 0)
        val outPoint = OutPoint(prevTx, 0L)
    }

    private val ours = Coin(Script.write(Script.pay2wpkh(key(0).publicKey)).byteVector(), 60_000, 1)

    /** A P2WPKH input of this wallet, declared with its derivation and (by default) its previous transaction. */
    private fun walletInput(coin: Coin, index: Int, withPrevTx: Boolean = true): Input = Input.WitnessInput.PartiallySignedWitnessInput(
        coin.txOut, coin.prevTx.takeIf { withPrevTx }, null, emptyMap(),
        mapOf(key(index).publicKey to KeyPathWithMaster(fingerprint, KeyPath("m/84'/1'/0'/0/$index"))),
        null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
    )

    private fun psbt(inputs: List<Pair<Input, OutPoint>>): Psbt {
        val tx = Transaction(2, inputs.map { TxIn(it.second, ByteVector.empty, 0xfffffffdL) }, listOf(TxOut(Satoshi(50_000), ByteVector.empty)), 0)
        val spInfo = DataEntry(ByteVector("09"), ByteVector(recipient.scanPubKey.value.toByteArray() + recipient.spendPubKey.value.toByteArray()))
        val output = Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), listOf(spInfo))
        return Psbt(Global(2, tx, emptyList(), emptyList(), fallbackLocktime = 0L), inputs.map { it.first }, listOf(output))
    }

    private fun resolve(psbt: Psbt) = SilentPaymentSender.resolve(psbt, master, accountKey, ScriptType.P2WPKH, isTestnet = true)

    /** The error [resolve] refused with, or null when it resolved. */
    private fun refusal(result: Either<SilentPaymentError, Psbt>): SilentPaymentError? = (result as? Either.Left)?.value

    @Test
    fun anInputWithoutUtxoDataIsRefusedNotSkipped() {
        val coin = Coin(Script.write(Script.pay2wpkh(other.publicKey)).byteVector(), 30_000, 2)
        val noUtxo = Input.PartiallySignedInputWithoutUtxo(
            null, emptyMap(), emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        assertEquals(
            SilentPaymentError.InputScriptUnproven(coin.outPoint.toString()),
            refusal(resolve(psbt(listOf(walletInput(ours, 0) to ours.outPoint, noUtxo to coin.outPoint))))
        )
    }

    @Test
    fun theRefusalTellsTheUserWhichInputItIsAbout() {
        val coin = Coin(Script.write(Script.pay2wpkh(other.publicKey)).byteVector(), 30_000, 2)
        val noUtxo = Input.PartiallySignedInputWithoutUtxo(
            null, emptyMap(), emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val result = resolve(psbt(listOf(walletInput(ours, 0) to ours.outPoint, noUtxo to coin.outPoint)))
        assertTrue("expected a refusal, got $result", result is Either.Left)
        val message = (result as Either.Left).value.message
        assertTrue("the refusal names input ${coin.outPoint}: $message", message.contains(coin.outPoint.toString()))
    }

    @Test
    fun aFinalizedP2shP2wpkhInputIsRefusedNotSkipped() {
        // vaultovich keeps a finalized input's redeem script only in its scriptSig, so it reads as
        // ineligible, but receivers count it
        val redeem = Script.pay2wpkh(other.publicKey)
        val coin = Coin(Script.write(Script.pay2sh(redeem)).byteVector(), 30_000, 3)
        val finalized = Input.WitnessInput.FinalizedWitnessInput(
            coin.txOut, coin.prevTx, ScriptWitness(listOf(ByteVector(ByteArray(71) { 0x30 }), other.publicKey.value)),
            listOf(OP_PUSHDATA(ByteVector(Script.write(redeem)))), emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
        assertEquals(
            SilentPaymentError.InputNotOurs(coin.outPoint.toString()),
            refusal(resolve(psbt(listOf(walletInput(ours, 0) to ours.outPoint, finalized to coin.outPoint))))
        )
    }

    @Test
    fun anInputThatIsNotEligibleIsRefusedNotSkipped() {
        // A coin declared as P2WSH: what it really spends is only proven by its previous transaction,
        // and this wallet signs no P2WSH input of its own
        val coin = Coin(Script.write(Script.pay2wsh(Script.pay2wpkh(other.publicKey))).byteVector(), 30_000, 4)
        val p2wsh = Input.WitnessInput.PartiallySignedWitnessInput(
            coin.txOut, coin.prevTx, null, emptyMap(), emptyMap(), null, null,
            emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        assertEquals(
            SilentPaymentError.InputNotOurs(coin.outPoint.toString()),
            refusal(resolve(psbt(listOf(walletInput(ours, 0) to ours.outPoint, p2wsh to coin.outPoint))))
        )
    }

    @Test
    fun anInputDeclaredAsTheWalletsOwnIsRefusedWithoutItsPreviousTransaction() {
        // The coordinator's coin, passed off as one of ours: a segwit v0 signature does not commit
        // to another input's script, so only the previous transaction can show it is ours
        val claimed = Coin(Script.write(Script.pay2wpkh(key(1).publicKey)).byteVector(), 30_000, 5)
        val unproven = walletInput(claimed, 1, withPrevTx = false)
        assertEquals(
            SilentPaymentError.InputScriptUnproven(claimed.outPoint.toString()),
            refusal(resolve(psbt(listOf(walletInput(ours, 0) to ours.outPoint, unproven to claimed.outPoint))))
        )
    }

    @Test
    fun theWalletsOwnProvenInputsAllEnterTheSum() {
        val second = Coin(Script.write(Script.pay2wpkh(key(1).publicKey)).byteVector(), 30_000, 6)
        val result = resolve(psbt(listOf(walletInput(ours, 0) to ours.outPoint, walletInput(second, 1) to second.outPoint)))
        assertTrue("expected Right, got $result", result is Either.Right)
        val expected = SilentPayments.deriveOutputs(
            listOf(EligibleInputKey(key(0).privateKey, false), EligibleInputKey(key(1).privateKey, false)),
            listOf(ours.outPoint, second.outPoint),
            listOf(RecipientKeys(recipient.scanPubKey, recipient.spendPubKey))
        ).single().let { Script.write(Script.pay2tr(it.outputKey)).byteVector() }
        assertEquals(expected, (result as Either.Right).value.global.tx.txOut[0].publicKeyScript)
    }

    @Test
    fun previousTransactionsAreNotNeededForOneInputOrAllTaproot() {
        // One input: its signature commits to the only script there is
        val single = resolve(psbt(listOf(walletInput(ours, 0, withPrevTx = false) to ours.outPoint)))
        assertTrue("single input: expected Right, got $single", single is Either.Right)

        // All taproot: every BIP-341 signature commits to every input's script
        val taproot = (0..1).map { i ->
            val internal = taprootKey(i).publicKey.xOnly()
            val coin = Coin(Script.write(Script.pay2tr(internal.outputKey(Crypto.TaprootTweak.NoScriptTweak).first)).byteVector(), 30_000, 10 + i)
            Input.WitnessInput.PartiallySignedWitnessInput(
                coin.txOut, null, null, emptyMap(), emptyMap(), null, null, emptySet(), emptySet(), emptySet(), emptySet(), null,
                mapOf(internal to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath("m/86'/1'/0'/0/$i"))), internal, emptyList()
            ) to coin.outPoint
        }
        val allTaproot = resolve(psbt(taproot))
        assertTrue("all taproot: expected Right, got $allTaproot", allTaproot is Either.Right)
    }
}
