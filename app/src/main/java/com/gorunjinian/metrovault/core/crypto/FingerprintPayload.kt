package com.gorunjinian.metrovault.core.crypto

import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DECOY
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DURESS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN

/**
 * The plaintext sealed under the biometric key: the target the slot was set up
 * for, then the secret (a vault password, or the duress token).
 *
 * Layout: version (1 byte), target code (1 byte), secret length (2 bytes,
 * big-endian), the secret as UTF-8, then zero padding up to a size bucket.
 * The padding gives every ordinary password and the fixed-length duress token
 * the same ciphertext length on disk, so the length no longer tells them apart.
 *
 * Carrying the target inside the ciphertext binds it to the secret and keeps it
 * out of the settings: only the fingerprint itself shows what it opens.
 */
internal object FingerprintPayload {

    private const val VERSION: Byte = 2
    private const val HEADER = 4
    private const val MAX_SECRET = 0xFFFF

    /** Every payload is at least this long: a secret of up to 124 bytes pads to it. */
    const val MIN_SIZE = 128

    /** Longer payloads grow in steps of this size. */
    const val STEP = 64

    private val codes = mapOf(TARGET_MAIN to 1, TARGET_DECOY to 2, TARGET_DURESS to 3)

    /** A decoded payload. The caller wipes [secret]. */
    class Opened(val target: String, val secret: ByteArray)

    /** The padded payload, or null for a target without a slot or an oversized secret. */
    fun encode(target: String, secret: ByteArray): ByteArray? {
        val code = codes[target] ?: return null
        if (secret.size > MAX_SECRET) return null
        val payload = ByteArray(sizeFor(secret.size))
        payload[0] = VERSION
        payload[1] = code.toByte()
        payload[2] = (secret.size ushr 8).toByte()
        payload[3] = secret.size.toByte()
        secret.copyInto(payload, HEADER)
        return payload
    }

    /** The target and secret, or null when [payload] is not one [encode] produced. */
    fun decode(payload: ByteArray): Opened? {
        if (payload.size < HEADER || payload[0] != VERSION) return null
        val code = payload[1].toInt()
        val target = codes.entries.firstOrNull { it.value == code }?.key ?: return null
        val length = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        if (HEADER + length > payload.size) return null
        return Opened(target, payload.copyOfRange(HEADER, HEADER + length))
    }

    /** Size of the payload carrying a secret of [secretSize] bytes. */
    fun sizeFor(secretSize: Int): Int {
        val used = HEADER + secretSize
        val stepped = (used + STEP - 1) / STEP * STEP
        return maxOf(MIN_SIZE, stepped)
    }
}
