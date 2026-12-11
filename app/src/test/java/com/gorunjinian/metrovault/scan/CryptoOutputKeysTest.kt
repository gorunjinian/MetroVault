package com.gorunjinian.metrovault.scan

import com.gorunjinian.bcur.CborItem
import com.gorunjinian.bcur.UR
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoECKey
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoKeypath
import com.gorunjinian.bcur.registry.ScriptExpression
import com.gorunjinian.bcur.registry.pathcomponent.IndexPathComponent
import com.gorunjinian.bcur.registry.pathcomponent.PairPathComponent
import com.gorunjinian.bcur.registry.pathcomponent.WildcardPathComponent
import com.gorunjinian.metrovault.core.qr.AssembledQR
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.vaultovich.Base58
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A `ur:crypto-output` multisig becomes a setup only when every key in its list is read: a key
 * the library would skip (an unknown tag, no tag) or keep aside (an EC key), or a threshold
 * outside 1..n, must not leave a smaller wallet than the QR code lists.
 */
class CryptoOutputKeysTest {

    private class Signer(words: String) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val account: DeterministicWallet.ExtendedPublicKey =
            DeterministicWallet.publicKey(master.derivePrivateKey(KeyPath("m/48'/0'/0'/2'")))

        /**
         * This signer's key as a crypto-hdkey map, under [tag] (none when null), with its origin
         * unless [withOrigin] is false, [key] as its key data and [chainCode] as its chain code.
         */
        fun hdKey(
            tag: ULong? = 303UL,
            withOrigin: Boolean = true,
            key: ByteArray = account.publickeybytes.toByteArray(),
            chainCode: ByteArray? = account.chaincode.toByteArray()
        ): CborItem {
            val item = CryptoHDKey(
                privateKey = false,
                key = key,
                chainCode = chainCode,
                useInfo = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
                origin = CryptoKeypath(
                    listOf(IndexPathComponent(48, true), IndexPathComponent(0, true), IndexPathComponent(0, true), IndexPathComponent(2, true)),
                    "%08x".format(master.fingerprint()).hexToByteArray()
                ).takeIf { withOrigin },
                children = CryptoKeypath(
                    listOf(PairPathComponent(IndexPathComponent(0, false), IndexPathComponent(1, false)), WildcardPathComponent(false)),
                    null
                ),
                parentFingerprint = null
            ).toCbor()
            if (tag != null) item.tagged(tag)
            return item
        }

        /** The same public key as a crypto-eckey. */
        fun ecKey(): CborItem = CryptoECKey(null, false, account.publickeybytes.toByteArray()).toCbor().tagged(306UL)
    }

    // BIP-39 test vectors only
    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val c = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

    /** `wsh(sortedmulti(threshold, keys))` as a crypto-output, its key list written as given. */
    private fun scan(threshold: Int, keys: List<CborItem>): ScannedPayload {
        val multiKey = CborItem.Map()
        multiKey.put(CborItem.UInt(1), CborItem.UInt(threshold))
        multiKey.put(CborItem.UInt(2), CborItem.Array(keys.toMutableList()))
        multiKey.tagged(ScriptExpression.SORTED_MULTISIG.tagValue.toULong())
        multiKey.tagged(ScriptExpression.WITNESS_SCRIPT_HASH.tagValue.toULong())
        return ScanPayloadClassifier.classify(AssembledQR.Ur(UR("crypto-output", multiKey.encode()), isMultipart = false))
    }

    /** The multisig import of a scanned setup's text. */
    private fun import(payload: ScannedPayload.MultisigSetup) = MultisigDescriptorParser().parse(payload.content, emptyList())

    private fun assertRefused(label: String, payload: ScannedPayload) {
        assertTrue("$label: became $payload", payload is ScannedPayload.Invalid)
        assertEquals(label, InvalidKind.UNSUPPORTED, (payload as ScannedPayload.Invalid).kind)
    }

    @Test
    fun threeHdKeysMakeASetupOfThreeKeys_control() {
        val payload = scan(2, listOf(a.hdKey(), b.hdKey(), c.hdKey()))
        assertTrue("$payload", payload is ScannedPayload.MultisigSetup)
        val content = (payload as ScannedPayload.MultisigSetup).content
        // Each key is written back with its origin (the xpub's depth and parent bytes are rebuilt from it)
        for (signer in listOf(a, b, c)) {
            val origin = "[%08x/48'/0'/0'/2']".format(signer.master.fingerprint())
            assertTrue("$origin missing from $content", origin in content)
        }
        when (val imported = import(payload)) {
            is Result.Success -> assertEquals(3, imported.value.config.n)
            is Result.Error -> throw AssertionError("refused: ${imported.error}\n$content")
        }
    }

    @Test
    fun aKeyThatCantBeWrittenAsAKeyExpressionIsRefused() {
        // Tagged 303 and read by the library, but with no usable key expression in the descriptor
        // text; it must not leave a wallet of the other two keys
        val offCurve = Base58.decode(
            "xpub661MyMwAqRbcEYS8w7XLSVeEsBXy79zSzH1J8vCdxAZningWLdN3zgtU6Q5JXayek4PRsn35jii4veMimro1xefsM58PgBMrvdYre8QyULY"
        ).copyOfRange(45, 78) // BIP-32 test vector 5: a public key off the curve
        for ((label, middle) in listOf(
            "no origin" to b.hdKey(withOrigin = false),
            "32 bytes of key data" to b.hdKey(key = b.account.publickeybytes.toByteArray().copyOfRange(1, 33)),
            "a point off the curve" to b.hdKey(key = offCurve),
            // Not to be written with a chain code of zeros, whose children no other signer derives
            "no chain code" to b.hdKey(chainCode = null)
        )) {
            when (val payload = scan(2, listOf(a.hdKey(), middle, c.hdKey()))) {
                is ScannedPayload.MultisigSetup -> {
                    val imported = import(payload)
                    assertTrue("$label: imported as ${(imported as? Result.Success)?.value?.config?.n} keys", imported is Result.Error)
                }
                else -> assertTrue("$label: $payload", payload is ScannedPayload.Invalid)
            }
        }
    }

    @Test
    fun aKeyTheLibraryWouldSkipIsRefused() {
        for ((label, middle) in listOf(
            "tagged 40303" to b.hdKey(tag = 40303UL),
            "tagged 999" to b.hdKey(tag = 999UL),
            "untagged" to b.hdKey(tag = null)
        )) {
            assertRefused(label, scan(2, listOf(a.hdKey(), middle, c.hdKey())))
        }
    }

    @Test
    fun anEcKeyAmongTheHdKeysIsRefused() {
        assertRefused("EC key in the middle", scan(2, listOf(a.hdKey(), b.ecKey(), c.hdKey())))
    }

    @Test
    fun aThresholdOutsideOneToNIsRefused() {
        assertRefused("threshold 0", scan(0, listOf(a.hdKey(), b.hdKey(), c.hdKey())))
        assertRefused("threshold 4 of 3", scan(4, listOf(a.hdKey(), b.hdKey(), c.hdKey())))
    }
}
