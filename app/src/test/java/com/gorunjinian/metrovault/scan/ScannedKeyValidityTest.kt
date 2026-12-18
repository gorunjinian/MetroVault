package com.gorunjinian.metrovault.scan

import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A scanned extended public key is taken only if its contents are a public key: the invalid
 * public keys of BIP-32 test vector 5 are refused, while coordinator keys whose depth byte
 * disagrees with their origin path still are keys.
 */
class ScannedKeyValidityTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), "")
    )
    private val account = DeterministicWallet.publicKey(master.derivePrivateKey(KeyPath("m/48'/0'/0'/2'")))

    /** BIP-32 test vector 5: the extended public keys it lists as invalid, with its reasons. */
    private val vector5 = mapOf(
        "pubkey version / prvkey mismatch" to
            "xpub661MyMwAqRbcEYS8w7XLSVeEsBXy79zSzH1J8vCdxAZningWLdN3zgtU6LBpB85b3D2yc8sfvZU521AAwdZafEz7mnzBBsz4wKY5fTtTQBm",
        "invalid pubkey prefix 04" to
            "xpub661MyMwAqRbcEYS8w7XLSVeEsBXy79zSzH1J8vCdxAZningWLdN3zgtU6Txnt3siSujt9RCVYsx4qHZGc62TG4McvMGcAUjeuwZdduYEvFn",
        "invalid pubkey prefix 01" to
            "xpub661MyMwAqRbcEYS8w7XLSVeEsBXy79zSzH1J8vCdxAZningWLdN3zgtU6N8ZMMXctdiCjxTNq964yKkwrkBJJwpzZS4HS2fxvyYUA4q2Xe4",
        "zero depth with non-zero parent fingerprint" to
            "xpub661no6RGEX3uJkY4bNnPcw4URcQTrSibUZ4NqJEw5eBkv7ovTwgiT91XX27VbEXGENhYRCf7hyEbWrR3FewATdCEebj6znwMfQkhRYHRLpJ",
        "zero depth with non-zero index" to
            "xpub661MyMwAuDcm6CRQ5N4qiHKrJ39Xe1R1NyfouMKTTWcguwVcfrZJaNvhpebzGerh7gucBvzEQWRugZDuDXjNDRmXzSZe4c7mnTK97pTvGS8",
        "invalid pubkey 020000000000000000000000000000000000000000000000000000000000000007" to
            "xpub661MyMwAqRbcEYS8w7XLSVeEsBXy79zSzH1J8vCdxAZningWLdN3zgtU6Q5JXayek4PRsn35jii4veMimro1xefsM58PgBMrvdYre8QyULY"
    )

    private fun classify(text: String) = ScanPayloadClassifier.classifyText(text)

    private fun assertRefused(label: String, payload: ScannedPayload) {
        assertTrue("$label: taken as an extended public key: $payload", payload is ScannedPayload.Invalid)
        assertEquals(label, InvalidKind.EXTENDED_KEY, (payload as ScannedPayload.Invalid).kind)
    }

    @Test
    fun bip32Vector5PublicKeysAreRefusedAlone() {
        for ((reason, xpub) in vector5) assertRefused(reason, classify(xpub))
    }

    @Test
    fun bip32Vector5PublicKeysAreRefusedInAKeyExpressionAndADescriptor() {
        for ((reason, xpub) in vector5) {
            assertRefused("$reason, key expression", classify("[73c5da0a/84'/0'/0']$xpub/<0;1>/*"))
            val descriptor = "wpkh([73c5da0a/84'/0'/0']$xpub/<0;1>/*)"
            assertRefused("$reason, descriptor", classify("$descriptor#${Descriptor.checksum(descriptor)}"))
        }
    }

    /** [account]'s key and chain code with other depth, parent and child-number bytes. */
    private fun reserialized(depth: Int, parent: Long, childNumber: Long): String =
        DeterministicWallet.ExtendedPublicKey(
            account.publickeybytes, account.chaincode, depth, KeyPath(listOf(childNumber)), parent
        ).encode(DeterministicWallet.xpub)

    @Test
    fun aCoordinatorKeyWhoseDepthDisagreesWithItsOriginIsStillAKey() {
        val keys = listOf(
            // The real account key at its four-level origin
            account.encode(DeterministicWallet.xpub),
            // Written at depth 3 though the origin has four levels
            reserialized(depth = 3, parent = account.parent, childNumber = account.path.lastChildNumber),
            // Written as a bare key: depth 0, no parent, child number 0
            reserialized(depth = 0, parent = 0L, childNumber = 0L)
        )
        for (xpub in keys) {
            val payload = classify("[73c5da0a/48'/0'/0'/2']$xpub/<0;1>/*")
            assertTrue("refused a usable key: $payload", payload is ScannedPayload.ExtendedKeys)
            assertEquals(xpub, (payload as ScannedPayload.ExtendedKeys).keys.single().xpub)
        }
    }
}
