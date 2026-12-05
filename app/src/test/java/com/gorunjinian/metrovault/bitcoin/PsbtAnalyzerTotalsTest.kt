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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertEquals(1_000L, details(100_000, listOf(payment(60_000), payment(39_000))).fee)
    }
}
