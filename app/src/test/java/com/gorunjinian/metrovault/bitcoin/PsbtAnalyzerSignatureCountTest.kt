package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "x of m signatures" the multisig card shows counts only signatures by keys the input's
 * script contains. The PSBT may carry PSBT_IN_PARTIAL_SIG entries from any key at all, and counting
 * those let a coordinator show "2 of 2 signatures, ready to broadcast" for an input no cosigner had
 * signed.
 */
class PsbtAnalyzerSignatureCountTest {

    private fun cosignerKey(words: String): PublicKey =
        DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
            .derivePrivateKey(KeyPath("m/48'/0'/0'/2'/0/0")).publicKey

    private val a = cosignerKey("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = cosignerKey("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val strangers = (1..2).map { DeterministicWallet.generate(ByteArray(32) { i -> (i + it).toByte() }).publicKey }

    /** A 2-of-2 over the cosigners' keys, sorted as sortedmulti does. */
    private val script = Script.createMultiSigMofN(2, listOf(a, b).sortedBy { it.value.toHex() })

    /** A placeholder DER signature with SIGHASH_ALL; the count never verifies signatures. */
    private val sig = ByteVector("300602010102010101")

    private fun p2wshInput(partialSigs: Map<PublicKey, ByteVector>, witnessScript: List<ScriptElt> = script) =
        Input.WitnessInput.PartiallySignedWitnessInput(
            TxOut(Satoshi(100_000), Script.pay2wsh(witnessScript)), null, null, partialSigs, emptyMap(),
            null, witnessScript, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )

    private fun p2shInput(partialSigs: Map<PublicKey, ByteVector>, redeemScript: List<ScriptElt> = script): Input {
        val prevTx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
            listOf(TxOut(Satoshi(100_000), Script.pay2sh(redeemScript))),
            0
        )
        return Input.NonWitnessInput.PartiallySignedNonWitnessInput(
            prevTx, 0, null, partialSigs, emptyMap(), redeemScript, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
    }

    @Test
    fun signaturesByKeysOutsideTheWitnessScriptDoNotCount() {
        val info = PsbtAnalyzer.analyzeInputSignatures(p2wshInput(strangers.associateWith { sig }))

        assertTrue(info.isMultisig)
        assertEquals(2, info.requiredSignatures)
        assertEquals("two strangers' signatures made the card read '2 of 2'", 0, info.currentSignatures)
    }

    @Test
    fun signaturesByKeysOutsideTheRedeemScriptDoNotCount() {
        val info = PsbtAnalyzer.analyzeInputSignatures(p2shInput(strangers.associateWith { sig }))

        assertTrue(info.isMultisig)
        assertEquals(0, info.currentSignatures)
    }

    @Test
    fun onlyTheCosignersSignaturesCount() {
        val oneCosignerAndAStranger = mapOf(a to sig, strangers[0] to sig)
        assertEquals(1, PsbtAnalyzer.analyzeInputSignatures(p2wshInput(oneCosignerAndAStranger)).currentSignatures)
        assertEquals(1, PsbtAnalyzer.analyzeInputSignatures(p2shInput(oneCosignerAndAStranger)).currentSignatures)
        assertEquals(2, PsbtAnalyzer.analyzeInputSignatures(p2wshInput(mapOf(a to sig, b to sig))).currentSignatures)
    }

    @Test
    fun scriptsThatAreNotMultisigKeepTheirCount() {
        // A nested segwit input that carries only its previous transaction parses as a non-witness
        // input, and its redeem script pushes a key hash rather than the key
        val nestedSegwit = PsbtAnalyzer.analyzeInputSignatures(p2shInput(mapOf(a to sig), Script.pay2wpkh(a)))
        assertFalse(nestedSegwit.isMultisig)
        assertEquals("a signed input read 0 signatures", 1, nestedSegwit.currentSignatures)

        val keyHashInWitnessScript = PsbtAnalyzer.analyzeInputSignatures(p2wshInput(mapOf(a to sig), Script.pay2pkh(a)))
        assertFalse(keyHashInWitnessScript.isMultisig)
        assertEquals(1, keyHashInWitnessScript.currentSignatures)
    }
}
