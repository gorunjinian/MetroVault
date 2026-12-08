package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_1
import com.gorunjinian.vaultovich.OP_2
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.OP_RETURN
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No signature for a transaction with an output whose script only looks like an address's: a
 * standard template written with a longer push than it needs, such as
 * `OP_0 OP_PUSHDATA1 0x14 <hash160>`. It is not a witness program, so anyone can spend it, and the
 * address it resembles is not where its coins go. No honest wallet pays such a script.
 */
class PsbtSignerLookalikeOutputTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val accountPath = KeyPath("m/84'/0'/0'")
    private val accountKey = master.derivePrivateKey(accountPath)
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val other = DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey
    private val payee = Script.write(Script.pay2wpkh(other))

    private fun key(branch: Long, index: Long) = master.derivePrivateKey(accountPath.append(listOf(branch, index)))
    private val change = Script.write(Script.pay2wpkh(key(1, 0).publicKey))

    /**
     * [script] with its direct push at [at] (a length byte below 0x4c) rewritten with [opcode]:
     * OP_PUSHDATA1 (`4c n`), OP_PUSHDATA2 (`4d n 00`) or OP_PUSHDATA4 (`4e n 00 00 00`).
     */
    private fun widenPush(script: ByteArray, at: Int, opcode: Int = 0x4c): ByteArray {
        val length = script[at]
        val prefix = when (opcode) {
            0x4c -> byteArrayOf(0x4c, length)
            0x4d -> byteArrayOf(0x4d, length, 0)
            0x4e -> byteArrayOf(0x4e, length, 0, 0, 0)
            else -> error("not a pushdata opcode")
        }
        return script.copyOfRange(0, at) + prefix + script.copyOfRange(at + 1, script.size)
    }

    private val prevTx = Transaction(
        2,
        listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
        listOf(TxOut(Satoshi(100_000), Script.pay2wpkh(key(0, 0).publicKey))),
        0
    )

    private fun input(withPrevTx: Boolean = true) = Input.WitnessInput.PartiallySignedWitnessInput(
        prevTx.txOut[0], if (withPrevTx) prevTx else null, null, emptyMap(),
        mapOf(key(0, 0).publicKey to KeyPathWithMaster(fingerprint, accountPath.append(listOf(0L, 0L)))),
        null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
    )

    private fun psbt(vararg scripts: ByteArray, input: Input = input()): Psbt {
        val txOuts = scripts.mapIndexed { i, script -> TxOut(Satoshi(if (i == 0) 10_000L else 1_000L), script) }
        val tx = Transaction(2, listOf(TxIn(OutPoint(prevTx, 0L), ByteVector.empty, 0xfffffffdL)), txOuts, 0)
        val outputs = txOuts.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        return Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), outputs)
    }

    private fun sign(psbt: Psbt, trustWitnessUtxo: Boolean = false) = PsbtSigner.signParsedPsbt(
        psbt, master, accountKey, ScriptType.P2WPKH,
        isTestnet = false, accountPath = accountPath, trustWitnessUtxo = trustWitnessUtxo,
    )

    private fun refusals(psbt: Psbt, trustWitnessUtxo: Boolean = false): List<InputSigningRefusal> {
        val result = sign(psbt, trustWitnessUtxo)
        assertTrue("a signature was released: $result", result is Either.Left)
        return (result as Either.Left).value
    }

    @Test
    fun aWidenedCopyOfTheWalletsChangeScriptIsNotSigned() {
        val refusal = refusals(psbt(payee, widenPush(change, 1))).single()

        assertTrue("$refusal", refusal is InputSigningRefusal.Other)
        assertEquals(
            "output #1 pays a script that looks like an address but is not one",
            (refusal as InputSigningRefusal.Other).reason
        )
    }

    @Test
    fun everyAddressTemplateWithAWiderPushIsRefused() {
        val p2wsh = Script.write(Script.pay2wsh(ByteArray(10) { 7 }))
        val p2tr = Script.write(Script.pay2tr(XonlyPublicKey(other)))
        val p2pkh = Script.write(Script.pay2pkh(other))
        val p2sh = Script.write(Script.pay2sh(Script.pay2wpkh(other)))
        for ((label, script) in listOf(
            "P2WPKH, OP_PUSHDATA2" to widenPush(payee, 1, 0x4d),
            "P2WPKH, OP_PUSHDATA4" to widenPush(payee, 1, 0x4e),
            "P2WSH" to widenPush(p2wsh, 1),
            "P2TR" to widenPush(p2tr, 1),
            "P2PKH" to widenPush(p2pkh, 2),
            "P2SH" to widenPush(p2sh, 1),
        )) {
            val refusals = refusals(psbt(script, change))
            assertTrue("$label: $refusals", refusals.isNotEmpty() && refusals.all { it is InputSigningRefusal.Other })
            assertTrue(label, (refusals.first() as InputSigningRefusal.Other).reason.startsWith("output #0 "))
        }
    }

    @Test
    fun aWitnessProgramOfALengthNoAddressDecodesIsRefused() {
        // Version 1 with a 40-byte program: an address of that shape exists, but vaultovich reads
        // no script back from it, and no soft fork has defined it (anyone can spend it today)
        val undefined = Script.write(listOf(OP_1, OP_PUSHDATA(ByteArray(40) { 3 })))
        assertTrue(refusals(psbt(payee, undefined)).all { it is InputSigningRefusal.Other })
    }

    @Test
    fun aPayToAnchorOutputStillSigns() {
        // OP_1 <0x4e73>: a 2-byte witness program vaultovich does not decode, but the standard
        // pay-to-anchor output that coordinators add for fee bumping
        val anchor = byteArrayOf(0x51, 0x02, 0x4e, 0x73)
        val result = sign(psbt(payee, change, anchor))

        assertTrue("$result", result is Either.Right)
        assertTrue((result as Either.Right).value.psbt.inputs[0].partialSigs.isNotEmpty())
    }

    @Test
    fun aPayToAnchorWrittenWithAWiderPushIsRefused() {
        val refusal = refusals(psbt(payee, widenPush(byteArrayOf(0x51, 0x02, 0x4e, 0x73), 1))).single()

        assertEquals(
            "output #1 pays a script that looks like an address but is not one",
            (refusal as InputSigningRefusal.Other).reason
        )
    }

    @Test
    fun aVersion2WitnessProgramOf32BytesStillSigns() {
        // The shape of BIP-360's P2MR output: an address that decodes back to the same script
        val v2 = Script.write(listOf(OP_2, OP_PUSHDATA(ByteArray(32) { 9 })))
        val result = sign(psbt(payee, change, v2))

        assertTrue("$result", result is Either.Right)
        assertTrue((result as Either.Right).value.psbt.inputs[0].partialSigs.isNotEmpty())
    }

    @Test
    fun signAnywayDoesNotWaiveTheRefusal() {
        val psbt = psbt(payee, widenPush(change, 1), input = input(withPrevTx = false))
        for (trustWitnessUtxo in listOf(false, true)) {
            val refusals = refusals(psbt, trustWitnessUtxo)
            assertTrue("$refusals", refusals.isNotEmpty() && refusals.all { it is InputSigningRefusal.Other })
        }
    }

    @Test
    fun standardOutputsAndScriptsWithoutAnAddressStillSign() {
        val opReturn = Script.write(listOf(OP_RETURN, OP_PUSHDATA("data".toByteArray())))
        val bareMultisig = Script.write(Script.createMultiSigMofN(1, listOf(other)))
        val result = sign(psbt(payee, change, opReturn, bareMultisig))

        assertTrue("$result", result is Either.Right)
        assertTrue((result as Either.Right).value.psbt.inputs[0].partialSigs.isNotEmpty())
    }
}
