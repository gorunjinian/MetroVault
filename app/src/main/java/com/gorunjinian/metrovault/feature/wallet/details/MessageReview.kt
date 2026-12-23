package com.gorunjinian.metrovault.feature.wallet.details

import com.gorunjinian.metrovault.core.ui.util.MarkedText
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletMessageSigner
import com.gorunjinian.metrovault.feature.scan.textSummary

/**
 * What Sign Message shows of a message beside, or for a scanned request in place of, the field that
 * holds it, so that nothing is signed that the user couldn't have read.
 *
 * @property text The whole message with its hidden parts marked, or null when the field shows it all
 */
internal class MessageReview private constructor(val text: MarkedText?) {

    val hasHiddenParts: Boolean get() = text?.hasMarks == true

    companion object {
        /** The most lines the message field grows to. Much taller, and Compose can't lay the field out. */
        const val FIELD_LINES = 100

        /** Characters that fit a line of the field even with the largest font on a narrow screen. */
        private const val SHORTEST_LINE = 20

        /** @param isRequest A scanned request, whose message is always shown whole and never in the field */
        fun of(message: String, isRequest: Boolean): MessageReview {
            // Too long to be signed at all; a request with one is never shown
            if (message.length > WalletMessageSigner.MAX_MESSAGE_LENGTH) return MessageReview(null)
            // Blank space at the end is there after every word being typed, so by itself it is left
            // to the note under the field ([fieldNote])
            val isAllInField = message.count { it == '\n' } + message.length / SHORTEST_LINE < FIELD_LINES &&
                !MarkedText.of(message.trimEnd(' ', '\n')).hasMarks
            return MessageReview(if (isRequest || !isAllInField) MarkedText.of(message) else null)
        }

        /** The note under the message field: its length, and the blank space at its end, which doesn't show. */
        fun fieldNote(message: String): String = when {
            message.isEmpty() -> ""
            message.last() == ' ' || message.last() == '\n' -> "${textSummary(message)}, ending in blank space"
            else -> textSummary(message)
        }
    }
}
