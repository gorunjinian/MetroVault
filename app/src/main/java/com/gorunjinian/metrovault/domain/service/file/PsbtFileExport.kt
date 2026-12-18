package com.gorunjinian.metrovault.domain.service.file

import com.gorunjinian.metrovault.core.util.hexToByteArray
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import java.util.Base64

/**
 * Something that may be saved to a file: a PSBT or a finalized transaction. Only the two functions
 * below make one, and each refuses whatever doesn't parse as what it names, so a seed, a key or any
 * other text can't end up in a file by mistake. Both parse, so call them off the main thread.
 *
 * @property suggestedName What the picker offers as the file's name: the first characters of the
 *   transaction ID, and never the wallet's name. The ID is the one of the transaction as it
 *   stands, which for a signed PSBT spending legacy or nested segwit coins isn't yet its final one.
 */
class PsbtFileExport private constructor(val suggestedName: String, private val content: ByteArray) {

    internal fun bytes(): ByteArray = content.copyOf()

    companion object {
        /**
         * A PSBT this app signed, saved as BIP-174 binary. Null if [base64] isn't a PSBT. Whether it
         * is signed isn't checked: the caller passes what signing returned.
         */
        fun signedPsbt(base64: String): PsbtFileExport? {
            val bytes = runCatching { Base64.getDecoder().decode(base64) }.getOrNull() ?: return null
            val psbt = PsbtUtils.readPsbt(bytes) ?: return null
            return PsbtFileExport("${shortId(psbt.global.tx.txid)}-signed.psbt", bytes)
        }

        /** A finalized transaction, saved as hex text, as Sparrow does. Null if [hex] isn't exactly one. */
        fun finalizedTransaction(hex: String): PsbtFileExport? {
            val bytes = runCatching { hex.hexToByteArray() }.getOrNull() ?: return null
            val tx = runCatching {
                Transaction.read(bytes).takeIf { Transaction.write(it).contentEquals(bytes) }
            }.getOrNull() ?: return null
            // Written from the parsed bytes: the text given could spell them in odd ways
            return PsbtFileExport("${shortId(tx.txid)}-final.txn", bytes.toHexString().encodeToByteArray())
        }

        private fun shortId(txid: TxId): String = txid.toString().take(SHORT_ID_LENGTH)

        private const val SHORT_ID_LENGTH = 8
    }
}
