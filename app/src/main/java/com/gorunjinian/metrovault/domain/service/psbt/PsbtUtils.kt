package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.vaultovich.*
import com.gorunjinian.vaultovich.utils.Either
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Shared utilities and data classes for PSBT operations.
 */
internal object PsbtUtils {
    private const val TAG = "PsbtUtils"

    /**
     * Reads a PSBT from the base64 the scanner and the signer write ([readPsbt]); null when it
     * isn't one.
     */
    fun parsePsbt(psbtBase64: String): Psbt? =
        runCatching { Base64.getDecoder().decode(psbtBase64) }.getOrNull()?.let(::readPsbt)

    /** [psbt] in the base64 [parsePsbt] reads. */
    fun toBase64(psbt: Psbt): String = Base64.getEncoder().encodeToString(Psbt.write(psbt).toByteArray())

    /**
     * Reads a PSBT the one way the whole app does: signing, the scanner and files. One whose
     * global xpubs fail vaultovich's strict check is read again without them, since signing never
     * uses them. Some coordinators write those xpubs with metadata that disagrees with their path,
     * such as a depth-3 key recorded at a 4-level path.
     */
    fun readPsbt(psbtBytes: ByteArray): Psbt? = when (val read = Psbt.read(psbtBytes)) {
        is Either.Right -> read.value
        is Either.Left -> {
            AppLog.w(TAG) { "PSBT rejected: ${read.value::class.simpleName}; retrying without global xpubs" }
            stripGlobalXpubs(psbtBytes)?.let { (Psbt.read(it) as? Either.Right)?.value }
        }
    }

    /** The output [input] spends, as the PSBT gives it; null without UTXO data. */
    fun spentOutput(input: Input): TxOut? = when (input) {
        is Input.WitnessInput -> input.txOut
        is Input.NonWitnessInput -> input.inputTx.txOut.getOrNull(input.outputIndex)
        is Input.PartiallySignedInputWithoutUtxo, is Input.FinalizedInputWithoutUtxo -> null
    }

    /** The script of the output [input] spends; null without UTXO data. */
    fun getInputScriptPubKey(input: Input): ByteVector? = spentOutput(input)?.publicKeyScript

    /** The amount [input] spends in satoshis; 0 without UTXO data. */
    fun getInputValue(input: Input?): Long = when (input) {
        is Input.WitnessInput -> input.amount.toLong()
        is Input.NonWitnessInput -> input.amount.toLong()
        else -> 0L
    }

    /**
     * Extracts an address string from a transaction output; see [describeScript].
     */
    fun extractAddressFromOutput(txOut: TxOut, chainHash: BlockHash): String =
        describeScript(txOut.publicKeyScript, chainHash)

    /**
     * What the review shows for an output [script]: its address when that address pays exactly
     * these bytes ([OutputScripts.addressOf]). Every witness program has one, except a version 0
     * program that is not 20 or 32 bytes long. A script that would pass for an address but has none
     * ([OutputScripts.isLookalike]), such as `OP_0 OP_PUSHDATA1 0x14 <20 bytes>` (not a witness
     * program: anyone can spend it), is shown as a non-standard script with its bytes, never as the
     * address it resembles. A script with no address at all is "Unknown".
     */
    fun describeScript(script: ByteVector, chainHash: BlockHash): String =
        OutputScripts.addressOf(script, chainHash)
            ?: if (OutputScripts.isLookalike(script)) "Non-standard script: ${script.toHex()}" else "Unknown"

    /**
     * Strips global xpub entries (keytype 0x01) from PSBT bytes.
     * This is a workaround for PSBTs with malformed xpub metadata that fail strict validation.
     * The global xpubs are not required for signing - we use derivation paths from inputs instead.
     */
    fun stripGlobalXpubs(psbtBytes: ByteArray): ByteArray? {
        return try {
            // PSBT structure: magic (5) + global section + inputs + outputs
            if (psbtBytes.size < 5) return null

            // Verify magic header: "psbt\xff"
            if (psbtBytes[0] != 0x70.toByte() ||
                psbtBytes[1] != 0x73.toByte() ||
                psbtBytes[2] != 0x62.toByte() ||
                psbtBytes[3] != 0x74.toByte() ||
                psbtBytes[4] != 0xff.toByte()) {
                return null
            }

            val output = ByteArrayOutputStream()
            // Write magic header
            output.write(psbtBytes, 0, 5)

            var pos = 5

            // Parse global section, excluding xpub entries (keytype 0x01)
            while (pos < psbtBytes.size) {
                // Read key length
                val (keyLen, keyLenBytes) = readVarint(psbtBytes, pos)
                if (keyLen == 0L) {
                    // End of global section - write separator
                    output.write(0x00)
                    pos += keyLenBytes
                    break
                }

                pos += keyLenBytes
                // A 0xFF compact size can read as a negative Long, which would move pos backwards
                // and loop forever. Compare with the bytes left so a huge length cannot overflow.
                if (keyLen < 0 || keyLen > psbtBytes.size - pos) return null

                val keyStart = pos
                val keyFirstByte = psbtBytes[pos]
                pos += keyLen.toInt()

                // Read value length
                val (valueLen, valueLenBytes) = readVarint(psbtBytes, pos)
                pos += valueLenBytes
                if (valueLen < 0 || valueLen > psbtBytes.size - pos) return null

                val valueStart = pos
                pos += valueLen.toInt()

                // Skip xpub entries (keytype 0x01), keep everything else
                if (keyFirstByte != 0x01.toByte()) {
                    writeVarint(keyLen, output)
                    output.write(psbtBytes, keyStart, keyLen.toInt())
                    writeVarint(valueLen, output)
                    output.write(psbtBytes, valueStart, valueLen.toInt())
                } else {
                    AppLog.d(TAG) { "Stripping global xpub entry" }
                }
            }

            // Copy the rest of the PSBT (inputs and outputs) unchanged
            if (pos < psbtBytes.size) {
                output.write(psbtBytes, pos, psbtBytes.size - pos)
            }

            output.toByteArray()
        } catch (e: Exception) {
            AppLog.e(TAG) { "Error stripping global xpubs: ${e.message}" }
            null
        }
    }

