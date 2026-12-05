package com.gorunjinian.metrovault.domain.service.scan

import com.gorunjinian.vaultovich.BIP39Wordlist
import com.gorunjinian.vaultovich.Base58
import com.gorunjinian.vaultovich.Crypto
import java.util.Locale

/**
 * Secrets in scanned text, which no screen may show, sign or take as an address: private keys,
 * and seed words that aren't a seed MetroVault can use. [ScanPayloadClassifier] asks once a usable
 * seed has had its chance and before any kind whose text reaches a screen (a signing request, a
 * signed message, a `bitcoin:` link, plain text), so a secret is refused whatever surrounds it.
 *
 * Seed words count when at least [MIN_SEED_WORDS] of them stand in a row, whatever separates them
 * (numbering, punctuation, line breaks), with up to [MAX_NEAR_MISSES] near miss among them: a word
 * one typo away from a BIP-39 word, or cut short. Prose stays short of that, since words such as
 * "the", "a" and "of" aren't BIP-39 words: MetroVault's documentation reaches eight in a row, and
 * its code comments eleven. Plurals were what brought sentences closest, so they aren't typos.
 *
 * The reasons are shown to the user and never quote the text.
 */
internal object ScannedSecrets {

    /** Why [text] must be neither shown nor signed, or null if it holds no secret. */
    fun find(text: String): ScannedPayload.Invalid? = privateKey(text) ?: seedWords(text)

    /** A private key anywhere in [text]: extended, or a single key in WIF, damaged or not. */
    fun privateKey(text: String): ScannedPayload.Invalid? = when {
        PRIVATE_EXTENDED_KEY.containsMatchIn(text) -> EXTENDED_PRIVATE_KEY
        WIF_CANDIDATE.findAll(text).any { isWifShaped(it.value) } -> ScannedPayload.Invalid(
            InvalidKind.PRIVATE_KEY,
            "This QR code holds a private key, which the scanner doesn't accept."
        )
        else -> null
    }

    /**
     * Why [words], which are BIP-39 words and nothing else, aren't a seed MetroVault can use:
     * they're an Electrum seed, their checksum fails, or there are too many or too few.
     */
    fun unusableWords(words: List<String>): ScannedPayload.Invalid = ScannedPayload.Invalid(
        InvalidKind.SEED,
        when {
            isElectrumSeed(words) -> "These words look like an Electrum seed, which MetroVault can't use."
            words.size == 12 || words.size == 24 -> "These look like seed words, but the checksum doesn't match."
            else -> "These look like ${words.size} seed words, but MetroVault takes seeds of 12 or 24 words."
        }
    )

    val EXTENDED_PRIVATE_KEY = ScannedPayload.Invalid(
        InvalidKind.PRIVATE_KEY,
        "This QR code holds an extended private key, which the scanner doesn't accept."
    )

    // ==================== Private keys ====================

    /**
     * Whether [candidate] decodes to as many bytes as a WIF key, starting with its mainnet or
     * testnet version. Nothing after the version is checked: a key with one character misread is
     * still all but the key, and the misread character changes every byte that follows it, the
     * compression flag and the checksum included.
     */
    private fun isWifShaped(candidate: String): Boolean {
        val raw = runCatching { Base58.decode(candidate) }.getOrNull() ?: return false
        val version = raw.firstOrNull()
        val shaped = (version == Base58.Prefix.SecretKey || version == Base58.Prefix.SecretKeyTestnet) &&
            (raw.size == WIF_SIZE || raw.size == WIF_SIZE + 1)
        raw.fill(0)
        return shaped
    }

    // ==================== Seed words ====================

    private fun seedWords(text: String): ScannedPayload.Invalid? {
        if (!hasSeedWordRun(text)) return null
        val words = text.trim().lowercase(Locale.ROOT).split(WHITESPACE)
        if (words.all { it in englishWords }) return unusableWords(words)
        return ScannedPayload.Invalid(InvalidKind.SEED, "These look like seed words, but with typos or other text mixed in.")
    }

