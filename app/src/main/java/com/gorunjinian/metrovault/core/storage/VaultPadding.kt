package com.gorunjinian.metrovault.core.storage

import android.content.SharedPreferences
import androidx.core.content.edit
import java.security.SecureRandom

/**
 * Filler entries that give the main and decoy vault files the same shape, so
 * that reading the files doesn't show whether a decoy vault or a duress
 * password is set up.
 *
 * EncryptedSharedPreferences hides each entry's name and value but not their
 * lengths, and it stores one XML element per entry. An unused decoy file
 * therefore held only the library's two keyset entries, while a set-up one
 * added the password record and a few entries per wallet. The duress
 * verifier was one more entry in the main file, of a length no other entry
 * has.
 *
 * Each entry's appearance on disk is its [Shape]: the lengths of its
 * encrypted name and value, which follow from the plaintext lengths alone
 * ([shapeOf]). Padding gives both files the same multiset of shapes ([plan]).
 * For each shape it takes the largest count found in either file or in a
 * fixed baseline of three password records (main, decoy and duress). A file
 * missing some of those gets fillers of exactly that shape. Both files then
 * hold the same number of entries with the same lengths, and so are the same
 * size. The number of record-shaped entries never varies with the setup.
 *
 * Fillers are written through the Keystore layer only, so either file can be
 * padded without the other vault's password. A filler's name starts with
 * [FILLER_PREFIX], which no real key does. They are hidden from every read
 * ([PaddedPreferences]) and only [apply] ever writes or removes one.
 *
 * Fillers stay put: a pass adds or removes only those a change in shape calls
 * for, so two copies of the files differ only where a vault was written in
 * between. Replacing every filler on every pass would undo the padding: a
 * copy taken before and after a launch (which pads, no password needed) would
 * show the unchanged entries to be the real ones. What does change on every
 * pass is one [HEARTBEAT] filler in each file, so both files are rewritten
 * together and their modification times don't show which vault was used.
 *
 * Not covered: two copies between which a vault was written show which
 * entries that write changed. An analyst who knows this app's key names can
 * also still read some structure from the shapes. Hiding that needs
 * fixed-size slots, which means moving off EncryptedSharedPreferences.
 */
internal object VaultPadding {

    /** Starts every filler's name. No real key starts with it. */
    const val FILLER_PREFIX = "~f"

    /**
     * The filler both files carry outside the shape padding, given a new value
     * on every pass. A random filler name never has an underscore.
     */
    const val HEARTBEAT = FILLER_PREFIX + "_heartbeat"

    /** Length of the heartbeat's random value. */
    private const val HEARTBEAT_VALUE_CHARS = 32

    /** Random characters after the prefix, enough to keep filler names unique. */
    private const val MIN_RANDOM_NAME_CHARS = 8

    private const val NAME_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    fun isFiller(key: String): Boolean = key.startsWith(FILLER_PREFIX)

    /** How an entry looks on disk: the lengths of its encrypted name and value. */
    data class Shape(val name: Int, val value: Int)

    // EncryptedSharedPreferences (security-crypto 1.1.0, over Tink) writes:
    //   name  = Base64(5-byte Tink prefix + 16-byte AES-SIV tag + UTF-8 name)
    //   value = Base64(5-byte Tink prefix + 12-byte IV + encoded value + 16-byte GCM tag)
    // with padded, unwrapped Base64. These are persistent formats: a change
    // would leave every existing file unreadable.
    private const val NAME_OVERHEAD = 5 + 16
    private const val VALUE_OVERHEAD = 5 + 12 + 16

    fun rawNameLength(nameBytes: Int): Int = base64Length(NAME_OVERHEAD + nameBytes)

    fun rawValueLength(encodedBytes: Int): Int = base64Length(VALUE_OVERHEAD + encodedBytes)

    private fun base64Length(bytes: Int): Int = (bytes + 2) / 3 * 4

    /**
     * Length of a value as EncryptedSharedPreferences encodes it before
     * encryption: a 4-byte type tag, then the value. A string carries a 4-byte
     * length, each set element a 4-byte length. A null string is stored as
     * "__NULL__".
     */
    fun encodedLength(value: Any?): Int = when (value) {
        null -> 8 + utf8Length("__NULL__")
        is String -> 8 + utf8Length(value)
        is Set<*> -> 4 + value.sumOf { 4 + utf8Length(it as? String ?: "__NULL__") }
        is Int, is Float -> 8
        is Long -> 12
        is Boolean -> 5
        else -> throw IllegalArgumentException("Unsupported preference type ${value::class.java.simpleName}")
    }

    fun shapeOf(name: String, value: Any?): Shape =
        Shape(rawNameLength(utf8Length(name)), rawValueLength(encodedLength(value)))

    private fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** What a pass changes in one file: fillers to remove, and fillers to write. */
    class Changes(val remove: Set<String>, val put: Map<String, Any>)

    class Plan(val main: Changes, val decoy: Changes)

