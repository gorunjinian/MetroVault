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

    private fun p2wshInput(
        partialSigs: Map<PublicKey, ByteVector>,
        witnessScript: List<ScriptElt> = script,
        output: List<ScriptElt> = Script.pay2wsh(witnessScript),
        redeemScript: List<ScriptElt>? = null,
    ) = Input.WitnessInput.PartiallySignedWitnessInput(
        TxOut(Satoshi(100_000), output), null, null, partialSigs, emptyMap(),
        redeemScript, witnessScript, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
    )

    private fun p2shInput(
        partialSigs: Map<PublicKey, ByteVector>,
        redeemScript: List<ScriptElt> = script,
        output: List<ScriptElt> = Script.pay2sh(redeemScript),
    ): Input {
        val prevTx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
            listOf(TxOut(Satoshi(100_000), output)),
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

    @Test
    fun aMultisigScriptTheOutputDoesNotHashCountsNone() {
        // BIP-174 has a signer check that the output is for the redeem and witness scripts the PSBT
        // supplies. Without that check, a coordinator could attach a 1-of-1 over a stranger's key to
        // any input and have the stranger's signature read as "1 of 1, ready to broadcast".
        val stranger = strangers[0]
        val strangersOneOfOne = Script.createMultiSigMofN(1, listOf(stranger))
        val strangerSigns = mapOf(stranger to sig)

        val onP2wpkh = PsbtAnalyzer.analyzeInputSignatures(p2wshInput(strangerSigns, strangersOneOfOne, Script.pay2wpkh(a)))
        assertFalse(onP2wpkh.isMultisig)
        assertEquals("a stranger's 1-of-1 made a P2WPKH input read as signed", 0, onP2wpkh.currentSignatures)

        val onP2pkh = PsbtAnalyzer.analyzeInputSignatures(p2shInput(strangerSigns, strangersOneOfOne, Script.pay2pkh(a)))
        assertFalse(onP2pkh.isMultisig)
        assertEquals(0, onP2pkh.currentSignatures)

        // Swapped in for the cosigners' 2-of-2, which is what the output hashes
        val swapped = PsbtAnalyzer.analyzeInputSignatures(p2wshInput(strangerSigns, strangersOneOfOne, Script.pay2wsh(script)))
        assertFalse(swapped.isMultisig)
        assertEquals(0, swapped.currentSignatures)
    }

    @Test
    fun nestedMultisigStillCountsItsCosigners() {
        // P2SH-P2WSH: the output hashes the redeem script, which is the witness program of the script
        val redeemScript = Script.pay2wsh(script)
        val info = PsbtAnalyzer.analyzeInputSignatures(
            p2wshInput(mapOf(a to sig, strangers[0] to sig), script, Script.pay2sh(redeemScript), redeemScript)
        )
        assertTrue(info.isMultisig)
        assertEquals(2, info.requiredSignatures)
        assertEquals(1, info.currentSignatures)
    }
}
