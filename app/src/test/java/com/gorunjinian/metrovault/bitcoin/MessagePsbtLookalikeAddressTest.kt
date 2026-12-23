package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.bitcoin.WalletMessageSigner
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.vaultovich.Base58Check
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Sign Message shows the address a scanned BIP-322 message PSBT signs for. vaultovich names it
 * by the `to_spend` script's shape, so a script that only looks like one of the wallet's
 * addresses, here with an `OP_PUSHDATA1` where the template has a direct push, was shown as that
 * address. It is refused before anything is shown.
 */
class MessagePsbtLookalikeAddressTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val receiveKey = master.derivePrivateKey(KeyPath("m/84'/0'/0'/0/0")).publicKey

    private val chain = Block.LivenetGenesisBlock.hash
    private val address = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
    private val message = "I authorize the transfer of my account to the bearer of this signature."

    /** A message PSBT for [message] whose `to_spend` output pays [script], as Sparrow writes one. */
    private fun messageRequest(script: ByteVector): Psbt {
        val toSpend = Bip322.toSpend(script, message)
        val toSign = Bip322.toSign(toSpend)
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            toSpend.txOut[0], null, null, emptyMap(), emptyMap(),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val label = DataEntry(ByteVector(byteArrayOf(Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE)), ByteVector(message.encodeToByteArray()))
        val written = Psbt(
            Global(0, toSign, emptyList(), listOf(label)),
            listOf(input),
            toSign.txOut.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        )
        val read = Psbt.read(Psbt.write(written).toByteArray())
        assertTrue("premise: the PSBT decodes: $read", read is Either.Right)
        return (read as Either.Right).value
    }

    private fun bytes(vararg parts: ByteArray) = ByteVector(parts.fold(ByteArray(0)) { all, part -> all + part })

    @Test
    fun aRequestForAScriptThatOnlyLooksLikeOurAddressIsRefused() {
        // OP_0 OP_PUSHDATA1 0x14 <hash160>: not a witness program, so anyone can spend it
        val lookalike = bytes(byteArrayOf(0x00, 0x4c, 0x14), receiveKey.hash160())
        val request = messageRequest(lookalike)
        assertEquals(
            "premise: vaultovich names the wallet's own address for it",
            Bip322.MessagePsbtRequest(address, message), Bip322.parseMessagePsbt(request, chain)
        )

        val refused = WalletMessageSigner.messagePsbtRequest(request, chain)
        assertTrue("shown as $address: $refused", refused.isFailure)
        assertTrue(
            refused.exceptionOrNull()?.message,
            refused.exceptionOrNull()?.message.orEmpty().contains("non-standard script (${lookalike.toHex()})")
        )
    }

    @Test
    fun aTaprootLookalikeIsRefusedToo() {
        // OP_1 OP_PUSHDATA1 0x20 <32 bytes>
        val program = receiveKey.value.toByteArray().copyOfRange(1, 33)
        val request = messageRequest(bytes(byteArrayOf(0x51, 0x4c, 0x20), program))
        assertTrue("premise: vaultovich names an address for it", Bip322.parseMessagePsbt(request, chain) != null)

        assertTrue(WalletMessageSigner.messagePsbtRequest(request, chain).isFailure)
    }

    /**
     * The scanner and Sign PSBT read a PSBT whose global xpub doesn't fit its path by leaving that
     * xpub out (`PsbtUtils.readPsbt`), so Sign Message has to as well.
     */
    @Test
    fun aGlobalXpubThatDoesNotFitItsPathIsNoReasonToRefuse() {
        val bytes = Psbt.write(messageRequest(ByteVector(Script.write(Script.pay2wpkh(receiveKey))))).toByteArray()
        val accountKey = master.derivePrivateKey(KeyPath("m/84'/0'/0'")).extendedPublicKey
        val entry = ByteArrayOutputStream().apply {
            write(byteArrayOf(79, 0x01) + Base58Check.decode(accountKey.encode(DeterministicWallet.xpub)).let { (prefix, key) -> byteArrayOf(prefix) + key })
            // The key is 3 levels deep; the path written for it has 4
            write(byteArrayOf(20) + ByteArray(20))
        }.toByteArray()
        val psbt = bytes.copyOfRange(0, 5) + entry + bytes.copyOfRange(5, bytes.size)
        assertTrue("premise: vaultovich refuses it", Psbt.read(psbt) is Either.Left)

        assertEquals(
            Bip322.MessagePsbtRequest(address, message),
            WalletMessageSigner.messagePsbtRequest(PsbtUtils.parsePsbt(Base64.getEncoder().encodeToString(psbt))!!, chain).getOrThrow()
        )
        assertNull(PsbtUtils.parsePsbt("not a PSBT"))
    }

    @Test
    fun theStandardScriptOfTheSameAddressIsStillShown() {
        val request = messageRequest(ByteVector(Script.write(Script.pay2wpkh(receiveKey))))

        assertEquals(
            Bip322.MessagePsbtRequest(address, message),
            WalletMessageSigner.messagePsbtRequest(request, chain).getOrNull()
        )
    }
}
