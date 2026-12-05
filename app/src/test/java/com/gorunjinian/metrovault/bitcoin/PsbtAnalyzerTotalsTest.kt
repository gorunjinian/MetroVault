package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_RETURN
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** The totals on the review screen: the fee worked out from the declared amounts. */
class PsbtAnalyzerTotalsTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val ours = Script.pay2wpkh(master.derivePrivateKey(KeyPath("m/84'/0'/0'/0/0")).publicKey)

    /** A single input spending [inputAmount] sat of [ours], declared by its witness UTXO. */
    private fun details(inputAmount: Long, outputs: List<TxOut>): PsbtDetails {
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffdL)),
            outputs,
            0
        )
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            TxOut(Satoshi(inputAmount), ours), null, null, emptyMap(), emptyMap(),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val psbtOutputs = outputs.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        val details = PsbtAnalyzer.getPsbtDetails(Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), psbtOutputs))
        assertNotNull("the analyzer returned no details", details)
        return details!!
    }

    private fun payment(amount: Long, script: List<ScriptElt> = ours) = TxOut(Satoshi(amount), script)

    /**
     * A BIP-322 message PSBT moves nothing: its input and its OP_RETURN output are both 0 sat. Every
     * amount is declared, so the fee is 0, not "Unknown".
     */
    @Test
    fun zeroAmountsThatAreAllDeclaredGiveAFeeOfZero() {
        val details = details(0, listOf(payment(0, listOf(OP_RETURN))))

        assertEquals(0L, details.fee)
        assertTrue(details.feeVerified)
    }

    @Test
    fun anOrdinaryFeeIsTheInputsLessTheOutputs() {
        val details = details(100_000, listOf(payment(60_000), payment(39_000)))

        assertEquals(1_000L, details.fee)
        assertTrue(details.amountsInRange)
    }

    /**
     * Each output is within the decoder's bound of 21 million BTC, but 8,784 of them plus one more
     * add up to 2^64 + 99,000 sat. Summed with `sumOf` that wraps to 99,000, and the screen showed
     * a fee of 1,000 sat on a 100,000 sat input.
     */
    @Test
    fun outputsThatWouldWrapAroundAreOutOfRangeNotAnOrdinaryFee() {
        val maxMoney = Satoshi.MAX_MONEY.sat
        val rest = BigInteger.TWO.pow(64).add(BigInteger.valueOf(99_000)).subtract(BigInteger.valueOf(maxMoney).multiply(BigInteger.valueOf(8_784)))
        val outputs = List(8_784) { payment(maxMoney) } + payment(rest.longValueExact())
        assertTrue("premise: each output is a valid amount", outputs.all { it.amount.sat in 0..maxMoney })
        assertEquals("premise: sumOf wraps to 99,000", 99_000L, outputs.sumOf { it.amount.sat })

        val details = details(100_000, outputs)

        assertNull("a wrapped total gave a fee of ${details.fee}", details.fee)
        assertFalse(details.amountsInRange)
    }

    @Test
    fun outputsPastTwentyOneMillionBtcAreOutOfRange() {
        val maxMoney = Satoshi.MAX_MONEY.sat
        val details = details(maxMoney, listOf(payment(maxMoney), payment(1)))

        assertNull(details.fee)
        assertFalse(details.amountsInRange)
    }
}
