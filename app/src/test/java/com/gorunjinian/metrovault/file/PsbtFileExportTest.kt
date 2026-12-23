package com.gorunjinian.metrovault.file

import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.vaultovich.Transaction
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Only a PSBT or a finalized transaction can become a file, under a name that says nothing else. */
class PsbtFileExportTest {

    private val base64 = Base64.getEncoder().encodeToString(PsbtFixtures.spend)
    private val hex = Transaction.write(PsbtFixtures.transaction).toHexString()
    private val id = PsbtFixtures.transaction.txid.toString().take(8)

    @Test
    fun aPsbtIsSavedInBinary() {
        val export = PsbtFileExport.signedPsbt(base64)!!
        assertEquals("$id-signed.psbt", export.suggestedName)
        assertArrayEquals(PsbtFixtures.spend, export.bytes())
    }

    @Test
    fun aMessagePsbtCanBeSavedToo() {
        assertArrayEquals(
            PsbtFixtures.message, PsbtFileExport.signedPsbt(Base64.getEncoder().encodeToString(PsbtFixtures.message))!!.bytes()
        )
    }

    @Test
    fun aFinalizedTransactionIsSavedAsHexText() {
        for (text in listOf(hex, hex.uppercase(), "+2" + hex.drop(2))) {
            val export = PsbtFileExport.finalizedTransaction(text)!!
            assertEquals("$id-final.txn", export.suggestedName)
            assertEquals(hex, export.bytes().decodeToString())
        }
    }

    @Test
    fun namesAreSafeInAnyFileSystem() {
        for (export in listOf(PsbtFileExport.signedPsbt(base64)!!, PsbtFileExport.finalizedTransaction(hex)!!)) {
            assertTrue(export.suggestedName, Regex("[0-9a-f]{8}-(signed\\.psbt|final\\.txn)").matches(export.suggestedName))
        }
    }

    @Test
    fun nothingElseCanBeExported() {
        val secrets = listOf(
            "", PsbtFixtures.WORDS, "5HueCGU8rMjxEXxiPuD5BDku4MkFqeZyd4dZ1jvhTVqvbTLvyTJ", "00".repeat(16), "00".repeat(32),
            Base64.getEncoder().encodeToString(PsbtFixtures.WORDS.encodeToByteArray()), base64.take(40), hex.dropLast(2), hex + "00"
        )
        for (text in secrets) {
            assertNull(text.take(30), PsbtFileExport.signedPsbt(text))
            assertNull(text.take(30), PsbtFileExport.finalizedTransaction(text))
        }
        // Each takes only its own kind
        assertNull(PsbtFileExport.signedPsbt(hex))
        assertNull(PsbtFileExport.finalizedTransaction(base64))
        assertNull(PsbtFileExport.finalizedTransaction(PsbtFixtures.spend.toHexString()))
    }

    @Test
    fun changingTheBytesHandedOutChangesNothing() {
        val export = PsbtFileExport.signedPsbt(base64)!!
        export.bytes().fill(0)
        assertArrayEquals(PsbtFixtures.spend, export.bytes())
    }
}
