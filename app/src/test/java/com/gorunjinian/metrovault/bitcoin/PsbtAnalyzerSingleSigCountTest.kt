package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_CHECKSIG
import com.gorunjinian.vaultovich.OP_CHECKSIGVERIFY
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The signature count of a single-sig input, which the review screen and `canFinalize` go by: a
 * signature counts only when its key is the one the spent P2WPKH or P2PKH script pays to, and a
 * finalized input only when it carries its final scriptSig or witness. A PSBT may carry
 * PSBT_IN_PARTIAL_SIG entries under any key at all, and a stranger's signature made the input read
 * as signed.
 */
class PsbtAnalyzerSingleSigCountTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val ours: PublicKey = master.derivePrivateKey(KeyPath("m/84'/0'/0'/0/0")).publicKey
    private val stranger: PublicKey = DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey

    /** A placeholder DER signature with SIGHASH_ALL; the count never verifies signatures. */
    private val sig = ByteVector("300602010102010101")

    private fun witnessInput(
        script: List<ScriptElt>,
        signers: List<PublicKey>,
        redeemScript: List<ScriptElt>? = null,
        taprootKeySignature: ByteVector? = null,
        witnessScript: List<ScriptElt>? = null,
    ) = Input.WitnessInput.PartiallySignedWitnessInput(
        TxOut(Satoshi(100_000), script), null, null, signers.associateWith { sig }, emptyMap(),
        redeemScript, witnessScript, emptySet(), emptySet(), emptySet(), emptySet(), taprootKeySignature, emptyMap(), null, emptyList()
    )

    private fun legacyInput(script: List<ScriptElt>, signers: List<PublicKey>): Input {
        val prevTx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
            listOf(TxOut(Satoshi(100_000), script)),
            0
        )
        return Input.NonWitnessInput.PartiallySignedNonWitnessInput(
            prevTx, 0, null, signers.associateWith { sig }, emptyMap(), null, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
    }

    private fun count(input: Input): Int = PsbtAnalyzer.analyzeInputSignatures(input).currentSignatures

    @Test
    fun p2wpkhCountsOnlyTheKeyItPaysTo() {
        val script = Script.pay2wpkh(ours)
        assertEquals("a stranger's signature made the input read as signed", 0, count(witnessInput(script, listOf(stranger))))
        assertEquals(1, count(witnessInput(script, listOf(ours))))
        assertEquals(1, count(witnessInput(script, listOf(stranger, ours))))
    }

    @Test
    fun p2pkhCountsOnlyTheKeyItPaysTo() {
        val script = Script.pay2pkh(ours)
        assertEquals(0, count(legacyInput(script, listOf(stranger))))
        assertEquals(1, count(legacyInput(script, listOf(ours))))
    }

    @Test
    fun nestedSegwitCountsTheKeyOfARedeemScriptTheOutputHashes() {
        val redeemScript = Script.pay2wpkh(ours)
        val output = Script.pay2sh(redeemScript)
        assertEquals(1, count(witnessInput(output, listOf(ours), redeemScript)))
        assertEquals(0, count(witnessInput(output, listOf(stranger), redeemScript)))

        // A redeem script for the stranger's key, which the output does not hash: their signature
        // matches the script the PSBT supplies, but not the coin being spent
        val strangersRedeemScript = Script.pay2wpkh(stranger)
        assertEquals(0, count(witnessInput(output, listOf(stranger), strangersRedeemScript)))
    }

    @Test
    fun aSingleKeyWitnessScriptCountsTheKeyOfAScriptTheOutputHashes() {
        val witnessScript = Script.pay2pkh(ours)
        val output = Script.pay2wsh(witnessScript)
        assertEquals(1, count(witnessInput(output, listOf(ours), witnessScript = witnessScript)))
        assertEquals(0, count(witnessInput(output, listOf(stranger), witnessScript = witnessScript)))

        // Nested in P2SH, the redeem script is the witness program
        val redeemScript = Script.pay2wsh(witnessScript)
        assertEquals(1, count(witnessInput(Script.pay2sh(redeemScript), listOf(ours), redeemScript, witnessScript = witnessScript)))

        // A witness script for the stranger's key, which the output does not hash
        assertEquals(0, count(witnessInput(output, listOf(stranger), witnessScript = Script.pay2pkh(stranger))))
    }

    @Test
    fun aTaprootKeyPathSignatureCounts() {
        val script = Script.pay2tr(ours.xOnly())
        assertEquals(1, count(witnessInput(script, emptyList(), taprootKeySignature = ByteVector(ByteArray(64) { 1 }))))
        assertEquals(0, count(witnessInput(script, emptyList())))
    }

    @Test
    fun aKeyPathSignatureCountsOnlyOnATaprootOutput() {
        // PSBT_IN_TAP_KEY_SIG is read from any witness input, checked only for its length
        val keyPathSig = ByteVector(ByteArray(64) { 1 })
        val p2wpkh = Script.pay2wpkh(ours)
        assertEquals(
            "a key-path signature made a P2WPKH input read as signed",
            0, count(witnessInput(p2wpkh, emptyList(), taprootKeySignature = keyPathSig))
        )
        assertEquals(1, count(witnessInput(p2wpkh, listOf(ours), taprootKeySignature = keyPathSig)))

        val redeemScript = Script.pay2wpkh(ours)
        assertEquals(0, count(witnessInput(Script.pay2sh(redeemScript), emptyList(), redeemScript, keyPathSig)))

        val witnessScript = Script.pay2pkh(ours)
        val p2wsh = Script.pay2wsh(witnessScript)
        assertEquals(0, count(witnessInput(p2wsh, emptyList(), taprootKeySignature = keyPathSig, witnessScript = witnessScript)))
        assertEquals(1, count(witnessInput(p2wsh, listOf(ours), taprootKeySignature = keyPathSig, witnessScript = witnessScript)))
    }

    @Test
    fun aP2wshInputWithOnlyItsPreviousTransactionCountsNone() {
        // With PSBT_IN_NON_WITNESS_UTXO alone the input is read as a non-witness input, which keeps no
        // witness script, so the keys the output commits to are unknown. A stranger's signature made
        // a 2-of-2 read as a signed 1-of-1.
        val multisig = Script.createMultiSigMofN(2, listOf(ours, stranger))
        assertEquals(0, count(legacyInput(Script.pay2wsh(multisig), listOf(stranger))))
        assertEquals(0, count(legacyInput(Script.pay2wsh(multisig), listOf(ours, stranger))))
        assertEquals(0, count(legacyInput(Script.pay2wsh(Script.pay2pkh(ours)), listOf(ours))))
    }

    @Test
    fun aScriptThatOnlyPushesTheKeyCountsNone() {
        // No single signature completes these scripts, and the finalizer builds a witness only for
        // key-hash scripts, so a signature by a key they push is not the input's signature
        val andV = listOf(OP_PUSHDATA(ours), OP_CHECKSIGVERIFY, OP_PUSHDATA(stranger), OP_CHECKSIG)
        assertEquals(
            "one of two required keys read as signed",
            0, count(witnessInput(Script.pay2wsh(andV), listOf(ours), witnessScript = andV))
        )

        val bareMultisig = Script.createMultiSigMofN(2, listOf(ours, stranger))
        assertEquals("a bare 2-of-2 output read as a signed 1-of-1", 0, count(legacyInput(bareMultisig, listOf(ours))))

        val p2pk = listOf(OP_PUSHDATA(ours), OP_CHECKSIG)
        assertEquals(0, count(witnessInput(Script.pay2wsh(p2pk), listOf(ours), witnessScript = p2pk)))
    }

    @Test
    fun aPayToAnchorInputCountsWithoutAWitness() {
        // BIP-433: a P2A output needs no signature or witness. vaultovich reads one as finalized
        // with an empty witness, which would otherwise read as unsigned.
        val anchor = Input.WitnessInput.FinalizedWitnessInput(
            TxOut(Satoshi(240), Script.pay2anchor), null, Script.witnessPay2anchor, null,
            emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
        assertEquals(0, Script.witnessPay2anchor.stack.size)
        assertEquals(1, count(anchor))
    }

    @Test
    fun aFinalizedInputCountsOnlyWithItsFinalWitness() {
        fun finalized(witness: ScriptWitness) = Input.WitnessInput.FinalizedWitnessInput(
            TxOut(Satoshi(100_000), Script.pay2wpkh(ours)), null, witness, null,
            emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
        assertEquals("an empty final witness was shown as signed", 0, count(finalized(ScriptWitness(emptyList()))))
        assertEquals(1, count(finalized(ScriptWitness(listOf(sig, ours.value)))))
    }

    @Test
    fun aFinalizedInputWithoutUtxoCountsOnlyWithAFinalScript() {
        fun finalized(witness: ScriptWitness?, scriptSig: List<ScriptElt>?) = Input.FinalizedInputWithoutUtxo(
            witness, scriptSig, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
        assertEquals(0, count(finalized(ScriptWitness(emptyList()), null)))
        assertEquals(0, count(finalized(null, emptyList())))
        assertEquals(1, count(finalized(ScriptWitness(listOf(sig, ours.value)), null)))
    }
}