    /**
     * Reads a varint from byte array at given position.
     * @return Pair of (value, bytesRead)
     */
    fun readVarint(bytes: ByteArray, pos: Int): Pair<Long, Int> {
        if (pos >= bytes.size) return Pair(0, 0)
        val first = bytes[pos].toInt() and 0xFF
        return when {
            first < 0xFD -> Pair(first.toLong(), 1)
            first == 0xFD -> {
                if (pos + 2 >= bytes.size) return Pair(0, 0)
                val v = ((bytes[pos + 1].toInt() and 0xFF) or
                        ((bytes[pos + 2].toInt() and 0xFF) shl 8)).toLong()
                Pair(v, 3)
            }
            first == 0xFE -> {
                if (pos + 4 >= bytes.size) return Pair(0, 0)
                val v = ((bytes[pos + 1].toInt() and 0xFF) or
                        ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                        ((bytes[pos + 3].toInt() and 0xFF) shl 16) or
                        ((bytes[pos + 4].toInt() and 0xFF) shl 24)).toLong() and 0xFFFFFFFFL
                Pair(v, 5)
            }
            else -> {
                if (pos + 8 >= bytes.size) return Pair(0, 0)
                var v = 0L
                for (i in 0..7) {
                    v = v or ((bytes[pos + 1 + i].toLong() and 0xFF) shl (i * 8))
                }
                Pair(v, 9)
            }
        }
    }

    /**
     * Writes a varint to output stream.
     */
    fun writeVarint(value: Long, output: ByteArrayOutputStream) {
        when {
            value < 0xFD -> output.write(value.toInt())
            value <= 0xFFFF -> {
                output.write(0xFD)
                output.write((value and 0xFF).toInt())
                output.write(((value shr 8) and 0xFF).toInt())
            }
            value <= 0xFFFFFFFFL -> {
                output.write(0xFE)
                output.write((value and 0xFF).toInt())
                output.write(((value shr 8) and 0xFF).toInt())
                output.write(((value shr 16) and 0xFF).toInt())
                output.write(((value shr 24) and 0xFF).toInt())
            }
            else -> {
                output.write(0xFF)
                for (i in 0..7) {
                    output.write(((value shr (i * 8)) and 0xFF).toInt())
                }
            }
        }
    }
}

/** True for the three finalized [Input] subtypes: nothing further can or should be signed. */
internal val Input.isFinalized: Boolean
    get() = this is Input.FinalizedInputWithoutUtxo ||
        this is Input.WitnessInput.FinalizedWitnessInput ||
        this is Input.NonWitnessInput.FinalizedNonWitnessInput

/**
 * This input as the script it spends makes it. vaultovich reads one that carries only its previous
 * transaction as a non-witness input, whatever it spends, but signs and finalizes it as a segwit one
 * when it spends a witness program, natively or behind the redeem script the output hashes. Such an
 * input is returned as the witness input it is signed as; any other as it is.
 */
internal val Input.asSpent: Input
    get() {
        if (this !is Input.NonWitnessInput.PartiallySignedNonWitnessInput) return this
        val spent = PsbtUtils.spentOutput(this) ?: return this
        val isSegwit = OutputScripts.witnessProgram(spent.publicKeyScript) != null || redeemScript?.let {
            OutputScripts.witnessProgram(Script.write(it).byteVector()) != null &&
                Script.write(Script.pay2sh(it)).byteVector() == spent.publicKeyScript
        } == true
        if (!isSegwit) return this
        return Input.WitnessInput.PartiallySignedWitnessInput(
            spent, inputTx, sighashType, partialSigs, derivationPaths, redeemScript, witnessScript,
            ripemd160, sha256, hash160, hash256, taprootKeySignature, taprootDerivationPaths, taprootInternalKey, unknown
        )
    }

/**
 * Internal data class for input signature analysis results.
 */
internal data class InputSignatureInfo(
    val isMultisig: Boolean,
    val requiredSignatures: Int,
    val totalSigners: Int,
    val currentSignatures: Int
)
