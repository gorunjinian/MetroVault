package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.bitcoin.OneInputSpend.Companion.JUNK_SIGNATURE
import com.gorunjinian.metrovault.domain.service.psbt.MultisigScript
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_2
import com.gorunjinian.vaultovich.OP_CHECKMULTISIG
import com.gorunjinian.vaultovich.OP_CODESEPARATOR
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.SigVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "x of m signatures" the multisig card shows counts only valid signatures, by keys the input's
 * script contains (#32). The PSBT may carry PSBT_IN_PARTIAL_SIG entries from any key at all, with
 * any bytes as the signature: counting by key let a coordinator show "2 of 2 signatures, ready to
 * broadcast" for an input no cosigner had signed, with strangers' signatures or with junk under
 * the cosigners' own keys, which the coordinator knows from their xpubs.
 */
class PsbtAnalyzerSignatureCountTest {

    private fun cosignerKey(words: String): PrivateKey =
        DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
            .derivePrivateKey(KeyPath("m/48'/0'/0'/2'/0/0")).privateKey

    private val a = cosignerKey("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = cosignerKey("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val strangers = (1..2).map { DeterministicWallet.generate(ByteArray(32) { i -> (i + it).toByte() }).privateKey }

    /** A 2-of-2 over the cosigners' keys, sorted as sortedmulti does. */
    private val script = Script.createMultiSigMofN(2, listOf(a, b).map { it.publicKey() }.sortedBy { it.value.toHex() })

    private val v0 = SigVersion.SIGVERSION_WITNESS_V0
    private val base = SigVersion.SIGVERSION_BASE

    private val p2wsh = OneInputSpend(Script.pay2wsh(script))
    private val p2sh = OneInputSpend(Script.pay2sh(script))

    /** [keys]' signatures of the P2WSH 2-of-2 input, as cosigners make them (BIP-143). */
    private fun p2wshSigs(vararg keys: PrivateKey) = p2wsh.signaturesBy(keys.toList(), script, v0)

    /** [keys]' signatures of the P2SH 2-of-2 input, as cosigners make them (legacy digest). */
    private fun p2shSigs(vararg keys: PrivateKey) = p2sh.signaturesBy(keys.toList(), script, base)

    private fun info(psbt: Psbt) = PsbtAnalyzer.analyzeInputSignatures(psbt, 0)

    private fun count(psbt: Psbt) = info(psbt).currentSignatures

    @Test
    fun signaturesByKeysOutsideTheWitnessScriptDoNotCount() {
        // Valid signatures of this very input, by keys the script doesn't hold
        val info = info(p2wsh.witness(p2wshSigs(*strangers.toTypedArray()), witnessScript = script))

        assertTrue(info.isMultisig)
        assertEquals(2, info.requiredSignatures)
        assertEquals("two strangers' signatures made the card read '2 of 2'", 0, info.currentSignatures)
    }

    @Test
    fun signaturesByKeysOutsideTheRedeemScriptDoNotCount() {
        val info = info(p2sh.legacy(p2shSigs(*strangers.toTypedArray()), script))

        assertTrue(info.isMultisig)
        assertEquals(0, info.currentSignatures)
    }

    @Test
    fun onlyTheCosignersSignaturesCount() {
        assertEquals(1, count(p2wsh.witness(p2wshSigs(a, strangers[0]), witnessScript = script)))
        assertEquals(1, count(p2sh.legacy(p2shSigs(a, strangers[0]), script)))
        assertEquals(2, count(p2wsh.witness(p2wshSigs(a, b), witnessScript = script)))
        assertEquals(2, count(p2sh.legacy(p2shSigs(a, b), script)))
    }

    @Test
    fun aCosignersKeyCountsOnlyWithItsValidSignature() {
        val junkUnderBoth = mapOf(a.publicKey() to JUNK_SIGNATURE, b.publicKey() to JUNK_SIGNATURE)
        assertEquals(
            "junk under both cosigners' keys read '2 of 2, ready to broadcast'",
            0, count(p2wsh.witness(junkUnderBoth, witnessScript = script))
        )
        assertEquals(0, count(p2sh.legacy(junkUnderBoth, script)))
        assertEquals(1, count(p2wsh.witness(p2wshSigs(b) + (a.publicKey() to JUNK_SIGNATURE), witnessScript = script)))

        // Real signatures by the cosigners, but not of this input: of another transaction, under
        // the other cosigner's key, and over the legacy digest of a segwit input
        val otherSpend = OneInputSpend(Script.pay2wsh(script), Satoshi(100_001))
        val ofAnotherTransaction = otherSpend.signaturesBy(listOf(a, b), script, v0)
        assertEquals(0, count(p2wsh.witness(ofAnotherTransaction, witnessScript = script)))

        val swapped = p2wshSigs(a, b).let { sigs -> mapOf(a.publicKey() to sigs.getValue(b.publicKey()), b.publicKey() to sigs.getValue(a.publicKey())) }
        assertEquals(0, count(p2wsh.witness(swapped, witnessScript = script)))

        val legacyDigest = p2wsh.signaturesBy(listOf(a, b), script, base)
        assertEquals(0, count(p2wsh.witness(legacyDigest, witnessScript = script)))
    }

    @Test
    fun scriptsThatAreNotMultisigKeepTheirCount() {
        // A nested segwit input that carries only its previous transaction parses as a non-witness
        // input, and its redeem script pushes a key hash rather than the key. Its signature is
        // still a BIP-143 one, whatever class vaultovich reads the input into.
        val redeemScript = Script.pay2wpkh(a.publicKey())
        val nested = OneInputSpend(Script.pay2sh(redeemScript))
        val nestedSegwit = info(nested.legacy(mapOf(a.publicKey() to nested.keyHashSignature(a)), redeemScript))
        assertFalse(nestedSegwit.isMultisig)
        assertEquals("a signed input read 0 signatures", 1, nestedSegwit.currentSignatures)

        // Signed with the legacy digest, as a non-witness input would be (vaultovich #6): invalid
        val legacyDigest = nested.signature(a, redeemScript, base)
        assertEquals(0, count(nested.legacy(mapOf(a.publicKey() to legacyDigest), redeemScript)))

        val keyHashScript = Script.pay2pkh(a.publicKey())
        val keyHash = OneInputSpend(Script.pay2wsh(keyHashScript))
        val keyHashInWitnessScript = info(keyHash.witness(keyHash.signaturesBy(listOf(a), keyHashScript, v0), witnessScript = keyHashScript))
        assertFalse(keyHashInWitnessScript.isMultisig)
        assertEquals(1, keyHashInWitnessScript.currentSignatures)
    }

    @Test
    fun aMultisigScriptTheOutputDoesNotHashCountsNone() {
        // BIP-174 has a signer check that the output is for the redeem and witness scripts the PSBT
        // supplies. Without that check, a coordinator could attach a 1-of-1 over a stranger's key to
        // any input and have the stranger's signature read as "1 of 1, ready to broadcast". The
        // stranger's signature is valid for the script the PSBT supplies.
        val stranger = strangers[0]
        val strangersOneOfOne = Script.createMultiSigMofN(1, listOf(stranger.publicKey()))

        val p2wpkh = OneInputSpend(Script.pay2wpkh(a.publicKey()))
        val onP2wpkh = info(p2wpkh.witness(p2wpkh.signaturesBy(listOf(stranger), strangersOneOfOne, v0), witnessScript = strangersOneOfOne))
        assertFalse(onP2wpkh.isMultisig)
        assertEquals("a stranger's 1-of-1 made a P2WPKH input read as signed", 0, onP2wpkh.currentSignatures)

        val p2pkh = OneInputSpend(Script.pay2pkh(a.publicKey()))
        val onP2pkh = info(p2pkh.legacy(p2pkh.signaturesBy(listOf(stranger), strangersOneOfOne, base), strangersOneOfOne))
        assertFalse(onP2pkh.isMultisig)
        assertEquals(0, onP2pkh.currentSignatures)

        // Swapped in for the cosigners' 2-of-2, which is what the output hashes
        val swapped = info(p2wsh.witness(p2wsh.signaturesBy(listOf(stranger), strangersOneOfOne, v0), witnessScript = strangersOneOfOne))
        assertFalse(swapped.isMultisig)
        assertEquals(0, swapped.currentSignatures)
    }

    @Test
    fun nestedMultisigStillCountsItsCosigners() {
        // P2SH-P2WSH: the output hashes the redeem script, which is the witness program of the script
        val redeemScript = Script.pay2wsh(script)
        val nested = OneInputSpend(Script.pay2sh(redeemScript))
        val sigs = nested.signaturesBy(listOf(a, strangers[0]), script, v0)
        val info = info(nested.witness(sigs, redeemScript, script))
        assertTrue(info.isMultisig)
        assertEquals(2, info.requiredSignatures)
        assertEquals(1, info.currentSignatures)

        assertEquals(2, count(nested.witness(nested.signaturesBy(listOf(a, b), script, v0), redeemScript, script)))
    }

    @Test
    fun anInputWithASignatureOfAnotherSighashTypeCountsNone() {
        // BIP-174, PSBT_IN_SIGHASH_TYPE: "Signatures for this input must use the sighash type,
        // finalizers must fail to finalize inputs which have signatures that do not match"
        val all = SigHash.SIGHASH_ALL
        val signedNone = p2wsh.signature(b, script, v0, SigHash.SIGHASH_NONE)
        val aAllBNone = p2wshSigs(a) + (b.publicKey() to signedNone)

        assertEquals("both are valid signatures", 2, count(p2wsh.witness(aAllBNone, witnessScript = script)))
        assertEquals(0, count(p2wsh.witness(aAllBNone, witnessScript = script, sighashType = all)))
        assertEquals(2, count(p2wsh.witness(p2wshSigs(a, b), witnessScript = script, sighashType = all)))

        // Even a signature that isn't the input's: a finalizer that follows BIP-174 refuses it
        val strangerNone = p2wsh.signature(strangers[0], script, v0, SigHash.SIGHASH_NONE)
        assertEquals(
            0,
            count(p2wsh.witness(p2wshSigs(a, b) + (strangers[0].publicKey() to strangerNone), witnessScript = script, sighashType = all))
        )
    }

    @Test
    fun onlyAnExactMultisigScriptIsAMultisig() {
        val (k1, k2) = listOf(a, b).map { OP_PUSHDATA(it.publicKey()) }
        assertEquals(2 to 2, MultisigScript.of(script)?.let { it.required to it.keys.size })
        assertEquals(1 to 2, MultisigScript.of(Script.createMultiSigMofN(1, listOf(a, b).map { it.publicKey() }))?.let { it.required to it.keys.size })

        // A third key that OP_2 doesn't count, and an OP_CODESEPARATOR, which changes what the
        // signatures hash
        val extraKey = listOf(OP_2, k1, k2, OP_PUSHDATA(strangers[0].publicKey()), OP_2, OP_CHECKMULTISIG)
        assertNull(MultisigScript.of(extraKey))
        val codeSeparator = listOf(OP_2, k1, OP_CODESEPARATOR, k2, OP_2, OP_CHECKMULTISIG)
        assertNull(MultisigScript.of(codeSeparator))
    }
}