    /**
     * The filler changes that give [main] and [decoy] the same shape. Both maps
     * are the decrypted contents of the files, fillers included. [baseline]
     * lists shapes both files always carry, whatever is set up.
     *
     * A filler already of a needed shape is kept. Only surplus fillers are
     * removed, only missing ones added, and the [HEARTBEAT] gets a new value.
     */
    fun plan(
        main: Map<String, *>,
        decoy: Map<String, *>,
        baseline: List<Shape>,
        random: java.util.Random = SecureRandom()
    ): Plan {
        val mainShapes = realShapes(main)
        val decoyShapes = realShapes(decoy)
        val baselineShapes = baseline.groupingBy { it }.eachCount()

        val target = (mainShapes.keys + decoyShapes.keys + baselineShapes.keys).associateWith { shape ->
            maxOf(mainShapes[shape] ?: 0, decoyShapes[shape] ?: 0, baselineShapes[shape] ?: 0)
        }
        return Plan(
            main = changes(main, target, mainShapes, random),
            decoy = changes(decoy, target, decoyShapes, random)
        )
    }

    /**
     * Applies [changes] to [prefs] in one commit. Real entries are never
     * touched: every name removed or written must start with [FILLER_PREFIX].
     */
    fun apply(prefs: SharedPreferences, changes: Changes) {
        require((changes.remove + changes.put.keys).all(::isFiller)) { "Not a filler name" }
        prefs.edit(commit = true) {
            changes.remove.forEach { remove(it) }
            for ((name, value) in changes.put) {
                when (value) {
                    is String -> putString(name, value)
                    is Boolean -> putBoolean(name, value)
                    is Set<*> -> putStringSet(name, emptySet())
                    else -> throw IllegalArgumentException("Unsupported filler type")
                }
            }
        }
    }

    private fun realShapes(entries: Map<String, *>): Map<Shape, Int> =
        entries.filterKeys { !isFiller(it) }
            .map { (name, value) -> shapeOf(name, value) }
            .groupingBy { it }
            .eachCount()

    private fun changes(
        file: Map<String, *>,
        target: Map<Shape, Int>,
        present: Map<Shape, Int>,
        random: java.util.Random
    ): Changes {
        // The fillers the file holds now, by shape. One the shape formula
        // can't read (an unexpected type) counts as surplus and is removed.
        val held = file.filterKeys { isFiller(it) && it != HEARTBEAT }
            .entries
            .groupBy({ (name, value) -> runCatching { shapeOf(name, value) }.getOrNull() }, { it.key })
            .mapValues { (_, names) -> names.sorted() }

        val remove = HashSet<String>()
        val put = HashMap<String, Any>()
        for ((shape, names) in held) {
            val needed = if (shape == null) 0 else (target[shape] ?: 0) - (present[shape] ?: 0)
            remove += names.drop(maxOf(needed, 0))
        }
        for ((shape, count) in target) {
            val missing = count - (present[shape] ?: 0) - (held[shape]?.size ?: 0)
            repeat(missing) {
                val name = generateSequence { fillerName(shape.name, random) }
                    .take(100)
                    .firstOrNull { it !in file && it !in put }
                    ?: throw IllegalStateException("No unused filler name")
                put[name] = fillerValue(shape.value)
            }
        }
        put[HEARTBEAT] = randomText(HEARTBEAT_VALUE_CHARS, random)
        return Changes(remove, put)
    }

    /** A filler name whose encrypted form is [rawLength] characters long. */
    private fun fillerName(rawLength: Int, random: java.util.Random): String {
        // Three consecutive name lengths share each encrypted length. Prefer
        // one with enough random characters; a shorter one is all a short
        // real name leaves.
        val fitting = (FILLER_PREFIX.length + 1..FILLER_PREFIX.length + 1 + rawLength)
            .filter { rawNameLength(it) == rawLength }
        val length = fitting.firstOrNull { it >= FILLER_PREFIX.length + MIN_RANDOM_NAME_CHARS }
            ?: fitting.lastOrNull()
            ?: throw IllegalArgumentException("No filler name has length $rawLength")
        return FILLER_PREFIX + randomText(length - FILLER_PREFIX.length, random)
    }

    private fun randomText(length: Int, random: java.util.Random): String =
        String(CharArray(length) { NAME_CHARS[random.nextInt(NAME_CHARS.length)] })

    /** A filler value whose encrypted form is [rawLength] characters long. */
    private fun fillerValue(rawLength: Int): Any {
        // A string encodes to 8 bytes plus its own; shorter encodings need
        // the types that produce them (a boolean is 5, an empty set 4)
        (8..8 + rawLength).firstOrNull { rawValueLength(it) == rawLength }
            ?.let { return "x".repeat(it - 8) }
        if (rawValueLength(5) == rawLength) return false
        if (rawValueLength(4) == rawLength) return emptySet<String>()
        throw IllegalArgumentException("No filler value has length $rawLength")
    }
}
