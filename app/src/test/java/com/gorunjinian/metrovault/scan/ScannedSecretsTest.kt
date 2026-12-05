package com.gorunjinian.metrovault.scan

import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.vaultovich.Base58
import com.gorunjinian.vaultovich.Base58Check
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Secrets the classifier must never let through as text to show or sign (issue #36): private keys
 * in WIF, and seed words that aren't a seed MetroVault can use. Everything goes through
 * [ScanPayloadClassifier.classifyText], so the order of its checks is tested too.
 */
class ScannedSecretsTest {

    // BIP-39 test vector: a valid 12-word seed.
    private val seed = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" ")
    private val address = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"

    private val key = ByteArray(32) { (it + 1).toByte() }
    private val compressedWif = Base58Check.encode(Base58.Prefix.SecretKey, key + 1.toByte())
    private val uncompressedWif = Base58Check.encode(Base58.Prefix.SecretKey, key)
    private val testnetWif = Base58Check.encode(Base58.Prefix.SecretKeyTestnet, key + 1.toByte())

    private fun text(content: String) = ScanPayloadClassifier.classifyText(content)

    /** The reason [content] is refused as [kind]. */
    private fun refusal(content: String, kind: InvalidKind): String {
        val payload = text(content)
        assertTrue("expected Invalid for \"$content\", got $payload", payload is ScannedPayload.Invalid)
        val invalid = payload as ScannedPayload.Invalid
        assertEquals("kind for \"$content\"", kind, invalid.kind)
        return invalid.reason
    }

    private fun assertText(content: String) = assertEquals(ScannedPayload.Text(content), text(content))

    // ==================== Private keys ====================

    @Test
    fun wifKeysAreRefusedOnEveryNetworkAndCompression() {
        assertEquals(52, compressedWif.length)
        assertEquals(51, uncompressedWif.length)
        for (wif in listOf(compressedWif, uncompressedWif, testnetWif)) {
            assertEquals(
                "This QR code holds a private key, which the scanner doesn't accept.",
                refusal(wif, InvalidKind.PRIVATE_KEY)
            )
        }
    }

    @Test
    fun aWifKeyIsRefusedWhateverSurroundsIt() {
        listOf(
            "p2wpkh:$compressedWif",
            "wpkh($compressedWif)",
            "My key is $uncompressedWif, keep it safe",
            "signmessage m/84h/0h/0h/0/0 ascii:$compressedWif",
            "bitcoin:$address?message=$compressedWif"
        ).forEach { refusal(it, InvalidKind.PRIVATE_KEY) }
    }

    @Test
    fun aWifKeyWithOneCharacterMisreadIsStillRefused() {
        for (wif in listOf(compressedWif, uncompressedWif, testnetWif)) {
            // The first few characters carry the version byte, which a misread there can change
            for (index in 6 until wif.length) {
                val damaged = wif.replaceRange(index, index + 1, if (wif[index] == 'A') "B" else "A")
                assertTrue(runCatching { Base58Check.decode(damaged) }.isFailure)
                refusal(damaged, InvalidKind.PRIVATE_KEY)
            }
        }
    }

    @Test
    fun base58OfAnotherShapeIsNotAKey() {
        // A WIF's length, but a script-hash version byte
        val other = Base58Check.encode(5.toByte(), key + 1.toByte())
        assertTrue(other.length in 51..52)
        assertText(other)
        // A key's bytes inside a longer Base58 run is no WIF
        assertText(compressedWif + "abc")
    }

    @Test
    fun anExtendedPrivateKeyInsideASigningRequestIsRefused() {
        val xprv = DeterministicWallet.generate(MnemonicCode.toSeed(seed, "")).encode(DeterministicWallet.xprv)
        assertEquals(
            "This QR code holds an extended private key, which the scanner doesn't accept.",
            refusal("signmessage m/84h/0h/0h/0/0 ascii:$xprv", InvalidKind.PRIVATE_KEY)
        )
    }

    // ==================== Seed words ====================

    @Test
    fun nearMissMnemonicsAreRefused() {
        val joined = seed.joinToString(" ")
        listOf(
            seed.mapIndexed { i, word -> "${i + 1}. $word" }.joinToString("\n"),
            seed.mapIndexed { i, word -> "${i + 1}:$word" }.joinToString(" "),
            seed.joinToString(", "),
            "My seed is $joined. Keep it safe.",
            joined.replace("about", "abuot"),
            joined.replaceFirst("abandon", "abandn"),
            joined.replaceFirst("abandon", "aband"),
            "signmessage m/84h/0h/0h/0/0 ascii:$joined",
            "bitcoin:$address?message=${seed.joinToString("%20")}"
        ).forEach {
            assertEquals(
                "These look like seed words, but with typos or other text mixed in.",
                refusal(it, InvalidKind.SEED)
            )
        }
    }

    @Test
    fun wordCountsMetroVaultDoesNotTakeAreNamed() {
        val eighteen = MnemonicCode.toMnemonics(ByteArray(24) { it.toByte() })
        MnemonicCode.validate(eighteen)
        assertEquals(
            "These look like 18 seed words, but MetroVault takes seeds of 12 or 24 words.",
            refusal(eighteen.joinToString(" "), InvalidKind.SEED)
        )
        assertEquals(
            "These look like 13 seed words, but MetroVault takes seeds of 12 or 24 words.",
            refusal((seed + "zoo").joinToString(" "), InvalidKind.SEED)
        )
    }

    @Test
    fun electrumSeedsAreNamed() {
        // Checked against Electrum's HMAC-SHA512("Seed version", words) independently of this code
        listOf(
            "cycle rocket west magnet parrot shuffle foot correct salt library feed song",
            "wild father tree among universe such mobile favorite target dynamic credit identify",
            "mother bread melody walk able give apology light order police camera fish before"
        ).forEach {
            assertEquals(
                "These words look like an Electrum seed, which MetroVault can't use.",
                refusal(it, InvalidKind.SEED)
            )
        }
    }

    @Test
    fun aUsableSeedIsStillOfferedAndABadChecksumStillSaysSo() {
        assertEquals(seed, text(seed.joinToString(" ")).let { it as ScannedPayload.Seed }.words)
        assertEquals(
            "These look like seed words, but the checksum doesn't match.",
            refusal(List(12) { "abandon" }.joinToString(" "), InvalidKind.SEED)
        )
    }

    // ==================== What isn't a secret ====================

    @Test
    fun fewerThanTwelveSeedWordsAreText() {
        assertText(seed.take(11).joinToString(" "))
    }

    @Test
    fun aSeedWithTwoTyposIsNoLongerRecognized() {
        // The price of letting prose through: see proseIsNotMistakenForSeedWords
        assertText(seed.joinToString(" ").replaceFirst("abandon", "abandn").replace("about", "abuot"))
    }

    @Test
    fun proseIsNotMistakenForSeedWords() {
        listOf(
            "I am the owner of this address and sign this message on 5 December 2026 to prove it.",
            // Twelve in a row if plurals counted as typos
            "Exchange between devices where you can ensure all parts arrive, then test with small amounts first.",
            "Sign with key, view balance, never online: set up the device screen, test with small amounts " +
                "first, and when you finish you will have a signer.",
            "Material below card view root key card view seed phrase hidden"
        ).forEach { assertText(it) }
    }
}
