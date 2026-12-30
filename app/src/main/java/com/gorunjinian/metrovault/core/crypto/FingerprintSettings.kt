package com.gorunjinian.metrovault.core.crypto

import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DECOY
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DURESS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN
import java.security.SecureRandom
import java.util.Base64

/** A [FingerprintPayload] encrypted by the fingerprint's Keystore key, in Base64 as it is stored. */
internal class SealedSecret(val ciphertext: String, val iv: String)

/**
 * The stored fingerprint slot.
 *
 * @property isCurrent whether it holds a [FingerprintPayload], sealed by the shared key. A slot
 *   set up by 4.0.0 or older holds the bare secret, sealed by a key named after its target.
 * @property tag tells a session whether the slot opens its own vault, see
 *   [FingerprintSettings.tagOf]; null in a slot of an older release
 * @property plainTarget what the slot opens, which releases up to 4.1.0 stored in the clear;
 *   null once that is gone
 */
internal class FingerprintSlot(
    val ciphertext: String,
    val iv: String,
    val isCurrent: Boolean,
    val tag: String?,
    val plainTarget: String?
) {
    /** The Keystore key that opens it, or null when that can't be told any more. */
    val keyAlias: String?
        get() = if (isCurrent) {
            FingerprintSettings.SHARED_KEY_ALIAS
        } else {
            FingerprintSettings.LEGACY_NAMES[plainTarget]?.keyAlias
        }
}

/**
 * How the fingerprint setup is stored among the settings. The settings can be read without a
 * password, so they say that there is a fingerprint setup, which the unlock screen shows anyway,
 * but not what it opens. SecureStorage changes all of it in one write.
 *
 * Releases up to 4.1.0 kept the slot in a file of its own ([takeOver]), and what it opens in the
 * settings, written after the slot. A setup cut short in between left the two disagreeing, so the
 * target in the clear only goes once it can be trusted ([hideTarget]): at an unlock with that
 * fingerprint, or for a duress slot at any unlock of the main vault. A slot from 4.0.0 or older
 * keeps it until the fingerprint is set up again, since its Keystore key is named after it.
 */
internal object FingerprintSettings {

    const val KEY_ENABLED = "biometrics_enabled"

    /** Whether the fingerprint prompt opens by itself. */
    const val KEY_AUTO_PROMPT = "biometric_auto_prompt"

    const val KEY_CIPHERTEXT = "fingerprint_slot"
    const val KEY_IV = "fingerprint_slot_iv"
    const val KEY_VERSION = "fingerprint_slot_version"
    const val KEY_TAG = "fingerprint_slot_tag"

    private const val VERSION_LEGACY = 1
    private const val VERSION_CURRENT = 2

    /** The target in the clear: a code in 4.1.0, a name before that. */
    const val KEY_PLAIN_TARGET_CODE = "biometric_target_code"
    const val KEY_PLAIN_TARGET_NAME = "biometric_target"
    private val targetCodes = mapOf(1 to TARGET_MAIN, 2 to TARGET_DECOY, 3 to TARGET_DURESS)

    /** Keystore alias of the key that seals every current slot. */
    const val SHARED_KEY_ALIAS = "biometric_key"

    /** The names 4.0.0 and older gave one target's slot. */
    class LegacyNames(val keyAlias: String, val passwordKey: String, val ivKey: String)

    val LEGACY_NAMES: Map<String, LegacyNames> = mapOf(
        TARGET_MAIN to LegacyNames("biometric_key_main", "encrypted_pass_main", "iv_main"),
        TARGET_DECOY to LegacyNames("biometric_key_decoy", "encrypted_pass_decoy", "iv_decoy"),
        TARGET_DURESS to LegacyNames("biometric_key_duress", "encrypted_pass_duress", "iv_duress")
    )

    /** The slot stored in [settings], or null when there is none that can be read. */
    fun read(settings: Map<String, *>): FingerprintSlot? {
        val ciphertext = settings[KEY_CIPHERTEXT] as? String ?: return null
        val iv = settings[KEY_IV] as? String ?: return null
        val version = settings[KEY_VERSION]
        if (version != VERSION_CURRENT && version != VERSION_LEGACY) return null
        return FingerprintSlot(
            ciphertext, iv,
            isCurrent = version == VERSION_CURRENT,
            tag = settings[KEY_TAG] as? String,
            plainTarget = plainTarget(settings)
        )
    }

