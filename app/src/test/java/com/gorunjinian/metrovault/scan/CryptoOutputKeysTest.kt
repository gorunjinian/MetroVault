package com.gorunjinian.metrovault.scan

import com.gorunjinian.bcur.CborItem
import com.gorunjinian.bcur.UR
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoECKey
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoKeypath
import com.gorunjinian.bcur.registry.CryptoOutput
import com.gorunjinian.bcur.registry.ScriptExpression
import com.gorunjinian.bcur.registry.URCoinInfo
import com.gorunjinian.bcur.registry.URHDKey
import com.gorunjinian.bcur.registry.URKeypath
import com.gorunjinian.bcur.registry.UROutputDescriptor
import com.gorunjinian.bcur.registry.pathcomponent.IndexPathComponent
import com.gorunjinian.bcur.registry.pathcomponent.PairPathComponent
import com.gorunjinian.bcur.registry.pathcomponent.WildcardPathComponent
import com.gorunjinian.metrovault.core.qr.AssembledQR
import com.gorunjinian.metrovault.core.qr.URDescriptors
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A `ur:crypto-output` multisig becomes a setup only when every key in its list is read: a key
 * of an unknown kind (another tag, no tag), an EC key, or a threshold outside 1..n must not leave
 * a smaller wallet than the QR code lists, and the refusal says how to go on. A key that is read but
 * can't be a cosigner's is refused for what it lacks, in a `ur:output-descriptor` too.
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

        /** This signer's key for a `ur:output-descriptor` (BCR-2023-010), without children, as Sparrow writes it. */
        fun urKey(
            key: ByteArray = account.publickeybytes.toByteArray(),
            chainCode: ByteArray? = account.chaincode.toByteArray()
        ) = URHDKey(
            privateKey = false,
            key = key,
            chainCode = chainCode,
            useInfo = URCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
            origin = URKeypath(
                listOf(IndexPathComponent(48, true), IndexPathComponent(0, true), IndexPathComponent(0, true), IndexPathComponent(2, true)),
                "%08x".format(master.fingerprint()).hexToByteArray(),
                4
            ),
            children = null,
            parentFingerprint = null
        )
    }

    private companion object {
        /** BIP-32 test vector 5: key data off the curve. */
        val OFF_CURVE: ByteArray = Base58.decode(
            "xpub661MyMwAqRbcEYS8w7XLSVeEsBXy79zSzH1J8vCdxAZningWLdN3zgtU6Q5JXayek4PRsn35jii4veMimro1xefsM58PgBMrvdYre8QyULY"
        ).copyOfRange(45, 78)
    }

    // BIP-39 test vectors only
    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val c = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

    /** `wsh(sortedmulti(threshold, keys))` as a crypto-output, its key list written as given. */
    private fun scan(threshold: Int, keys: List<CborItem>): ScannedPayload =
        ScanPayloadClassifier.classify(AssembledQR.Ur(UR("crypto-output", multisig(threshold, keys).encode()), isMultipart = false))

    private fun multisig(threshold: Int, keys: List<CborItem>): CborItem {
        val multiKey = CborItem.Map()
        multiKey.put(CborItem.UInt(1), CborItem.UInt(threshold))
        multiKey.put(CborItem.UInt(2), CborItem.Array(keys.toMutableList()))
        multiKey.tagged(ScriptExpression.SORTED_MULTISIG.tagValue.toULong())
        multiKey.tagged(ScriptExpression.WITNESS_SCRIPT_HASH.tagValue.toULong())
        return multiKey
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
        // Each key is written back with its origin (the xpub's depth and child number are rebuilt from it)
        for (signer in listOf(a, b, c)) {
            val origin = "[%08x/48h/0h/0h/2h]".format(signer.master.fingerprint())
            assertTrue("$origin missing from $content", origin in content)
        }
        when (val imported = import(payload)) {
            is Result.Success -> assertEquals(3, imported.value.config.n)
            is Result.Error -> throw AssertionError("refused: ${imported.error}\n$content")
        }
    }

    @Test
    fun aKeyThatCantBeWrittenAsAKeyExpressionIsRefusedForWhatItLacks() {
        // Tagged 303 and read by the library, but with no usable key expression in the descriptor
        // text; it must not leave a wallet of the other two keys, and the refusal names the reason.
        // Each used to reach the import as an empty place, refused as a key with no origin.
        for ((label, middle) in listOf(
            "32 bytes of key data" to b.hdKey(key = b.account.publickeybytes.toByteArray().copyOfRange(1, 33)),
            "a point off the curve" to b.hdKey(key = OFF_CURVE),
        )) {
            assertRefusedBecause(label, scan(2, listOf(a.hdKey(), middle, c.hdKey())), "Key 2 of this multisig QR code isn't a valid public key.")
        }
        // Not to be written with a chain code of zeros, whose children no other signer derives
        assertRefusedBecause(
            "no chain code", scan(2, listOf(a.hdKey(), b.hdKey(chainCode = null), c.hdKey())),
            "Key 2 of this multisig QR code has no chain code, so no addresses can be derived from it."
        )

        // A key without an origin is written as it is, and the import says so
        val payload = scan(2, listOf(a.hdKey(), b.hdKey(withOrigin = false), c.hdKey()))
        assertTrue("no origin: $payload", payload is ScannedPayload.MultisigSetup)
        val imported = import(payload as ScannedPayload.MultisigSetup)
        assertTrue("no origin: $imported", imported is Result.Error && imported.error.startsWith("Key 2 has no origin."))
    }

    @Test
    fun anOutputDescriptorsCosignerKeyIsCheckedTheSameWay() {
        // ur:output-descriptor (BCR-2023-010): the keys sit in a list the source names as @0, @1, @2
        for ((label, middle, because) in listOf(
            Triple("no chain code", b.urKey(chainCode = null), "has no chain code"),
            Triple("a point off the curve", b.urKey(key = OFF_CURVE), "isn't a valid public key"),
        )) {
            for (source in listOf("wsh(sortedmulti(2,@0,@1,@2))", "wsh(sortedmulti(2,@0/<0;1>/*,@1/<0;1>/*,@2/<0;1>/*))")) {
                val record = UROutputDescriptor(source, keys = listOf(a.urKey(), middle, c.urKey()))
                val payload = ScanPayloadClassifier.classify(AssembledQR.Ur(record.toUR(), isMultipart = false))
                assertRefusedBecause("$label in $source", payload, "Key 2 of this multisig QR code $because")
            }
            // Numbered by place in the descriptor text, as the import numbers keys: @1 is written third
            val record = UROutputDescriptor("wsh(sortedmulti(2,@0,@2,@1))", keys = listOf(a.urKey(), middle, c.urKey()))
            val payload = ScanPayloadClassifier.classify(AssembledQR.Ur(record.toUR(), isMultipart = false))
            assertRefusedBecause("$label as @1, written third", payload, "Key 3 of this multisig QR code $because")
        }
        // The control: the same record with all three keys whole is a setup of three keys
        val whole = UROutputDescriptor("wsh(sortedmulti(2,@0,@1,@2))", keys = listOf(a.urKey(), b.urKey(), c.urKey()))
        val payload = ScanPayloadClassifier.classify(AssembledQR.Ur(whole.toUR(), isMultipart = false))
        assertTrue("$payload", payload is ScannedPayload.MultisigSetup)
        val imported = import(payload as ScannedPayload.MultisigSetup)
        assertTrue("$imported", imported is Result.Success && imported.value.config.n == 3)
    }

    private fun assertRefusedBecause(label: String, payload: ScannedPayload, because: String) {
        assertRefused(label, payload)
        val reason = (payload as ScannedPayload.Invalid).reason
        assertTrue("$label: $reason", reason.startsWith(because))
    }

    /** Refused with the way out, not only as a code that can't be decoded. */
    private fun assertUnreadableMultisig(label: String, payload: ScannedPayload) {
        assertRefusedBecause(label, payload, "This multisig QR code can't be read in full")
        val reason = (payload as ScannedPayload.Invalid).reason
        assertTrue("$label: $reason", reason.endsWith("Export the setup again as a descriptor or a BSMS record."))
    }

    @Test
    fun aKeyOfAnUnknownKindIsRefused() {
        for ((label, middle) in listOf(
            "tagged 40303" to b.hdKey(tag = 40303UL),
            "tagged 999" to b.hdKey(tag = 999UL),
            "untagged" to b.hdKey(tag = null)
        )) {
            assertUnreadableMultisig(label, scan(2, listOf(a.hdKey(), middle, c.hdKey())))
        }
    }

    @Test
    fun anEcKeyAmongTheHdKeysIsRefused() {
        val keys = listOf(a.hdKey(), b.ecKey(), c.hdKey())
        assertUnreadableMultisig("EC key in the middle", scan(2, keys))

        // bcur does read it, so the descriptor must not be written from the two HD keys alone
        val output = CryptoOutput.fromCbor(multisig(2, keys))
        assertEquals(3, output.multiKey?.keys?.size)
        assertNull(URDescriptors.fromCryptoOutput(output))
    }

    @Test
    fun aThresholdOutsideOneToNIsRefused() {
        assertUnreadableMultisig("threshold 0", scan(0, listOf(a.hdKey(), b.hdKey(), c.hdKey())))
        assertUnreadableMultisig("threshold 4 of 3", scan(4, listOf(a.hdKey(), b.hdKey(), c.hdKey())))
        assertUnreadableMultisig("no keys", scan(1, emptyList()))
    }

    @Test
    fun aSingleKeyOutputThatCantBeDecodedIsNotCalledAMultisig() {
        val key = a.hdKey(tag = 999UL).tagged(ScriptExpression.WITNESS_PUBLIC_KEY_HASH.tagValue.toULong())
        val payload = ScanPayloadClassifier.classify(AssembledQR.Ur(UR("crypto-output", key.encode()), isMultipart = false))
        assertRefusedBecause("wpkh of an unknown key", payload, "The ur:crypto-output QR code couldn't be decoded.")
    }
}
