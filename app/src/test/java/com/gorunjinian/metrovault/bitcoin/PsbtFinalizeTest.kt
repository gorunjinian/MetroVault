package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtFinalizer
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.SigVersion
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxHash
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `canFinalize` gates the "Finalized" view of a signed PSBT. It asks for the signature count, which
 * counts only signatures that verify, and then [PsbtFinalizer] for the transaction, whose
 * extraction runs standard script validation. So the view is offered only when it will work: not
 * for junk signatures, nor for an input the finalizer can't build. The finalizer builds only from
 * signatures that verify: a single-key input takes the one by its own key, not whichever the PSBT
 * lists first, and a multisig input m valid ones, whatever else the PSBT lists.
 */
class PsbtFinalizeTest {

    private val ourKey: PrivateKey = DeterministicWallet.generate(ByteArray(32) { 3 })
        .derivePrivateKey(KeyPath("m/84'/0'/0'/0/0")).privateKey
    private val cosignerKey: PrivateKey = DeterministicWallet.generate(ByteArray(32) { 5 }).privateKey
    private val stranger = DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey
    private val ours = ourKey.publicKey()

    /** A DER signature with SIGHASH_ALL that no key's verification accepts. */
    private val junkSig = ByteVector("300602010102010101")

    private fun fundingTx(script: List<ScriptElt>) = Transaction(
        version = 2,
        txIn = listOf(TxIn(OutPoint(TxHash("bb".repeat(32)), 0), ByteVector.empty, TxIn.SEQUENCE_FINAL)),
        txOut = listOf(TxOut(Satoshi(100_000), script)),
        lockTime = 0,
    )

