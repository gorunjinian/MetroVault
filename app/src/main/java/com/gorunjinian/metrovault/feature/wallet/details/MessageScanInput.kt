package com.gorunjinian.metrovault.feature.wallet.details

import com.gorunjinian.metrovault.domain.service.bitcoin.SignMessageRequest
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.domain.service.scan.SignatureEncoding
import com.gorunjinian.metrovault.feature.scan.addressText
import com.gorunjinian.metrovault.feature.scan.mismatchMessage

/** The field a scan on the Sign/Verify Message screen was started for. */
enum class MessageScanTarget { ADDRESS, MESSAGE }

/**
 * What a scan contributes to the Sign/Verify Message form.
 *
 * A signing request or an armored signed message is recognized whichever field the scan was
 * started for, since it fills the form itself. Anything else goes to that field: the address, or
 * the message exactly as encoded (the signature commits to every character). A seed, seed words
 * that aren't one, or a private key is never put in either.
 */
internal sealed interface MessageScanInput {
    /** A PSBT to stage as a message-signing request; a spending PSBT is turned away when staged. */
    data class MessagePsbt(val base64: String) : MessageScanInput

    data class Request(val request: SignMessageRequest) : MessageScanInput

    data class Address(val address: String) : MessageScanInput

    data class Message(val message: String) : MessageScanInput

    /**
     * A signature to verify, with the address and message it was scanned with, if any.
     *
     * @property encoding Null when the signature isn't in a known form
     */
    data class Signature(
        val signature: String,
        val encoding: SignatureEncoding?,
        val address: String = "",
        val message: String = ""
    ) : MessageScanInput

    data class Unusable(val reason: String) : MessageScanInput

    companion object {
        fun from(scan: CompletedScan, target: MessageScanTarget): MessageScanInput =
            whicheverField(scan.payload) ?: when (target) {
                MessageScanTarget.ADDRESS -> scan.payload.addressText?.let { Address(it) }
                    ?: Unusable(scan.payload.mismatchMessage("an address"))
                MessageScanTarget.MESSAGE -> message(scan)
            }

        /**
         * A scan another screen handed over. It was started for no field, so it counts only if it
         * says itself what part of the form it is: plain text could be either field's.
         */
        fun fromHandoff(payload: ScannedPayload): MessageScanInput = whicheverField(payload) ?: when (payload) {
            // A bare signature counts only here: a scan for the message field may be a message that looks like one
            is ScannedPayload.Signature -> Signature(payload.signature, payload.encoding)
            else -> Unusable(payload.mismatchMessage("a message to sign or verify"))
        }

        /** What [payload] is whichever field the scan was for, or null when it depends on the field. */
        private fun whicheverField(payload: ScannedPayload): MessageScanInput? = when (payload) {
            is ScannedPayload.MessagePsbt -> MessagePsbt(payload.base64)
            is ScannedPayload.Psbt -> MessagePsbt(payload.base64)
            is ScannedPayload.SignRequest -> Request(payload.request)
            is ScannedPayload.SignedMessage -> Signature(
                signature = payload.signature,
                encoding = ScanPayloadClassifier.signatureEncoding(payload.signature),
                address = payload.address,
                message = payload.message
            )
            is ScannedPayload.Seed -> Unusable("This QR code holds a wallet seed. Don't use it as an address or a message.")
            // Its own reason speaks of seeds as if one were wanted
            is ScannedPayload.Invalid if payload.kind == InvalidKind.SEED ->
                Unusable("This QR code holds what look like seed words. Don't use them as an address or a message.")
            else -> null
        }

        private fun message(scan: CompletedScan): MessageScanInput {
            val payload = scan.payload
            // A failed request or signed message, a damaged seed or a private key is still one; never sign its text.
            if (payload is ScannedPayload.Invalid && payload.kind in NEVER_A_MESSAGE) return Unusable(payload.reason)
            val text = scan.text ?: (payload as? ScannedPayload.Text)?.text
            return text?.let { Message(it) } ?: Unusable(payload.mismatchMessage("a message"))
        }

        private val NEVER_A_MESSAGE = setOf(
            InvalidKind.PSBT,
            InvalidKind.SIGN_REQUEST,
            InvalidKind.SIGNED_MESSAGE,
            InvalidKind.SEED,
            InvalidKind.EXTENDED_KEY,
            InvalidKind.PRIVATE_KEY,
            InvalidKind.UNREADABLE
        )
    }
}
