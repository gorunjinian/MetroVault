package com.gorunjinian.metrovault.scan

import com.gorunjinian.bcur.UR
import com.gorunjinian.bcur.registry.CryptoAccount
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoKeypath
import com.gorunjinian.bcur.registry.CryptoOutput
import com.gorunjinian.bcur.registry.ScriptExpression
import com.gorunjinian.bcur.registry.URAccountDescriptor
import com.gorunjinian.bcur.registry.URCoinInfo
import com.gorunjinian.bcur.registry.URHDKey
import com.gorunjinian.bcur.registry.URKeypath
import com.gorunjinian.bcur.registry.UROutputDescriptor
import com.gorunjinian.bcur.registry.pathcomponent.IndexPathComponent
import com.gorunjinian.metrovault.core.qr.AssembledQR
import com.gorunjinian.metrovault.core.qr.URDescriptors
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.KeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedKeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A key record without a chain code is one nothing may be derived from (BCR-2020-007), so it is
 * no extended public key. Every UR type that carries a single key refuses it by name, rather than
 * give it a chain code of zeros: that xpub's addresses are no one's, and the wallet the key comes
 * from wouldn't know it as its own.
 */
class KeyWithoutChainCodeTest {

    // BIP-39 / BIP-84 test vector seed, its first BIP-84 account
    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), "")
    )
    private val account = master.derivePrivateKey(KeyPath("m/84'/0'/0'")).extendedPublicKey
    private val fingerprint = "%08x".format(master.fingerprint()).hexToByteArray()
    private val path = listOf(IndexPathComponent(84, true), IndexPathComponent(0, true), IndexPathComponent(0, true))
    private val chainCode = account.chaincode.toByteArray()

    private fun hdKey(chainCode: ByteArray?) = CryptoHDKey(
        privateKey = false,
        key = account.publickeybytes.toByteArray(),
        chainCode = chainCode,
        useInfo = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
        origin = CryptoKeypath(path, fingerprint, 3),
        children = null,
        parentFingerprint = null
    )

    private fun urKey(chainCode: ByteArray?) = URHDKey(
        privateKey = false,
        key = account.publickeybytes.toByteArray(),
        chainCode = chainCode,
        useInfo = URCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
        origin = URKeypath(path, fingerprint, 3),
        children = null,
        parentFingerprint = null
    )

    /** Each UR type that carries a single key, around the record of this account's key with [chainCode]. */
    private fun transports(chainCode: ByteArray?): List<Pair<String, UR>> {
        val cryptoOutput = CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), hdKey(chainCode))
        val outputDescriptor = UROutputDescriptor("wpkh(@0)", keys = listOf(urKey(chainCode)))
        return listOf(
            "crypto-hdkey" to hdKey(chainCode).toUR(),
            "hdkey" to urKey(chainCode).toUR(),
            "crypto-output" to cryptoOutput.toUR(),
            "output-descriptor" to outputDescriptor.toUR(),
            "crypto-account" to CryptoAccount(fingerprint, listOf(cryptoOutput)).toUR(),
            "account-descriptor" to URAccountDescriptor(fingerprint, listOf(outputDescriptor)).toUR()
        )
    }

    private fun classify(ur: UR) = ScanPayloadClassifier.classify(AssembledQR.Ur(ur, isMultipart = false))

    @Test
    fun withItsChainCodeEachGivesTheBip84TestVectorsAddresses_control() {
        for ((label, ur) in transports(chainCode)) {
            val payload = classify(ur)
            assertTrue("$label: $payload", payload is ScannedPayload.ExtendedKeys)
            val addresses = ScannedKeyAddresses.of((payload as ScannedPayload.ExtendedKeys).keys.single())
            assertTrue("$label: $addresses", addresses is KeyAddresses.Derived)
            assertEquals(label, "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu", (addresses as KeyAddresses.Derived).receive)
            assertEquals(label, "bc1q8c6fshw2dlwun7ekn9qwf37cu2rn755upcp6el", addresses.change)
        }
    }

    @Test
    fun withoutAChainCodeEachIsRefusedByName() {
        // These used to show bc1qfvsehwrmeph8a39epp42w9np0nwqkxmwyck679 as the first receive address
        for ((label, ur) in transports(chainCode = null)) {
            val payload = classify(ur)
            assertTrue("$label: $payload", payload is ScannedPayload.Invalid)
            assertEquals(label, InvalidKind.EXTENDED_KEY, (payload as ScannedPayload.Invalid).kind)
            assertTrue("$label: ${payload.reason}", payload.reason.startsWith("A key in this QR code has no chain code"))
        }
    }

    @Test
    fun aKeyWithoutAChainCodeIsWrittenAsNoKeyAtAll() {
        assertEquals("", URDescriptors.formatHDKey(hdKey(chainCode = null)))
        assertTrue(URDescriptors.formatHDKey(hdKey(chainCode)).startsWith("[73c5da0a/84'/0'/0']xpub"))
    }
}
