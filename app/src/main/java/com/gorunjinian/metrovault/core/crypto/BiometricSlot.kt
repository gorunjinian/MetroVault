package com.gorunjinian.metrovault.core.crypto

import android.annotation.SuppressLint
import android.content.SharedPreferences
import androidx.core.content.edit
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
 * Carrying the target inside the ciphertext binds it to the secret. The target
 * the settings name is written separately, so an enrollment cut short between
 * the two writes can leave them disagreeing; the unlock screen then refuses
 * instead of wiping, or opening a vault the user didn't choose.
 */
internal object BiometricSlotPayload {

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

/**
 * Where the biometric ciphertext lives in its plain SharedPreferences file
 * ([BiometricPasswordManager.PREFS_NAME]), and how the slot left by older
 * releases moves there.
 *
 * Older releases kept one slot per target, named after it (`encrypted_pass_decoy`,
 * `iv_duress`, Keystore alias `biometric_key_duress`), which anyone reading
 * the file could see. Only one target is ever active, so there is now a single
 * slot under neutral names, sealed with one shared Keystore key, and the target
 * travels inside the ciphertext ([BiometricSlotPayload]).
 *
 * A slot carried over from an older release can't be re-encrypted without a
 * fingerprint: the Keystore key requires one for every use, encrypting
 * included. [migrateLegacy] therefore moves its ciphertext to the neutral
 * names unchanged and marks it [VERSION_LEGACY]: it still opens with the old
 * per-target key and still holds the bare secret. The next time the user sets
 * up fingerprint unlock, or changes the password it stores, it is replaced by a
 * [VERSION_CURRENT] slot and the old key is deleted.
 */
internal object BiometricSlotStore {

    const val KEY_CIPHERTEXT = "encrypted_pass"
    const val KEY_IV = "iv"
    const val KEY_VERSION = "slot_version"

    /** The bare secret, sealed with the per-target key of the target in the settings. */
    const val VERSION_LEGACY = 1

    /** A [BiometricSlotPayload], sealed with [SHARED_KEY_ALIAS]. */
    const val VERSION_CURRENT = 2

    /** Keystore alias of the key that seals every [VERSION_CURRENT] slot. */
    const val SHARED_KEY_ALIAS = "biometric_key"

    /** The names an older release gave one target's slot. */
    class LegacyNames(val keyAlias: String, val passwordKey: String, val ivKey: String)

    val LEGACY_NAMES: Map<String, LegacyNames> = mapOf(
        TARGET_MAIN to LegacyNames("biometric_key_main", "encrypted_pass_main", "iv_main"),
        TARGET_DECOY to LegacyNames("biometric_key_decoy", "encrypted_pass_decoy", "iv_decoy"),
        TARGET_DURESS to LegacyNames("biometric_key_duress", "encrypted_pass_duress", "iv_duress")
    )

    private val legacyPrefKeys: List<String> =
        LEGACY_NAMES.values.flatMap { listOf(it.passwordKey, it.ivKey) }

    private val neutralPrefKeys: List<String> = listOf(KEY_CIPHERTEXT, KEY_IV, KEY_VERSION)

    /** A stored slot, both values still Base64 as they are on disk. */
    sealed class Slot(val ciphertext: String, val iv: String) {
        abstract val keyAlias: String

        class Current(ciphertext: String, iv: String) : Slot(ciphertext, iv) {
            override val keyAlias get() = SHARED_KEY_ALIAS
        }

        /** An older release's slot, set up for [target]. */
        class Legacy(ciphertext: String, iv: String, val target: String) : Slot(ciphertext, iv) {
            override val keyAlias get() = LEGACY_NAMES.getValue(target).keyAlias
        }
    }

    /**
     * The slot the fingerprint opens while the settings name [target], or null
     * when there is none. A target without a slot (`none`, or unknown) never
     * has one, whatever is stored.
     *
     * Once [migrateLegacy] has run, old names never coexist with the neutral
     * ones, because it removes them in the same commit that writes the neutral
     * entries. If they are still found, they were written later, by an older
     * release after a downgrade or before a migration that didn't reach the
     * disk. So they win.
     */
    fun read(prefs: SharedPreferences, target: String): Slot? {
        val names = LEGACY_NAMES[target] ?: return null
        val legacyCiphertext = prefs.getString(names.passwordKey, null)
        val legacyIv = prefs.getString(names.ivKey, null)
        if (legacyCiphertext != null && legacyIv != null) {
            return Slot.Legacy(legacyCiphertext, legacyIv, target)
        }

        val ciphertext = prefs.getString(KEY_CIPHERTEXT, null) ?: return null
        val iv = prefs.getString(KEY_IV, null) ?: return null
        return when (prefs.getInt(KEY_VERSION, 0)) {
            VERSION_CURRENT -> Slot.Current(ciphertext, iv)
            VERSION_LEGACY -> Slot.Legacy(ciphertext, iv, target)
            else -> null
        }
    }

    /**
     * Moves an older release's slot to the neutral names, in one commit that
     * also removes every old name. [currentTarget] is the target in the
     * settings, the one the unlock screen would open. Only its slot is kept,
     * since the screen never reads another one. Writes nothing when there are
     * no old names, so a fresh install stays empty.
     *
     * @return true if it wrote
     */
    fun migrateLegacy(prefs: SharedPreferences, currentTarget: String): Boolean {
        val present = legacyPrefKeys.filter { prefs.contains(it) }
        if (present.isEmpty()) return false

        val kept = LEGACY_NAMES[currentTarget]?.let { names ->
            val ciphertext = prefs.getString(names.passwordKey, null)
            val iv = prefs.getString(names.ivKey, null)
            if (ciphertext != null && iv != null) ciphertext to iv else null
        }
        prefs.edit(commit = true) {
            kept?.let { (ciphertext, iv) ->
                putString(KEY_CIPHERTEXT, ciphertext)
                putString(KEY_IV, iv)
                putInt(KEY_VERSION, VERSION_LEGACY)
            }
            present.forEach { remove(it) }
        }
        return true
    }

    /**
     * Stores a [VERSION_CURRENT] slot, replacing whatever was there, in one
     * commit, and returns whether that commit reached the disk.
     */
    @SuppressLint("UseKtx")
    fun write(prefs: SharedPreferences, ciphertext: String, iv: String): Boolean {
        // Not the KTX edit {}, which drops commit()'s result: the caller deletes
        // an older release's keys only once the new slot is on disk
        val editor = prefs.edit()
            .putString(KEY_CIPHERTEXT, ciphertext)
            .putString(KEY_IV, iv)
            .putInt(KEY_VERSION, VERSION_CURRENT)
        legacyPrefKeys.forEach { editor.remove(it) }
        return editor.commit()
    }

    /** Removes the slot under every name, old ones included. */
    fun clear(prefs: SharedPreferences) {
        prefs.edit {
            (neutralPrefKeys + legacyPrefKeys).forEach { remove(it) }
        }
    }

    /**
     * Removes the slot if [SHARED_KEY_ALIAS] sealed it. Used when that key has
     * been invalidated: its ciphertext can never be opened again, while a
     * [VERSION_LEGACY] slot belongs to a different key.
     */
    fun removeIfCurrent(prefs: SharedPreferences) {
        if (prefs.getInt(KEY_VERSION, 0) != VERSION_CURRENT) return
        prefs.edit {
            neutralPrefKeys.forEach { remove(it) }
        }
    }
}