    /** Whether [text] has [MIN_SEED_WORDS] seed words in a row, near misses included. */
    private fun hasSeedWordRun(text: String): Boolean {
        val kinds = HashMap<String, Token>()
        var start = 0
        val nearMisses = ArrayDeque<Int>()
        LETTERS.findAll(text.lowercase(Locale.ROOT)).forEachIndexed { index, match ->
            when (kinds.getOrPut(match.value) { tokenKind(match.value) }) {
                Token.OTHER -> {
                    start = index + 1
                    nearMisses.clear()
                }
                Token.NEAR_MISS -> {
                    nearMisses.addLast(index)
                    if (nearMisses.size > MAX_NEAR_MISSES) start = nearMisses.removeFirst() + 1
                }
                Token.WORD -> Unit
            }
            if (index - start + 1 >= MIN_SEED_WORDS) return true
        }
        return false
    }

    private enum class Token { WORD, NEAR_MISS, OTHER }

    private fun tokenKind(token: String): Token = when {
        token in englishWords -> Token.WORD
        token.length < MIN_NEAR_MISS_LENGTH -> Token.OTHER
        token in shortenedWords -> Token.NEAR_MISS
        (token.length - 1..token.length + 1).any { length ->
            wordsByLength[length].orEmpty().any { withinOneEdit(token, it) }
        } -> Token.NEAR_MISS
        else -> Token.OTHER
    }

    /**
     * Whether [token] is [word] with one letter added, removed, replaced or swapped with its
     * neighbor, short of the end: a letter added there is how English makes plurals and past
     * tenses ("keys", "used"), and one dropped there leaves a [shortenedWords] entry.
     */
    private fun withinOneEdit(token: String, word: String): Boolean {
        val (short, long) = if (token.length <= word.length) token to word else word to token
        if (long.length - short.length > 1) return false
        var i = 0
        while (i < short.length && short[i] == long[i]) i++
        if (i == short.length) return false
        if (short.length < long.length) return short.regionMatches(i, long, i + 1, short.length - i)
        return short.regionMatches(i + 1, long, i + 1, short.length - i - 1) ||
            (i + 1 < short.length && short[i] == long[i + 1] && short[i + 1] == long[i] &&
                short.regionMatches(i + 2, long, i + 2, short.length - i - 2))
    }

    /**
     * Electrum's own seed check: the HMAC of the words starts with one of its seed versions. One
     * in about two hundred word lists passes by chance, which is why a list that is also a valid
     * BIP-39 seed is taken as one before this is asked.
     */
    private fun isElectrumSeed(words: List<String>): Boolean {
        val version = Crypto.hmac512(
            "Seed version".toByteArray(Charsets.UTF_8),
            words.joinToString(" ").toByteArray(Charsets.UTF_8)
        ).joinToString("") { "%02x".format(it) }
        return ELECTRUM_SEED_VERSIONS.any { version.startsWith(it) }
    }

    private val englishWords: Set<String> by lazy { BIP39Wordlist.getEnglishWordlist().toHashSet() }
    private val wordsByLength: Map<Int, List<String>> by lazy { BIP39Wordlist.getEnglishWordlist().groupBy { it.length } }

    /** Every word cut short to [MIN_NEAR_MISS_LENGTH] letters or more; four already name one word. */
    private val shortenedWords: Set<String> by lazy {
        BIP39Wordlist.getEnglishWordlist().flatMapTo(HashSet()) { word ->
            (MIN_NEAR_MISS_LENGTH until word.length).map { word.take(it) }
        }
    }

    private const val MIN_SEED_WORDS = 12
    private const val MAX_NEAR_MISSES = 1

    /** Shorter words are one edit from too many BIP-39 words to tell a typo from a word. */
    private const val MIN_NEAR_MISS_LENGTH = 4

    /** Version, key and checksum; a compressed key has one more byte, its flag. */
    private const val WIF_SIZE = 37

    /** Standard, segwit, two-factor, two-factor segwit. */
    private val ELECTRUM_SEED_VERSIONS = listOf("01", "100", "101", "102")

    private val WHITESPACE = Regex("\\s+")
    private val LETTERS = Regex("\\p{L}+")

    /** A whole Base58 run as long as a WIF key: 51 characters, or 52 for a compressed key. */
    private val WIF_CANDIDATE = Regex(
        "(?<![1-9A-HJ-NP-Za-km-z])[1-9A-HJ-NP-Za-km-z]{51,52}(?![1-9A-HJ-NP-Za-km-z])"
    )
    private val PRIVATE_EXTENDED_KEY = Regex("""[xtyzuvYZUV]prv[1-9A-HJ-NP-Za-km-z]{100,120}""")
}
