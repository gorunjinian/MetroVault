package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The strip-and-retry that reads PSBTs whose global xpubs vaultovich rejects. It parses
 * attacker-supplied bytes on every scan and before every signing, so whatever it is given it must
 * return, and it must remove the xpub entries and nothing else.
 */
class PsbtXpubStrippingTest {

    private val magic = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xFF.toByte())

    /**
     * 15 bytes: the magic, a key length written as the 9-byte compact size `ff f7ffffffffffffff`,
     * and key type 0x01. `readVarint` returns that length as a negative Long (-9). It passed the
     * `pos + keyLen > size` check and `pos += keyLen` moved the cursor back to where it started, so
     * the loop never ended. A QR code with these bytes pinned a core and froze the scanner.
     */
    @Test(timeout = 10_000)
    fun negativeKeyLengthIsRejectedInsteadOfLoopingForever() {
        val bytes = magic + ByteVector("fff7ffffffffffffff01").toByteArray()
        assertTrue("vaultovich rejects these bytes, so the strip-and-retry runs", Psbt.read(bytes) is Either.Left)

        assertNull(PsbtUtils.stripGlobalXpubs(bytes))
    }

    @Test(timeout = 10_000)
    fun negativeValueLengthIsRejectedInsteadOfLoopingForever() {
        // A one-byte key of type 0x01, then a value length that reads as -11: exactly the bytes
        // back to the key length, so the same entry was read again and again
        val bytes = magic + ByteVector("0101fff5ffffffffffffff").toByteArray()

        assertNull(PsbtUtils.stripGlobalXpubs(bytes))
    }

    @Test
    fun malformedGlobalXpubIsStillStrippedAndNothingElseChanges() {
        val key = DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey
        val prevTx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
            listOf(TxOut(Satoshi(50_000), Script.pay2wpkh(key))),
            0
        )
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(prevTx, 0L), ByteVector.empty, 0xfffffffdL)),
            listOf(TxOut(Satoshi(49_000), Script.pay2wpkh(key))),
            0
        )
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], prevTx, null, emptyMap(), emptyMap(), null, null,
            emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val output = Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())
        val original = Psbt.write(Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), listOf(output))).toByteArray()

        // A PSBT_GLOBAL_XPUB entry whose key is 11 bytes long (it must be 79) at the start of the global map
        val badXpub = byteArrayOf(11, 0x01) + ByteArray(10) { 0x42 } + byteArrayOf(4) + ByteVector("deadbeef").toByteArray()
        val withBadXpub = original.copyOfRange(0, 5) + badXpub + original.copyOfRange(5, original.size)
        assertTrue("vaultovich must reject it, or this tests nothing", Psbt.read(withBadXpub) is Either.Left)

        assertArrayEquals(original, PsbtUtils.stripGlobalXpubs(withBadXpub))
    }
}
