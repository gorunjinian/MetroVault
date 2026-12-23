package com.gorunjinian.metrovault.feature.wallet.details

import com.gorunjinian.metrovault.domain.service.bitcoin.SignMessageRequest
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletMessageSigner
import com.gorunjinian.metrovault.feature.wallet.details.SignMessageViewModel.UiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When Sign Message shows a message whole beside its field, and how long a message it signs (#110). */
class MessageReviewTest {

    private fun field(message: String) = MessageReview.of(message, isRequest = false)

    @Test
    fun aRequestsMessageIsAlwaysShownWhole() {
        val plain = MessageReview.of("Hello", isRequest = true)
        assertNotNull(plain.text)
        assertFalse(plain.hasHiddenParts)
        assertTrue(MessageReview.of("Hello ", isRequest = true).hasHiddenParts)
    }

    @Test
    fun anOrdinaryMessageIsReadInItsField() {
        assertNull(field("").text)
        assertNull(field("Hello, this is my address.\nSigned today.").text)
    }

    @Test
    fun typingASpaceOrALineBreakBringsUpNoWarning() {
        for (typed in listOf("Hello ", "Hello\n", "Hello,\n\n", " ")) assertNull(typed, field(typed).text)
        assertEquals("6 characters, ending in blank space", MessageReview.fieldNote("Hello "))
        assertEquals("6 characters, ending in blank space", MessageReview.fieldNote("Hello\n"))
        assertEquals("5 characters", MessageReview.fieldNote("Hello"))
        assertEquals("", MessageReview.fieldNote(""))
    }

    @Test
    fun aHiddenPartIsShownHoweverTheMessageGotIntoTheField() {
        val review = field("pay \u202Ebob ")
        assertTrue(review.hasHiddenParts)
        // Once shown, all of it is marked, the end too
        assertEquals("pay [U+202E]bob[space]", review.text!!.parts.joinToString("") { it.text })
        assertTrue(field("Log in" + "\n".repeat(12) + "I transfer these coins to X").hasHiddenParts)
    }

    @Test
    fun aMessageTheFieldMayNotFitIsShownWhole() {
        assertNull(field("a\n".repeat(90) + "b").text)
        assertNotNull(field("a\n".repeat(100) + "b").text)
        assertNotNull(field("word ".repeat(400) + "end").text)
        assertFalse(field("a\n".repeat(100) + "b").hasHiddenParts)
    }

    @Test
    fun aMessageTooLongToReadIsNotSigned() {
        val longest = "a".repeat(WalletMessageSigner.MAX_MESSAGE_LENGTH)
        assertNull(WalletMessageSigner.refusal(longest))
        assertTrue(WalletMessageSigner.refusal(longest + "a").orEmpty().contains("too long to review"))
        assertNull("laid out nowhere but in its bounded field", field(longest + "a").text)
    }

    @Test
    fun aFormHoldingARequestIsForReading() {
        assertFalse(UiState(addressInput = "bc1q", messageInput = "x").holdsRequest)
        assertTrue(UiState(pendingSignRequest = SignMessageRequest.parse("signmessage m/84h/0h/0h/0/0 ascii:x")).holdsRequest)
    }
}
