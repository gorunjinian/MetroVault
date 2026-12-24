package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.bitcoin.OneInputSpend.Companion.signedBy
import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.domain.service.psbt.FeeVerification
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtFinalizer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.asSpent
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxHash
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A segwit input may carry only its previous transaction (PSBT_IN_NON_WITNESS_UTXO), as BIP-174
 * allows for any input. vaultovich reads it as a non-witness input, but signs and finalizes it by
 * its script. The review, the size estimate and the finalizer must go by the script as well: they
 * showed a multisig coin as a single-key one, with the size of a legacy input.
 */
class PreviousTransactionOnlyInputTest {

    private val a: PrivateKey = DeterministicWallet.generate(ByteArray(32) { 3 }).privateKey
    private val b: PrivateKey = DeterministicWallet.generate(ByteArray(32) { 5 }).privateKey
    private val stranger: PrivateKey = DeterministicWallet.generate(ByteArray(32) { 7 }).privateKey

    private val multisig = Script.createMultiSigMofN(2, listOf(a.publicKey(), b.publicKey()))
    private val keyHash = Script.pay2wpkh(a.publicKey())
    private val internalKey = XonlyPublicKey(a.publicKey())
    private val taproot = Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first)

    private class Case(
        val label: String,
        val output: List<ScriptElt>,
        val signers: List<PrivateKey>,
        val redeemScript: List<ScriptElt>? = null,
        val witnessScript: List<ScriptElt>? = null,
        val internalKey: XonlyPublicKey? = null,
    )

    private val segwit = listOf(
        Case("P2WPKH", keyHash, listOf(a)),
        Case("P2SH-P2WPKH", Script.pay2sh(keyHash), listOf(a), redeemScript = keyHash),
        Case("P2WSH", Script.pay2wsh(multisig), listOf(a, b), witnessScript = multisig),
        Case("P2SH-P2WSH", Script.pay2sh(Script.pay2wsh(multisig)), listOf(a, b), Script.pay2wsh(multisig), multisig),
        Case("P2TR", taproot, listOf(a), internalKey = internalKey),
    )

    private fun withWitnessUtxo(case: Case) = OneInputSpend(case.output)
        .witness(redeemScript = case.redeemScript, witnessScript = case.witnessScript, taprootInternalKey = case.internalKey)

    /** [psbt], whose input carries both, with only the previous transaction, as the app reads it. */
    private fun withoutWitnessUtxo(psbt: Psbt): Psbt {
        val input = psbt.inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput
        val stripped = psbt.copy(
            inputs = listOf(
                Input.NonWitnessInput.PartiallySignedNonWitnessInput(
                    input.nonWitnessUtxo!!, 0, input.sighashType, input.partialSigs, input.derivationPaths, input.redeemScript,
                    input.ripemd160, input.sha256, input.hash160, input.hash256, input.unknown, input.witnessScript,
                    input.taprootKeySignature, input.taprootDerivationPaths, input.taprootInternalKey
                )
            )
        )
        val read = PsbtUtils.readPsbt(Psbt.write(stripped).toByteArray())
        assertTrue("premise: read as a non-witness input", read!!.inputs[0] is Input.NonWitnessInput.PartiallySignedNonWitnessInput)
        return read
    }

    private fun details(psbt: Psbt): PsbtDetails {
        val details = PsbtAnalyzer.getPsbtDetails(psbt)
        assertNotNull(details)
        return details!!
    }

    @Test
    fun theReviewIsTheSameAsWithTheWitnessUtxo() {
        for (case in segwit) {
            // Unsigned, then with each cosigner's signature added elsewhere
            for (signatures in 0..case.signers.size) {
                val full = withWitnessUtxo(case).signedBy(*case.signers.take(signatures).toTypedArray())
                val shown = details(withoutWitnessUtxo(full))
                assertEquals("${case.label}, $signatures signatures", details(full), shown)
                assertEquals("${case.label}, $signatures signatures", signatures, shown.inputs[0].signatureCount)
                assertEquals(case.label, case.signers.size > 1, shown.isMultisig)
            }
        }
    }

    @Test
    fun anInputSignedElsewhereFinalizesToTheSameTransaction() {
        for (case in segwit) {
            val partly = withWitnessUtxo(case).signedBy(*case.signers.drop(1).toTypedArray())
            assertFalse("${case.label}, a signature short", PsbtAnalyzer.canFinalize(withoutWitnessUtxo(partly)))

            val full = withWitnessUtxo(case).signedBy(*case.signers.toTypedArray())
            val stripped = withoutWitnessUtxo(full)
            assertTrue(case.label, PsbtAnalyzer.canFinalize(stripped))
            assertEquals(case.label, transaction(full), transaction(stripped))
        }
    }

    @Test
    fun signingHereMakesAValidTransactionOfTheEstimatedSize() {
        for (case in segwit) {
            val signed = withoutWitnessUtxo(withWitnessUtxo(case)).signedBy(*case.signers.toTypedArray())
            // The finalizer checks it with the script interpreter
            assertEquals(case.label, details(signed).virtualSize, (transaction(signed).weight() + 3) / 4)
        }
    }

    private fun transaction(psbt: Psbt): Transaction = (PsbtFinalizer.finalizePsbt(psbt) as Either.Right).value

    @Test
    fun aScriptTheOutputDoesNotHashChangesNothing() {
        // A redeem script that is a witness program makes an input segwit only when the output hashes it
        val legacy = Script.pay2pkh(a.publicKey())
        for ((label, output) in listOf("P2PKH" to legacy, "another P2SH" to Script.pay2sh(legacy))) {
            val input = OneInputSpend(output).legacy(redeemScript = keyHash).inputs[0]
            assertSame(label, input, input.asSpent)
        }
        // OP_0 OP_PUSHDATA1 0x14 <key hash> is no witness program, on its own or as a redeem script
        val widened = Script.write(keyHash).let { byteArrayOf(it[0], 0x4c) + it.drop(1) }
        val native = OneInputSpend(ByteVector(widened)).legacy().inputs[0]
        assertSame("widened", native, native.asSpent)
        val redeemScript = Script.parse(widened)
        val nested = OneInputSpend(Script.pay2sh(redeemScript)).legacy(redeemScript = redeemScript).inputs[0]
        assertSame("widened, behind P2SH", nested, nested.asSpent)
    }

    @Test
    fun aStrangersMultisigScriptDoesNotCount() {
        // The coordinator attaches a script the output doesn't hash, with the stranger's valid signature
        val strangers = Script.createMultiSigMofN(1, listOf(stranger.publicKey()))
        for (case in segwit.filter { it.witnessScript == null }) {
            val spend = OneInputSpend(case.output)
            val signature = mapOf(stranger.publicKey() to spend.signature(stranger, strangers, 1))
            val forged = withoutWitnessUtxo(spend.witness(signature, case.redeemScript, strangers))
            val shown = details(forged)
            assertFalse(case.label, shown.isMultisig)
            assertEquals(case.label, 0, shown.inputs[0].signatureCount)
            assertFalse(case.label, PsbtAnalyzer.canFinalize(forged))
        }
    }

    // ---- The fee check ----

    private fun fundingTx(vararg outputs: List<ScriptElt>) = Transaction(
        2, listOf(TxIn(OutPoint(TxHash("cc".repeat(32)), 0), ByteVector.empty, TxIn.SEQUENCE_FINAL)),
        outputs.map { TxOut(Satoshi(50_000), it) }, 0
    )

    private fun twoInputs(prevTx: Transaction, outputIndex: Int, statedIndex: Int, other: List<ScriptElt>): Psbt {
        val otherTx = fundingTx(other)
        val tx = Transaction(
            2, listOf(OutPoint(prevTx.txid, outputIndex.toLong()), OutPoint(otherTx.txid, 0)).map { TxIn(it, ByteVector.empty, TxIn.SEQUENCE_FINAL) },
            listOf(TxOut(Satoshi(90_000), keyHash)), 0
        )
        val previousOnly = Input.NonWitnessInput.PartiallySignedNonWitnessInput(
            prevTx, statedIndex, null, emptyMap(), emptyMap(), null, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
        // Its amount is stated, not proven
        val witnessOnly = Input.WitnessInput.PartiallySignedWitnessInput(
            otherTx.txOut[0], null, null, emptyMap(), emptyMap(), null, null,
            emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        return Psbt(Global(0, tx, emptyList(), emptyList()), listOf(previousOnly, witnessOnly), listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())))
    }

    private fun missing(psbt: Psbt) = FeeVerification.missingPreviousTransactions(psbt, signed = listOf(0), refusals = emptyList()).map { it.inputIndex }

    @Test
    fun aTaprootSignatureNeedsNoOtherPreviousTransaction() {
        // BIP-341 commits to every amount, whichever way the input carries its own output
        val taprootOnly = twoInputs(fundingTx(taproot), 0, 0, taproot)
        assertEquals(emptyList<Int>(), missing(taprootOnly))
        assertTrue(FeeVerification.isFeeVerifiable(taprootOnly))

        // A segwit v0 one doesn't
        assertEquals(listOf(1), missing(twoInputs(fundingTx(keyHash), 0, 0, taproot)))
        assertFalse(FeeVerification.isFeeVerifiable(twoInputs(fundingTx(taproot), 0, 0, keyHash)))
    }

    @Test
    fun anInputThatStatesAnotherOutputThanItSpendsIsNotTakenForTaproot() {
        // Built in memory only: the outpoint names the P2WPKH output, the input the P2TR one beside it
        val mixed = twoInputs(fundingTx(keyHash, taproot), outputIndex = 0, statedIndex = 1, other = taproot)
        assertTrue(1 in missing(mixed))
    }
}
