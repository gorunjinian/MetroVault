package com.gorunjinian.metrovault.feature.wallet.details

import com.gorunjinian.metrovault.file.PsbtFixtures
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** What Sign Message's Save to File saves. */
class SignedMessageFileTest {

    @Test
    fun theSignedMessagePsbtIsSaved() {
        val signed = Base64.getEncoder().encodeToString(PsbtFixtures.message)
        val export = SignMessageViewModel.UiState(signedMessagePsbt = signed).fileToSave()!!
        assertArrayEquals(PsbtFixtures.message, export.bytes())
        assertTrue(export.suggestedName.endsWith("-signed.psbt"))
    }

    @Test
    fun withNothingSignedThereIsNothingToSave() {
        // The message and the address typed in are never a file
        assertNull(SignMessageViewModel.UiState(addressInput = "bc1q", messageInput = "Hello World").fileToSave())
    }
}
