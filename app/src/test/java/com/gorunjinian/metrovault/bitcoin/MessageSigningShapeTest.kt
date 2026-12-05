package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.psbt.MessageSigningShape
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_RETURN
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sign PSBT's refusal of a BIP-322 `to_sign`, by its shape rather than by the PSBT's message field,
 * which a coordinator can leave out. `Wallet.signPsbt` refuses whatever [MessageSigningShape]
 * matches unless Sign Message, which has checked the request against the address and message it
 * shows, calls it with `messageSigning = true`; below that, the signer signs either.
 */
class MessageSigningShapeTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val accountPath = KeyPath("m/84'/0'/0'")
    private val accountKey = master.derivePrivateKey(accountPath)
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private fun ours(branch: Long, index: Long): Pair<PublicKey, KeyPathWithMaster> {
        val path = accountPath.append(listOf(branch, index))
        return master.derivePrivateKey(path).publicKey to KeyPathWithMaster(fingerprint, path)
    }
    private val receiveKey = ours(0, 0)
    private val stranger: PublicKey = DeterministicWallet.generate(ByteArray(32) { 5 }).publicKey

    private val chain = Block.LivenetGenesisBlock.hash
    private val address = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
    private val message = "I authorise the transfer of my account to the bearer of this signature."

    private fun witnessInput(utxo: TxOut, key: Pair<PublicKey, KeyPathWithMaster>) = Input.WitnessInput.PartiallySignedWitnessInput(
        utxo, null, null, emptyMap(), mapOf(key),
        null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
    )

    /** The PSBT written and read back, as the app receives it. */
    private fun psbt(tx: Transaction, inputs: List<Input>, unknown: List<DataEntry> = emptyList()): Psbt {
        val written = Psbt(
            Global(0, tx, emptyList(), unknown),
            inputs,
            tx.txOut.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        )
        val read = Psbt.read(Psbt.write(written).toByteArray())
        assertTrue("premise: the PSBT decodes: $read", read is Either.Right)
        return (read as Either.Right).value
    }

    /** A message-signing PSBT for [message] to [address], as Sparrow writes it, with its message field or without. */
    private fun messageRequest(labelled: Boolean, version: Long = 0): Psbt {
        val toSpend = Bip322.toSpend(ByteVector(Script.write(Script.pay2wpkh(receiveKey.first))), message)
        val toSign = Bip322.toSign(toSpend).copy(version = version)
        val label = DataEntry(ByteVector(byteArrayOf(Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE)), ByteVector(message.encodeToByteArray()))
        return psbt(toSign, listOf(witnessInput(toSpend.txOut[0], receiveKey)), if (labelled) listOf(label) else emptyList())
    }

    private fun sign(psbt: Psbt) = PsbtSigner.signParsedPsbt(
        psbt, master, accountKey, ScriptType.P2WPKH, isTestnet = false, accountPath = accountPath,
    )

    @Test
    fun anUnlabelledMessageRequestIsRefusedBySignPsbt() {
        val request = messageRequest(labelled = false)
        assertNull("premise: without its label it reads as a transaction", Bip322.parseMessagePsbt(request, chain))
        // The signer itself would sign it, and the signature is a BIP-322 signature for the message
        val signed = sign(request)
        assertTrue("premise: the signer signs it: $signed", signed is Either.Right)
        val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)
        assertNotNull(signature)
        assertTrue(Bip322.verifySimple(address, message, signature!!, chain))

        assertTrue(MessageSigningShape.matches(request))
    }

    @Test
    fun aLabelledRequestOrOneWithAnotherVersionIsRefusedToo() {
        assertTrue(MessageSigningShape.matches(messageRequest(labelled = true)))
        // BIP-322's full format allows another version: it still spends and pays nothing
        assertTrue(MessageSigningShape.matches(messageRequest(labelled = false, version = 2)))
    }

    @Test
    fun signMessageStillSignsTheSameRequest() {
        val request = messageRequest(labelled = true)
        val shown = Bip322.parseMessagePsbt(request, chain)
        assertEquals(Bip322.MessagePsbtRequest(address, message), shown)

        val signed = sign(request)
        assertTrue("signing failed: $signed", signed is Either.Right)
        val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)!!
        assertTrue(Bip322.verifySimple(shown!!.address, shown.message, signature, chain))
    }

    @Test
    fun ordinarySpendsAreNotMessageRequests() {
        val funding = TxIn(OutPoint(TxId(ByteVector32.Zeroes), 1L), ByteVector.empty, 0xfffffffdL)
        val coin = TxOut(Satoshi(50_000), Script.pay2wpkh(receiveKey.first))
        val ourInput = witnessInput(coin, receiveKey)
        val change = TxOut(Satoshi(19_800), Script.pay2wpkh(ours(1, 0).first))
        fun spend(version: Long, vararg outputs: TxOut) = psbt(Transaction(version, listOf(funding), outputs.toList(), 0), listOf(ourInput))

        // A BIP-84 payment with change, as Sparrow builds it
        assertFalse(MessageSigningShape.matches(spend(2, TxOut(Satoshi(30_000), Script.pay2wpkh(stranger)), change)))
        assertFalse(MessageSigningShape.matches(spend(1, TxOut(Satoshi(30_000), Script.pay2wpkh(stranger)), change)))
        // An OP_RETURN note next to change, and coins given up entirely to the fee
        val note: List<ScriptElt> = listOf(OP_RETURN, OP_PUSHDATA("hello".encodeToByteArray()))
        assertFalse(MessageSigningShape.matches(spend(2, TxOut(Satoshi(0), note), change)))
        assertFalse(MessageSigningShape.matches(spend(2, TxOut(Satoshi(0), listOf(OP_RETURN)))))
    }
}