    private fun psbtSpending(prev: Transaction, input: Input) = Psbt(
        Global(
            version = 0,
            tx = Transaction(
                version = 2,
                txIn = listOf(TxIn(OutPoint(prev.txid, 0), ByteVector.empty, TxIn.SEQUENCE_FINAL)),
                txOut = listOf(TxOut(Satoshi(90_000), Script.pay2wpkh(stranger))),
                lockTime = 0,
            ),
            extendedPublicKeys = emptyList(),
            unknown = emptyList(),
        ),
        listOf(input),
        listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())),
    )

    private fun witnessPsbt(
        output: List<ScriptElt>,
        redeemScript: List<ScriptElt>? = null,
        witnessScript: List<ScriptElt>? = null,
        taprootInternalKey: XonlyPublicKey? = null,
    ): Psbt {
        val prev = fundingTx(output)
        return psbtSpending(
            prev,
            Input.WitnessInput.PartiallySignedWitnessInput(
                prev.txOut[0], prev, null, emptyMap(), emptyMap(), redeemScript, witnessScript,
                emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), taprootInternalKey, emptyList()
            )
        )
    }

    private fun legacyPsbt(output: List<ScriptElt>, redeemScript: List<ScriptElt>? = null): Psbt {
        val prev = fundingTx(output)
        return psbtSpending(
            prev,
            Input.NonWitnessInput.PartiallySignedNonWitnessInput(
                prev, 0, null, emptyMap(), emptyMap(), redeemScript, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
            )
        )
    }

    private fun Psbt.signedBy(vararg keys: PrivateKey): Psbt = keys.fold(this) { psbt, key ->
        when (val result = psbt.sign(key, 0)) {
            is Either.Right -> result.value.psbt
            is Either.Left -> throw AssertionError("signing failed: ${result.value}")
        }
    }

    /** The PSBT with input 0's partial signatures replaced by [partialSigs], in that order. */
    private fun Psbt.withPartialSigs(partialSigs: Map<PublicKey, ByteVector>): Psbt =
        copy(inputs = listOf(
            when (val input = inputs[0]) {
                is Input.WitnessInput.PartiallySignedWitnessInput -> input.copy(partialSigs = partialSigs)
                is Input.NonWitnessInput.PartiallySignedNonWitnessInput -> input.copy(partialSigs = partialSigs)
                else -> throw AssertionError("input 0 is not partially signed")
            }
        ))

    private fun finalizes(psbt: Psbt) = PsbtFinalizer.finalizePsbt(psbt).isRight

    private fun transaction(psbt: Psbt): Transaction = (PsbtFinalizer.finalizePsbt(psbt) as Either.Right).value

    private fun count(psbt: Psbt) = PsbtAnalyzer.analyzeInputSignatures(psbt, 0).currentSignatures

    @Test
    fun honestlySignedInputsFinalize() {
        assertTrue("P2WPKH", PsbtAnalyzer.canFinalize(witnessPsbt(Script.pay2wpkh(ours)).signedBy(ourKey)))

        val nested = Script.pay2wpkh(ours)
        assertTrue("P2SH-P2WPKH", PsbtAnalyzer.canFinalize(witnessPsbt(Script.pay2sh(nested), nested).signedBy(ourKey)))

        assertTrue("P2PKH", PsbtAnalyzer.canFinalize(legacyPsbt(Script.pay2pkh(ours)).signedBy(ourKey)))

        val keyHashScript = Script.pay2pkh(ours)
        assertTrue(
            "P2PKH as a witness script",
            PsbtAnalyzer.canFinalize(witnessPsbt(Script.pay2wsh(keyHashScript), witnessScript = keyHashScript).signedBy(ourKey))
        )

        val multisig = Script.createMultiSigMofN(2, listOf(ours, cosignerKey.publicKey()))
        val p2wsh = witnessPsbt(Script.pay2wsh(multisig), witnessScript = multisig)
        assertFalse("2-of-2 with one signature", PsbtAnalyzer.canFinalize(p2wsh.signedBy(ourKey)))
        assertTrue("2-of-2", PsbtAnalyzer.canFinalize(p2wsh.signedBy(ourKey, cosignerKey)))
    }

    @Test
    fun aStrangersSignatureListedFirstIsNotTheOneFinalized() {
        val signed = witnessPsbt(Script.pay2wpkh(ours)).signedBy(ourKey)
        val strangerFirst = signed.withPartialSigs(mapOf(stranger to junkSig) + signed.inputs[0].partialSigs)

        assertEquals(1, count(strangerFirst))
        assertTrue("the finalizer took the stranger's signature, listed first", finalizes(strangerFirst))
        assertTrue(PsbtAnalyzer.canFinalize(strangerFirst))
    }

    @Test
    fun p2shP2pkhFinalizesWithItsRedeemScript() {
        // BIP-16: the scriptSig ends with the serialized redeem script, which the finalizer left out
        val redeemScript = Script.pay2pkh(ours)
        val signed = legacyPsbt(Script.pay2sh(redeemScript), redeemScript).signedBy(ourKey)

        assertTrue(finalizes(signed))
        assertTrue(PsbtAnalyzer.canFinalize(signed))
    }

    @Test
    fun aMultisigInP2shFinalizesWithItsScripts() {
        val multisig = Script.createMultiSigMofN(2, listOf(ours, cosignerKey.publicKey()))
        val witnessProgram = Script.pay2wsh(multisig)
        val nested = witnessPsbt(Script.pay2sh(witnessProgram), witnessProgram, multisig)
        val legacy = legacyPsbt(Script.pay2sh(multisig), multisig)
        for ((label, unsigned) in listOf("P2SH-P2WSH" to nested, "P2SH" to legacy)) {
            assertFalse("$label with one signature", PsbtAnalyzer.canFinalize(unsigned.signedBy(ourKey)))
            assertTrue(label, PsbtAnalyzer.canFinalize(unsigned.signedBy(ourKey, cosignerKey)))
        }

        // BIP-141: the scriptSig is exactly a push of the witness program, and the witness ends with the script
        val nestedInput = transaction(nested.signedBy(ourKey, cosignerKey)).txIn[0]
        assertEquals(ByteVector(Script.write(listOf(OP_PUSHDATA(Script.write(witnessProgram))))), nestedInput.signatureScript)
        assertEquals(ByteVector(Script.write(multisig)), nestedInput.witness.stack.last())

        // BIP-16: the scriptSig ends with the serialized redeem script, and there is no witness
        val legacyInput = transaction(legacy.signedBy(ourKey, cosignerKey)).txIn[0]
        assertEquals(OP_PUSHDATA(Script.write(multisig)), Script.parse(legacyInput.signatureScript).last())
        assertTrue(legacyInput.witness.isNull())
    }

    @Test
    fun aJunkSignatureNeitherCountsNorFinalizes() {
        val junk = witnessPsbt(Script.pay2wpkh(ours)).withPartialSigs(mapOf(ours to junkSig))

        assertEquals(0, count(junk))
        assertFalse(finalizes(junk))
        assertFalse(PsbtAnalyzer.canFinalize(junk))
    }

    @Test
    fun aJunkKeyPathSignatureIsNotFinalizable() {
        val internalKey = XonlyPublicKey(ours)
        val outputKey = internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first
        val signed = witnessPsbt(Script.pay2tr(outputKey), taprootInternalKey = internalKey).signedBy(ourKey)
        assertTrue("a real key-path signature", PsbtAnalyzer.canFinalize(signed))

        val junkInput = (signed.inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput)
            .copy(taprootKeySignature = ByteVector(ByteArray(64) { 1 }))
        val junk = signed.copy(inputs = listOf(junkInput))
        assertEquals(0, count(junk))
        assertFalse(finalizes(junk))
        assertFalse("64 junk bytes under PSBT_IN_TAP_KEY_SIG offered the finalized view", PsbtAnalyzer.canFinalize(junk))
    }

    /** [ourKey]'s BIP-143 signature of input 0 of [psbt], whose spent output pays to [ours]'s key hash. */
    private fun keyHashSignature(psbt: Psbt): ByteVector = ByteVector(
        Transaction.signInput(psbt.global.tx, 0, Script.pay2pkh(ours), SigHash.SIGHASH_ALL, Satoshi(100_000), SigVersion.SIGVERSION_WITNESS_V0, ourKey)
    )

    @Test
    fun aSegwitInputKnownOnlyByItsPreviousTransactionIsNotFinalizable() {
        // vaultovich reads it as a non-witness input, which can't be given a witness. The count
        // still shows its valid signature (PsbtAnalyzerSignatureCountTest), but the view would only fail.
        val nested = Script.pay2wpkh(ours)
        val nestedSegwit = legacyPsbt(Script.pay2sh(nested), nested).let { it.withPartialSigs(mapOf(ours to keyHashSignature(it))) }
        assertEquals(1, count(nestedSegwit))
        assertFalse(PsbtAnalyzer.canFinalize(nestedSegwit))

        val nativeSegwit = legacyPsbt(Script.pay2wpkh(ours)).let { it.withPartialSigs(mapOf(ours to keyHashSignature(it))) }
        assertEquals(1, count(nativeSegwit))
        assertFalse(PsbtAnalyzer.canFinalize(nativeSegwit))
    }

    @Test
    fun aBadSignatureAmongMoreThanMDoesNotSpoilAMultisig() {
        // A 2-of-3 whose first key in script order carries junk: the finalizer took the first m
        // signatures in that order, and the transaction failed validation
        val third = DeterministicWallet.generate(ByteArray(32) { 11 }).privateKey
        val keys = listOf(ours, cosignerKey.publicKey(), third.publicKey()).sortedBy { it.value.toHex() }
        val multisig = Script.createMultiSigMofN(2, keys)
        val firstKey = keys.first()
        val signers = listOf(ourKey, cosignerKey, third).filter { it.publicKey() != firstKey }
        val signed = witnessPsbt(Script.pay2wsh(multisig), witnessScript = multisig).signedBy(*signers.toTypedArray())
        val withJunk = signed.withPartialSigs(signed.inputs[0].partialSigs + (firstKey to junkSig))

        assertEquals(2, count(withJunk))
        assertTrue(finalizes(withJunk))
        assertTrue(PsbtAnalyzer.canFinalize(withJunk))
    }

    @Test
    fun aSignatureOfAnotherSighashTypeThanDeclaredIsNotFinalized() {
        // BIP-174 Input Finalizer: "If the input has a PSBT_IN_SIGHASH_TYPE field, the Input
        // Finalizer must fail to finalize that input if any signature does not match the specified
        // sighash type"
        val unsigned = witnessPsbt(Script.pay2wpkh(ours))
        val signedNone = ByteVector(
            Transaction.signInput(unsigned.global.tx, 0, Script.pay2pkh(ours), SigHash.SIGHASH_NONE, Satoshi(100_000), SigVersion.SIGVERSION_WITNESS_V0, ourKey)
        )
        val undeclared = unsigned.withPartialSigs(mapOf(ours to signedNone))
        assertTrue("a valid SIGHASH_NONE signature", finalizes(undeclared))

        val declaresAll = undeclared.copy(inputs = listOf(
            (undeclared.inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput).copy(sighashType = SigHash.SIGHASH_ALL)
        ))
        assertFalse(finalizes(declaresAll))
        assertFalse(PsbtAnalyzer.canFinalize(declaresAll))
    }

    @Test
    fun aMultisigScriptTheOutputDoesNotHashIsNotFinalizable() {
        val strangersOneOfOne = Script.createMultiSigMofN(1, listOf(stranger))
        val forged = witnessPsbt(Script.pay2wpkh(ours), witnessScript = strangersOneOfOne)
            .withPartialSigs(mapOf(stranger to junkSig))

        assertEquals(0, count(forged))
        assertFalse(PsbtAnalyzer.canFinalize(forged))
    }
}
