package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.psbt.PsbtSizeCalculator
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The virtual size of a finalized input is exact, whatever the PSBT still says about the output it
 * spends: its witness UTXO, only its previous transaction, or nothing. With only the previous
 * transaction, the input can be segwit or legacy, and only its final witness tells which.
 */
class PsbtSizeCalculatorTest {

    private val key = DeterministicWallet.generate(ByteArray(32) { 3 }).publicKey
    private val ecdsaSignature = ByteVector(ByteArray(72) { 1 })
    private val schnorrSignature = ByteVector(ByteArray(64) { 1 })

    private class Case(val label: String, val output: List<ScriptElt>, val scriptSig: List<ScriptElt>?, val witness: ScriptWitness?)

    private val cases = listOf(
        Case("P2WPKH", Script.pay2wpkh(key), null, ScriptWitness(listOf(ecdsaSignature, key.value))),
        Case("P2TR", Script.pay2tr(key.xOnly()), null, ScriptWitness(listOf(schnorrSignature))),
        Case(
            "P2SH-P2WPKH", Script.pay2sh(Script.pay2wpkh(key)),
            listOf(OP_PUSHDATA(Script.write(Script.pay2wpkh(key)))), ScriptWitness(listOf(ecdsaSignature, key.value))
        ),
        Case("P2PKH", Script.pay2pkh(key), listOf(OP_PUSHDATA(ecdsaSignature), OP_PUSHDATA(key.value)), null),
    )

    /** The virtual size of [spend]'s transaction with the final scripts of [case], as BIP-141 defines it. */
    private fun actualSize(spend: OneInputSpend, case: Case): Int {
        val signed = spend.tx.copy(
            txIn = listOf(
                spend.tx.txIn[0].copy(
                    signatureScript = ByteVector(case.scriptSig?.let { Script.write(it) } ?: ByteArray(0)),
                    witness = case.witness ?: ScriptWitness.empty,
                )
            )
        )
        return (signed.weight() + 3) / 4
    }

    /** [psbt] as the app gets it: written and read back. */
    private fun reread(psbt: Psbt): Psbt = (Psbt.read(Psbt.write(psbt).toByteArray()) as Either.Right).value

    private fun size(psbt: Psbt) = PsbtSizeCalculator.calculateVirtualSize(psbt, psbt.global.tx)

    @Test
    fun aFinalizedInputWithOnlyItsPreviousTransactionIsSizedByItsFinalScripts() {
        for (case in cases) {
            val spend = OneInputSpend(case.output)
            val psbt = reread(
                spend.psbt(
                    Input.NonWitnessInput.FinalizedNonWitnessInput(
                        spend.prevTx, 0, case.scriptSig, emptySet(), emptySet(), emptySet(), emptySet(), emptyList(), case.witness
                    )
                )
            )
            assertTrue("premise, ${case.label}: ${psbt.inputs[0]}", psbt.inputs[0] is Input.NonWitnessInput.FinalizedNonWitnessInput)
            assertEquals(case.label, actualSize(spend, case), size(psbt))
        }
    }

    @Test
    fun aFinalizedInputWithoutUtxoIsSizedByItsFinalScripts() {
        for (case in cases) {
            val spend = OneInputSpend(case.output)
            val psbt = reread(
                spend.psbt(
                    Input.FinalizedInputWithoutUtxo(
                        case.witness, case.scriptSig, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
                    )
                )
            )
            assertTrue("premise, ${case.label}: ${psbt.inputs[0]}", psbt.inputs[0] is Input.FinalizedInputWithoutUtxo)
            assertEquals(case.label, actualSize(spend, case), size(psbt))
        }
    }

    @Test
    fun aFinalizedInputWithItsWitnessUtxoIsSizedByItsFinalScripts() {
        for (case in cases.filter { it.witness != null }) {
            val spend = OneInputSpend(case.output)
            assertEquals(case.label, actualSize(spend, case), size(reread(spend.finalizedWitness(case.witness!!, case.scriptSig))))
        }
    }

    @Test
    fun aWitnessInputWithOnlyAFinalScriptSigStillHasASize() {
        // A finalizer that dropped the witness: the input reads as finalized with none
        val case = cases.single { it.label == "P2SH-P2WPKH" }
        val spend = OneInputSpend(case.output)
        val psbt = reread(
            spend.psbt(
                Input.WitnessInput.FinalizedWitnessInput(
                    spend.prevTx.txOut[0], null, null, case.scriptSig, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
                )
            )
        )
        assertEquals(null, psbt.inputs[0].scriptWitness)
        val withoutWitness = actualSize(spend, Case(case.label, case.output, case.scriptSig, null))
        // Counted as segwit, by its witness UTXO: at most a vbyte more for the marker, flag and empty witness
        assertTrue("${size(psbt)}, not about $withoutWitness", size(psbt) in withoutWitness..withoutWitness + 1)
    }
}
