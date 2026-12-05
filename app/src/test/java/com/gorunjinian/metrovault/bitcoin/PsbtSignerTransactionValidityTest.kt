package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_RETURN
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No signature for a transaction that can never be valid: one with no outputs, or whose outputs
 * are worth more than its inputs or add up to more than 21 million BTC. Such a transaction can't
 * confirm, so no funds are at risk, but the review screen would show it with a negative fee or none,
 * and a careful signer refuses SIGHASH_ALL over it.
 */
class PsbtSignerTransactionValidityTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val accountPath = KeyPath("m/84'/0'/0'")
    private val accountKey = master.derivePrivateKey(accountPath)
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val payee = Script.pay2wpkh(DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey)

    private fun key(index: Int) = master.derivePrivateKey(accountPath.append(listOf(0L, index.toLong())))

    private fun prevTx(index: Int, amount: Long) = Transaction(
        2,
        listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
        listOf(TxOut(Satoshi(amount), Script.pay2wpkh(key(index).publicKey))),
        0
    )

    private fun input(prevTx: Transaction, index: Int, withPrevTx: Boolean = true) =
        Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], if (withPrevTx) prevTx else null, null, emptyMap(),
            mapOf(key(index).publicKey to KeyPathWithMaster(fingerprint, accountPath.append(listOf(0L, index.toLong())))),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )

    private fun psbt(prevTxs: List<Transaction>, inputs: List<Input>, txOuts: List<TxOut>): Psbt {
        val tx = Transaction(2, prevTxs.map { TxIn(OutPoint(it, 0L), ByteVector.empty, 0xfffffffdL) }, txOuts, 0)
        val outputs = txOuts.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        return Psbt(Global(0, tx, emptyList(), emptyList()), inputs, outputs)
    }

    private fun sign(psbt: Psbt, trustWitnessUtxo: Boolean = false) = PsbtSigner.signParsedPsbt(
        psbt, master, accountKey, ScriptType.P2WPKH,
        isTestnet = false, accountPath = accountPath, trustWitnessUtxo = trustWitnessUtxo,
    )

    private fun refusalsWithNothingSigned(result: Either<List<InputSigningRefusal>, PsbtSigner.ParsedSigningResult>): List<InputSigningRefusal> {
        assertTrue("a signature was released: $result", result is Either.Left)
        return (result as Either.Left).value
    }

    @Test
    fun outputsWorthMoreThanTheInputsAreNotSigned() {
        // 100,000 sat in, proven by the previous transaction; 150,000 sat out. The review screen
        // would show a fee of -50,000 sat.
        val a = prevTx(0, 100_000)
        val result = sign(psbt(listOf(a), listOf(input(a, 0)), listOf(TxOut(Satoshi(150_000), payee))))

        val refusal = refusalsWithNothingSigned(result).single()
        assertTrue("$refusal", refusal is InputSigningRefusal.Other)
        assertEquals(
            "the outputs (150000 sat) are worth more than the inputs (100000 sat)",
            (refusal as InputSigningRefusal.Other).reason
        )
    }

    @Test
    fun transactionWithoutOutputsIsNotSigned() {
        val a = prevTx(0, 100_000)
        val psbt = psbt(listOf(a), listOf(input(a, 0)), emptyList())
        assertTrue("the decoder accepts it, so only the signer can refuse", Psbt.read(Psbt.write(psbt).toByteArray()) is Either.Right)

        val refusal = refusalsWithNothingSigned(sign(psbt)).single()
        assertEquals("the transaction has no outputs", (refusal as InputSigningRefusal.Other).reason)
    }

    @Test
    fun outputsAddingUpPastTwentyOneMillionBtcAreNotSigned() {
        // Each output is within the decoder's bound; the fewest maximal ones whose sum wraps a Long
        val maxMoney = Satoshi.MAX_MONEY.sat
        val txOuts = List((Long.MAX_VALUE / maxMoney + 1).toInt()) { TxOut(Satoshi(maxMoney), payee) }
        assertTrue("a plain sum wraps to a negative total", txOuts.sumOf { it.amount.sat } < 0)
        val a = prevTx(0, 100_000)

        val refusal = refusalsWithNothingSigned(sign(psbt(listOf(a), listOf(input(a, 0)), txOuts))).single()
        assertEquals("the outputs add up to more than 21 million BTC", (refusal as InputSigningRefusal.Other).reason)
    }

    @Test
    fun signAnywayIsNotOfferedForATransactionThatCanNeverBeValid() {
        // Input 1 lacks its previous transaction, which alone would hold the attempt back with
        // "Sign Anyway" offered; waiving that could not make these outputs affordable.
        val (a, b) = listOf(prevTx(0, 100_000), prevTx(1, 100_000))
        val psbt = psbt(listOf(a, b), listOf(input(a, 0), input(b, 1, withPrevTx = false)), listOf(TxOut(Satoshi(250_000), payee)))

        for (trustWitnessUtxo in listOf(false, true)) {
            val refusals = refusalsWithNothingSigned(sign(psbt, trustWitnessUtxo))
            assertTrue("$refusals", refusals.isNotEmpty() && refusals.all { it is InputSigningRefusal.Other })
        }
    }

    @Test
    fun anOrdinarySpendStillSigns() {
        val a = prevTx(0, 100_000)
        val result = sign(psbt(listOf(a), listOf(input(a, 0)), listOf(TxOut(Satoshi(99_000), payee))))

        assertTrue("$result", result is Either.Right)
        assertTrue((result as Either.Right).value.psbt.inputs[0].partialSigs.isNotEmpty())
    }

    @Test
    fun aMessageSigningPsbtWithZeroAmountsStillSigns() {
        // The shape of a BIP-322 to_sign transaction: a 0-sat input and a 0-sat OP_RETURN output
        val toSpend = prevTx(0, 0)
        val opReturn = TxOut(Satoshi(0), listOf(OP_RETURN))
        val result = sign(psbt(listOf(toSpend), listOf(input(toSpend, 0)), listOf(opReturn)))

        assertTrue("$result", result is Either.Right)
        assertTrue((result as Either.Right).value.psbt.inputs[0].partialSigs.isNotEmpty())
    }
}