    /** The target an older release stored in the clear, or null. A name was written after any code. */
    private fun plainTarget(settings: Map<String, *>): String? {
        val name = settings[KEY_PLAIN_TARGET_NAME] as? String
        return if (name != null) name.takeIf { it in LEGACY_NAMES } else targetCodes[settings[KEY_PLAIN_TARGET_CODE]]
    }

    /** Whether the prompt may open by itself. Never for a duress slot, see [hideTarget]. */
    fun mayPromptByItself(settings: Map<String, *>): Boolean {
        val slot = read(settings) ?: return false
        return settings[KEY_AUTO_PROMPT] == true && slot.plainTarget != TARGET_DURESS
    }

    /** Stores [sealed], set up for [target], in place of whatever was there, and turns it on. */
    fun write(settings: MutableMap<String, Any>, sealed: SealedSecret, target: String, tag: String) {
        settings[KEY_CIPHERTEXT] = sealed.ciphertext
        settings[KEY_IV] = sealed.iv
        settings[KEY_VERSION] = VERSION_CURRENT
        settings[KEY_ENABLED] = true
        hideTarget(settings, target, tag)
    }

    /**
     * Puts [tag] in the place of the target in the clear. With the target gone, nothing tells the
     * unlock screen any more that a slot is the duress one, so for that the prompt stops opening
     * by itself in the same write: a finger resting on the sensor would wipe everything. The
     * setting is there after every setup, so that it being off says nothing.
     */
    fun hideTarget(settings: MutableMap<String, Any>, target: String, tag: String) {
        settings[KEY_TAG] = tag
        dropPlainTarget(settings)
        settings[KEY_AUTO_PROMPT] = target != TARGET_DURESS && settings[KEY_AUTO_PROMPT] == true
    }

    fun dropPlainTarget(settings: MutableMap<String, Any>) {
        settings.remove(KEY_PLAIN_TARGET_CODE)
        settings.remove(KEY_PLAIN_TARGET_NAME)
    }

    /** Removes the fingerprint setup and turns it off. */
    fun remove(settings: MutableMap<String, Any>) {
        listOf(KEY_CIPHERTEXT, KEY_IV, KEY_VERSION, KEY_TAG).forEach { settings.remove(it) }
        dropPlainTarget(settings)
        settings[KEY_ENABLED] = false
    }

    /**
     * What tells a session that a slot is its own: made from the vault's key and the slot, so to
     * everyone without that vault's password it looks like the random one another slot has.
     * A duress slot has one made from its secret while a duress password is set.
     */
    fun tagOf(key: ByteArray, ciphertext: String): String =
        encode(KeyDerivation.hkdfSha256(key, TAG_CONTEXT + ciphertext.toByteArray()))

    /** A tag that matches nothing. */
    fun randomTag(): String = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })

    private fun encode(tag: ByteArray): String = Base64.getEncoder().encodeToString(tag)

    private val TAG_CONTEXT = "fingerprint-slot:".toByteArray()

    /**
     * Moves the slot from [oldFile], the file of releases up to 4.1.0, into [settings]. Its
     * ciphertext stays as it is: sealing it anew takes a fingerprint.
     *
     * 4.0.0 and older had a slot for each target, under names that told it. Only the one in use
     * is taken, and before the slot of a later release: it can only have been written after it.
     * A slot already in the settings stays.
     */
    fun takeOver(oldFile: Map<String, *>, settings: MutableMap<String, Any>) {
        val names = LEGACY_NAMES[plainTarget(settings)] ?: return
        if (KEY_CIPHERTEXT in settings) return
        val candidates = listOf(
            Triple(oldFile[names.passwordKey], oldFile[names.ivKey], VERSION_LEGACY),
            Triple(oldFile["encrypted_pass"], oldFile["iv"], oldFile["slot_version"])
        )
        for ([ciphertext, iv, version] in candidates) {
            if (ciphertext !is String || iv !is String || version !is Int) continue
            settings[KEY_CIPHERTEXT] = ciphertext
            settings[KEY_IV] = iv
            settings[KEY_VERSION] = version
            return
        }
    }
}
