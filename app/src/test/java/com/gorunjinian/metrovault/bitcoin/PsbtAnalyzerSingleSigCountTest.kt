package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.bitcoin.OneInputSpend.Companion.JUNK_SIGNATURE
import com.gorunjinian.metrovault.bitcoin.OneInputSpend.Companion.signedBy
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_CHECKSIG
import com.gorunjinian.vaultovich.OP_CHECKSIGVERIFY
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.SigVersion
import com.gorunjinian.vaultovich.XonlyPublicKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * The signature count of a single-sig input, which the review screen and `canFinalize` go by: a
 * signature counts only when its key is the one the spent P2WPKH or P2PKH script pays to and it
 * signs the input, and a finalized input only when its final scriptSig and witness spend its
 * output. A PSBT may carry PSBT_IN_PARTIAL_SIG entries under any key at all, with any bytes as the
 * signature, and a stranger's signature, or junk under the input's own key, made it read as signed.
 */
class PsbtAnalyzerSingleSigCountTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val ourKey: PrivateKey = master.derivePrivateKey(KeyPath("m/84'/0'/0'/0/0")).privateKey
    private val strangerKey: PrivateKey = DeterministicWallet.generate(ByteArray(32) { 7 }).privateKey
    private val ours = ourKey.publicKey()
    private val stranger = strangerKey.publicKey()

    private val v0 = SigVersion.SIGVERSION_WITNESS_V0
    private val base = SigVersion.SIGVERSION_BASE

    private fun count(psbt: Psbt): Int = PsbtAnalyzer.analyzeInputSignatures(psbt, 0).currentSignatures

    @Test
    fun p2wpkhCountsOnlyTheKeyItPaysTo() {
        val spend = OneInputSpend(Script.pay2wpkh(ours))
        val strangers = mapOf(stranger to spend.keyHashSignature(strangerKey))
        val our = mapOf(ours to spend.keyHashSignature(ourKey))
        assertEquals("a stranger's signature made the input read as signed", 0, count(spend.witness(strangers)))
        assertEquals(1, count(spend.witness(our)))
        assertEquals(1, count(spend.witness(strangers + our)))
        assertEquals("junk under our key made the input read as signed", 0, count(spend.witness(mapOf(ours to JUNK_SIGNATURE))))
    }

    @Test
    fun p2pkhCountsOnlyTheKeyItPaysTo() {
        val script = Script.pay2pkh(ours)
        val spend = OneInputSpend(script)
        assertEquals(0, count(spend.legacy(spend.signaturesBy(listOf(strangerKey), script, base))))
        assertEquals(1, count(spend.legacy(spend.signaturesBy(listOf(ourKey), script, base))))
        assertEquals(0, count(spend.legacy(mapOf(ours to JUNK_SIGNATURE))))
        // A legacy input is hashed with the legacy digest
        assertEquals(0, count(spend.legacy(spend.signaturesBy(listOf(ourKey), script, v0))))
    }

    @Test
    fun nestedSegwitCountsTheKeyOfARedeemScriptTheOutputHashes() {
        val redeemScript = Script.pay2wpkh(ours)
        val spend = OneInputSpend(Script.pay2sh(redeemScript))
        assertEquals(1, count(spend.witness(mapOf(ours to spend.keyHashSignature(ourKey)), redeemScript)))
        assertEquals(0, count(spend.witness(mapOf(stranger to spend.keyHashSignature(strangerKey)), redeemScript)))

        // A redeem script for the stranger's key, which the output does not hash: their signature
        // matches the script the PSBT supplies, but not the coin being spent
        val strangersRedeemScript = Script.pay2wpkh(stranger)
        assertEquals(0, count(spend.witness(mapOf(stranger to spend.keyHashSignature(strangerKey)), strangersRedeemScript)))
    }

    @Test
    fun aSingleKeyWitnessScriptCountsTheKeyOfAScriptTheOutputHashes() {
        val witnessScript = Script.pay2pkh(ours)
        val spend = OneInputSpend(Script.pay2wsh(witnessScript))
        assertEquals(1, count(spend.witness(spend.signaturesBy(listOf(ourKey), witnessScript, v0), witnessScript = witnessScript)))
        assertEquals(0, count(spend.witness(spend.signaturesBy(listOf(strangerKey), witnessScript, v0), witnessScript = witnessScript)))

        // Nested in P2SH, the redeem script is the witness program
        val redeemScript = Script.pay2wsh(witnessScript)
        val nested = OneInputSpend(Script.pay2sh(redeemScript))
        assertEquals(1, count(nested.witness(nested.signaturesBy(listOf(ourKey), witnessScript, v0), redeemScript, witnessScript)))

        // A witness script for the stranger's key, which the output does not hash
        val strangersScript = Script.pay2pkh(stranger)
        assertEquals(0, count(spend.witness(spend.signaturesBy(listOf(strangerKey), strangersScript, v0), witnessScript = strangersScript)))
    }

    /** The PSBT that spends [amount] from [ourKey]'s BIP-86 P2TR output, declaring [sighashType]. */
    private fun taprootSpend(sighashType: Int? = null, amount: Satoshi = Satoshi(100_000)): Psbt {
        val internalKey = XonlyPublicKey(ours)
        val spend = OneInputSpend(Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first), amount)
        return spend.witness(sighashType = sighashType, taprootInternalKey = internalKey)
    }

    private fun Psbt.withKeyPathSignature(signature: ByteVector?): Psbt =
        copy(inputs = listOf((inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput).copy(taprootKeySignature = signature)))

    @Test
    fun aTaprootKeyPathSignatureCountsWhenItVerifies() {
        val unsigned = taprootSpend()
        val signed = unsigned.signedBy(ourKey)
        assertEquals(1, count(signed))
        assertEquals(0, count(unsigned))
        assertEquals("64 junk bytes made a taproot input read as signed", 0, count(unsigned.withKeyPathSignature(ByteVector(ByteArray(64) { 1 }))))

        // A real signature, of another transaction
        val elsewhere = taprootSpend(amount = Satoshi(100_001)).signedBy(ourKey).inputs[0].taprootKeySignature
        assertEquals(0, count(unsigned.withKeyPathSignature(elsewhere)))
    }

    @Test
    fun aKeyHashPushedWithOpPushdata1IsNoWitnessProgram() {
        // Consensus reads a witness program from the script's bytes: with the key hash pushed by
        // OP_PUSHDATA1, the output is a legacy script that no BIP-143 signature spends
        val standard = Script.write(Script.pay2wpkh(ours))
        val widened = byteArrayOf(standard[0], 0x4c) + standard.copyOfRange(1, standard.size)
        val spend = OneInputSpend(ByteVector(widened))
        val psbt = spend.witness(mapOf(ours to spend.keyHashSignature(ourKey)))
        assertEquals(0, count(psbt))
        assertNotNull("the review failed to open", PsbtAnalyzer.getPsbtDetails(psbt))
    }

    @Test
    fun aKeyPathSignatureCountsOnlyOnATaprootOutput() {
        // PSBT_IN_TAP_KEY_SIG is read from any witness input, checked only for its length
        val keyPathSig = ByteVector(ByteArray(64) { 1 })
        val p2wpkh = OneInputSpend(Script.pay2wpkh(ours))
        assertEquals(
            "a key-path signature made a P2WPKH input read as signed",
            0, count(p2wpkh.witness(taprootKeySignature = keyPathSig))
        )
        assertEquals(1, count(p2wpkh.witness(mapOf(ours to p2wpkh.keyHashSignature(ourKey)), taprootKeySignature = keyPathSig)))

        val redeemScript = Script.pay2wpkh(ours)
        val nested = OneInputSpend(Script.pay2sh(redeemScript))
        assertEquals(0, count(nested.witness(redeemScript = redeemScript, taprootKeySignature = keyPathSig)))

        val witnessScript = Script.pay2pkh(ours)
        val p2wsh = OneInputSpend(Script.pay2wsh(witnessScript))
        assertEquals(0, count(p2wsh.witness(witnessScript = witnessScript, taprootKeySignature = keyPathSig)))
        assertEquals(
            1,
            count(p2wsh.witness(p2wsh.signaturesBy(listOf(ourKey), witnessScript, v0), witnessScript = witnessScript, taprootKeySignature = keyPathSig))
        )
    }

    @Test
    fun aSignatureCountsOnlyWithTheDeclaredSighashType() {
        // BIP-174, PSBT_IN_SIGHASH_TYPE: "Signatures for this input must use the sighash type"
        val spend = OneInputSpend(Script.pay2wpkh(ours))
        val signedNone = mapOf(ours to spend.keyHashSignature(ourKey, SigHash.SIGHASH_NONE))
        assertEquals("a valid signature", 1, count(spend.witness(signedNone)))
        assertEquals(0, count(spend.witness(signedNone, sighashType = SigHash.SIGHASH_ALL)))
        assertEquals(1, count(spend.witness(signedNone, sighashType = SigHash.SIGHASH_NONE)))

        // On taproot, a 64-byte signature is SIGHASH_DEFAULT, which is not SIGHASH_ALL
        val defaultSig = taprootSpend().signedBy(ourKey).inputs[0].taprootKeySignature
        val declaresAll = taprootSpend(SigHash.SIGHASH_ALL)
        assertEquals(0, count(declaresAll.withKeyPathSignature(defaultSig)))
        assertEquals("vaultovich signs with the declared type", 1, count(declaresAll.signedBy(ourKey)))
    }

    @Test
    fun aP2wshInputWithOnlyItsPreviousTransactionCountsNone() {
        // With PSBT_IN_NON_WITNESS_UTXO alone the input is read as a non-witness input, which keeps no
        // witness script, so the keys the output commits to are unknown. A stranger's signature made
        // a 2-of-2 read as a signed 1-of-1.
        val multisig = Script.createMultiSigMofN(2, listOf(ours, stranger))
        val spend = OneInputSpend(Script.pay2wsh(multisig))
        assertEquals(0, count(spend.legacy(spend.signaturesBy(listOf(strangerKey), multisig, v0))))
        assertEquals(0, count(spend.legacy(spend.signaturesBy(listOf(ourKey, strangerKey), multisig, v0))))

        val keyHashScript = Script.pay2pkh(ours)
        val keyHash = OneInputSpend(Script.pay2wsh(keyHashScript))
        assertEquals(0, count(keyHash.legacy(keyHash.signaturesBy(listOf(ourKey), keyHashScript, v0))))
    }

    @Test
    fun aScriptThatOnlyPushesTheKeyCountsNone() {
        // No single signature completes these scripts, and the finalizer builds a witness only for
        // key-hash scripts, so a signature by a key they push is not the input's signature
        val andV = listOf(OP_PUSHDATA(ours), OP_CHECKSIGVERIFY, OP_PUSHDATA(stranger), OP_CHECKSIG)
        val andVSpend = OneInputSpend(Script.pay2wsh(andV))
        assertEquals(
            "one of two required keys read as signed",
            0, count(andVSpend.witness(andVSpend.signaturesBy(listOf(ourKey), andV, v0), witnessScript = andV))
        )

        val bareMultisig = Script.createMultiSigMofN(2, listOf(ours, stranger))
        val bare = OneInputSpend(bareMultisig)
        assertEquals("a bare 2-of-2 output read as a signed 1-of-1", 0, count(bare.legacy(bare.signaturesBy(listOf(ourKey), bareMultisig, base))))

        val p2pk = listOf(OP_PUSHDATA(ours), OP_CHECKSIG)
        val p2pkSpend = OneInputSpend(Script.pay2wsh(p2pk))
        assertEquals(0, count(p2pkSpend.witness(p2pkSpend.signaturesBy(listOf(ourKey), p2pk, v0), witnessScript = p2pk)))
    }

    @Test
    fun aPayToAnchorInputCountsWithoutAWitness() {
        // BIP-433: a P2A output needs no signature or witness. vaultovich reads one as finalized
        // with an empty witness, and that witness spends it.
        val anchor = OneInputSpend(Script.pay2anchor, Satoshi(240))
        assertEquals(0, Script.witnessPay2anchor.stack.size)
        assertEquals(1, count(anchor.finalizedWitness(Script.witnessPay2anchor)))
    }

    @Test
    fun aFinalizedInputCountsOnlyWithAFinalWitnessThatSpendsIt() {
        val spend = OneInputSpend(Script.pay2wpkh(ours))
        assertEquals("an empty final witness was shown as signed", 0, count(spend.finalizedWitness(ScriptWitness(emptyList()))))
        assertEquals("a made-up final witness was shown as signed", 0, count(spend.finalizedWitness(ScriptWitness(listOf(JUNK_SIGNATURE, ours.value)))))
        assertEquals(1, count(spend.finalizedWitness(ScriptWitness(listOf(spend.keyHashSignature(ourKey), ours.value)))))
    }

    @Test
    fun aFinalizedLegacyInputCountsOnlyWithAScriptSigThatSpendsIt() {
        val script = Script.pay2pkh(ours)
        val spend = OneInputSpend(script)
        val signature = spend.signature(ourKey, script, base)
        assertEquals(0, count(spend.finalizedLegacy(listOf(OP_PUSHDATA(JUNK_SIGNATURE), OP_PUSHDATA(ours.value)))))
        assertEquals(1, count(spend.finalizedLegacy(listOf(OP_PUSHDATA(signature), OP_PUSHDATA(ours.value)))))
    }

    @Test
    fun aFinalizedInputWithoutUtxoCountsNone() {
        // Without the spent output there is nothing to check the final scripts against, and the
        // extractor refuses such an input too
        val spend = OneInputSpend(Script.pay2wpkh(ours))
        fun finalized(witness: ScriptWitness?, scriptSig: List<ScriptElt>?) = spend.psbt(
            Input.FinalizedInputWithoutUtxo(witness, scriptSig, emptySet(), emptySet(), emptySet(), emptySet(), emptyList())
        )
        assertEquals(0, count(finalized(ScriptWitness(emptyList()), null)))
        assertEquals(0, count(finalized(null, emptyList())))
        assertEquals(0, count(finalized(ScriptWitness(listOf(spend.keyHashSignature(ourKey), ours.value)), null)))
    }
}
