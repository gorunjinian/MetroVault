package com.gorunjinian.metrovault.scan

import com.gorunjinian.bcur.UREncoder
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoKeypath
import com.gorunjinian.bcur.registry.CryptoOutput
import com.gorunjinian.bcur.registry.MultiKey
import com.gorunjinian.bcur.registry.ScriptExpression
import com.gorunjinian.bcur.registry.URCoinInfo
import com.gorunjinian.bcur.registry.URHDKey
import com.gorunjinian.bcur.registry.URKeypath
import com.gorunjinian.bcur.registry.UROutputDescriptor
import com.gorunjinian.bcur.registry.pathcomponent.IndexPathComponent
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.scan.ScanSession
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sparrow shows a multisig wallet's descriptor QR as a `ur:crypto-output` whose keys carry an
 * origin and no children path, and it reads absent children as the receive and change chains.
 * Scanned and imported, that QR must give the wallet Sparrow shows: the same receive and change
 * addresses.
 */
class CryptoOutputWithoutChildrenTest {

    private class Signer(words: String) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val fingerprint = "%08x".format(master.fingerprint())
        val account: DeterministicWallet.ExtendedPublicKey =
            DeterministicWallet.publicKey(master.derivePrivateKey(KeyPath("m/48'/0'/0'/2'")))

        fun child(branch: Long, index: Long): PublicKey = account.derivePublicKey(listOf(branch, index)).publicKey

        /** The key as Sparrow's getCryptoHDKey writes it: use-info, origin with its depth, no children. */
        fun sparrowKey() = CryptoHDKey(
            privateKey = false,
            key = account.publickeybytes.toByteArray(),
            chainCode = account.chaincode.toByteArray(),
            useInfo = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
            origin = CryptoKeypath(
                listOf(IndexPathComponent(48, true), IndexPathComponent(0, true), IndexPathComponent(0, true), IndexPathComponent(2, true)),
                fingerprint.hexToByteArray(),
                4
            ),
            children = null,
            parentFingerprint = ByteArray(4) { i -> (account.parent shr (24 - 8 * i)).toByte() },
            name = "Signer"
        )

        /** The same key in the registry types of a `ur:output-descriptor` (BCR-2023-010). */
        fun urKey() = sparrowKey().let { k ->
            URHDKey(
                privateKey = false,
                key = k.key,
                chainCode = k.chainCode,
                useInfo = URCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
                origin = URKeypath(k.origin!!.components, k.origin!!.sourceFingerprint, 4),
                children = null,
                parentFingerprint = k.parentFingerprint,
                name = "Signer"
            )
        }
    }

    // BIP-39 test vectors only
    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val c = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

    private fun scan(frame: String): ScannedPayload {
        val update = ScanSession().receive(frame)
        assertTrue("one frame completes the scan: $update", update is ScanSession.Update.Complete)
        return (update as ScanSession.Update.Complete).scan.payload
    }

    /** The P2WSH sortedmulti address of [keys], by vaultovich alone. */
    private fun p2wsh(m: Int, keys: List<PublicKey>): String {
        val script = Script.pay2wsh(Script.createMultiSigMofN(m, keys.sortedBy { it.value.toHex() }))
        return (Bitcoin.addressFromPublicKeyScript(BitcoinUtils.getChainHash(false), script) as Either.Right).value
    }

    // A 2-of-3 P2WSH sortedmulti, keys in Sparrow's order (by first receive key)
    private val signers = listOf(a, b, c).sortedBy { it.child(0, 0).value.toHex() }

    @Test
    fun sparrowsMultisigDescriptorQrImportsAsTheWalletItShows() {
        val output = CryptoOutput(
            listOf(ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.SORTED_MULTISIG),
            MultiKey(2, emptyList(), signers.map { it.sparrowKey() })
        )
        assertImportsAsTheWallet("crypto-output", UREncoder.encode(output.toUR()))
    }

    @Test
    fun theSameKeysInAnOutputDescriptorImportAsTheSameWallet() {
        // A source with no children after a placeholder reads its keys as a crypto-output does;
        // one that writes the children after it is read as written
        for (source in listOf("wsh(sortedmulti(2,@0,@1,@2))", "wsh(sortedmulti(2,@0/<0;1>/*,@1/<0;1>/*,@2/<0;1>/*))")) {
            val record = UROutputDescriptor(source, keys = signers.map { it.urKey() })
            assertImportsAsTheWallet(source, UREncoder.encode(record.toUR()))
        }
    }

    /** Scans [frame], imports it, and compares receive and change addresses 0-2 with vaultovich's. */
    private fun assertImportsAsTheWallet(label: String, frame: String) {
        val payload = scan(frame)
        assertTrue("$label: $payload", payload is ScannedPayload.MultisigSetup)
        val content = (payload as ScannedPayload.MultisigSetup).content

        val config = when (val parsed = MultisigDescriptorParser().parse(content, listOf(a.fingerprint))) {
            is Result.Success -> parsed.value.config
            is Result.Error -> throw AssertionError("$label: refused: ${parsed.error}\n$content")
        }
        assertEquals(2, config.m)
        assertEquals(3, config.n)
        assertEquals(MultisigScriptType.P2WSH, config.scriptType)
        val service = MultisigAddressService()
        for ((isChange, branch) in listOf(false to 0L, true to 1L)) {
            for (index in 0..2) {
                val expected = p2wsh(2, signers.map { it.child(branch, index.toLong()) })
                val derived = (service.generateMultisigAddress(config, index, isChange, isTestnet = false) as Result.Success).value.address
                assertEquals("$label: change=$isChange index=$index", expected, derived)
            }
        }
    }
}
