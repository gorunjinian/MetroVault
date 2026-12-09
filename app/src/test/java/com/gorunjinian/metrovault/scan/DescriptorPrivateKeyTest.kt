package com.gorunjinian.metrovault.scan

import com.gorunjinian.bcur.UREncoder
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoECKey
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoKeypath
import com.gorunjinian.bcur.registry.CryptoOutput
import com.gorunjinian.bcur.registry.MultiKey
import com.gorunjinian.bcur.registry.ScriptExpression
import com.gorunjinian.bcur.registry.URCoinInfo
import com.gorunjinian.bcur.registry.URECKey
import com.gorunjinian.bcur.registry.URHDKey
import com.gorunjinian.bcur.registry.URKeypath
import com.gorunjinian.bcur.registry.UROutputDescriptor
import com.gorunjinian.bcur.registry.pathcomponent.IndexPathComponent
import com.gorunjinian.bcur.registry.pathcomponent.PairPathComponent
import com.gorunjinian.bcur.registry.pathcomponent.WildcardPathComponent
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.ScanSession
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.vaultovich.Base58
import com.gorunjinian.vaultovich.Base58Check
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A multisig setup that carries a private key must be refused as a private key, whatever the
 * transport: a text QR always was, and a UR output descriptor must be too, so the key never
 * reaches Import Multisig or the descriptor stored with the wallet.
 */
class DescriptorPrivateKeyTest {

    private fun account(words: String): DeterministicWallet.ExtendedPrivateKey =
        DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
            .derivePrivateKey(KeyPath("m/48'/0'/0'/2'"))

    private fun fingerprint(words: String): String =
        "%08x".format(DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), "")).extendedPublicKey.fingerprint())

    // BIP-39 test vectors only
    private val abandon = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val legal = "legal winner thank year wave sausage worth useful legal winner thank yellow"

    private val accountA = account(abandon)
    private val accountB = account(legal)
    private val keyA = "[${fingerprint(abandon)}/48'/0'/0'/2']${DeterministicWallet.publicKey(accountA).encode(DeterministicWallet.xpub)}/<0;1>/*"
    private val publicB = DeterministicWallet.publicKey(accountB).encode(DeterministicWallet.xpub)

    /** Every private version: BIP-32, SLIP-132 single-sig and multisig, mainnet and testnet. */
    private val privateVersions = listOf(
        DeterministicWallet.xprv, DeterministicWallet.yprv, DeterministicWallet.zprv,
        DeterministicWallet.Yprv, DeterministicWallet.Zprv,
        DeterministicWallet.tprv, DeterministicWallet.uprv, DeterministicWallet.vprv,
        DeterministicWallet.Uprv, DeterministicWallet.Vprv
    )

    private val wif = Base58Check.encode(Base58.Prefix.SecretKey, accountB.secretkeybytes.toByteArray() + 1.toByte())

    private fun setupWithSecondKey(keyB: String) = "wsh(sortedmulti(1,$keyA,$keyB/<0;1>/*))"

    private fun scan(frame: String): ScannedPayload {
        val update = ScanSession().receive(frame)
        assertTrue("one frame completes the scan: $update", update is ScanSession.Update.Complete)
        return (update as ScanSession.Update.Complete).scan.payload
    }

    private fun outputDescriptorUr(source: String, keys: List<URHDKey>? = null): String =
        UREncoder.encode(UROutputDescriptor(source = source, keys = keys, name = "Vault").toUR())

    private fun assertPrivateKeyRefusal(payload: ScannedPayload, label: String) {
        assertTrue("$label: expected a private-key refusal, got $payload", payload is ScannedPayload.Invalid)
        assertEquals(label, InvalidKind.PRIVATE_KEY, (payload as ScannedPayload.Invalid).kind)
    }

    @Test
    fun aUrOutputDescriptorWithAnExtendedPrivateKeyIsRefusedForEveryVersion() {
        for (version in privateVersions) {
            val source = setupWithSecondKey(accountB.encode(version))
            assertPrivateKeyRefusal(scan(outputDescriptorUr(source)), "version %08x".format(version))
        }
    }

    @Test
    fun aUrOutputDescriptorWithAWifKeyIsRefused() {
        assertPrivateKeyRefusal(scan(outputDescriptorUr("wsh(sortedmulti(1,$keyA,$wif))")), "WIF")
    }

    @Test
    fun aUrOutputDescriptorWhoseKeyRecordIsPrivateIsRefused() {
        val privateRecord = URHDKey(
            privateKey = true,
            key = byteArrayOf(0) + accountB.secretkeybytes.toByteArray(),
            chainCode = accountB.chaincode.toByteArray(),
            useInfo = URCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
            origin = URKeypath(bip48Path(), fingerprint(legal).hexToByteArray()),
            children = URKeypath(receiveAndChange(), null),
            parentFingerprint = null
        )
        assertPrivateKeyRefusal(scan(outputDescriptorUr("wsh(sortedmulti(1,$keyA,@0))", listOf(privateRecord))), "private key record")
    }

    @Test
    fun aCryptoOutputWithAPrivateKeyIsRefused() {
        val publicA = CryptoHDKey(
            privateKey = false,
            key = DeterministicWallet.publicKey(accountA).publickeybytes.toByteArray(),
            chainCode = accountA.chaincode.toByteArray(),
            useInfo = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
            origin = CryptoKeypath(bip48Path(), fingerprint(abandon).hexToByteArray()),
            children = CryptoKeypath(receiveAndChange(), null),
            parentFingerprint = null
        )
        val privateB = CryptoHDKey(
            privateKey = true,
            key = byteArrayOf(0) + accountB.secretkeybytes.toByteArray(),
            chainCode = accountB.chaincode.toByteArray(),
            useInfo = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
            origin = CryptoKeypath(bip48Path(), fingerprint(legal).hexToByteArray()),
            children = CryptoKeypath(receiveAndChange(), null),
            parentFingerprint = null
        )
        val output = CryptoOutput(
            listOf(ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.SORTED_MULTISIG),
            MultiKey(1, emptyList(), listOf(publicA, privateB))
        )
        assertPrivateKeyRefusal(scan(UREncoder.encode(output.toUR())), "crypto-output")
    }

    @Test
    fun urRecordsWithAPrivateEcKeyAreRefused() {
        val secret = accountB.secretkeybytes.toByteArray()
        val output = CryptoOutput(
            listOf(ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.MULTISIG),
            MultiKey(1, listOf(CryptoECKey(null, true, secret)), emptyList())
        )
        assertPrivateKeyRefusal(scan(UREncoder.encode(output.toUR())), "crypto-output EC key")

        val record = UROutputDescriptor(
            source = "wsh(multi(1,$keyA,@0))",
            keys = listOf(URECKey(null, true, secret)),
            name = "Vault"
        )
        assertPrivateKeyRefusal(scan(UREncoder.encode(record.toUR())), "output-descriptor EC key")

        // 32 bytes is a private key's size whatever the record's flag says; the hex would be stored
        val unflagged = UROutputDescriptor(
            source = "wsh(multi(1,$keyA,@0))",
            keys = listOf(URECKey(null, null, secret)),
            name = "Vault"
        )
        assertPrivateKeyRefusal(scan(UREncoder.encode(unflagged.toUR())), "output-descriptor 32-byte EC key, no flag")
    }

    @Test
    fun aUrOutputDescriptorWhoseNameIsAPrivateKeyIsRefused() {
        val source = setupWithSecondKey("[${fingerprint(legal)}/48'/0'/0'/2']$publicB")
        val record = UROutputDescriptor(source = source, name = wif)
        assertPrivateKeyRefusal(scan(UREncoder.encode(record.toUR())), "WIF as the wallet name")
    }

    @Test
    fun theImportRefusesASetupWithAPrivateKeyAndNeverRepeatsIt() {
        for (secret in privateVersions.map { accountB.encode(it) } + wif) {
            val text = if (secret == wif) "wsh(sortedmulti(1,$keyA,$wif))" else setupWithSecondKey(secret)
            when (val result = MultisigDescriptorParser().parse(text, listOf(fingerprint(abandon)))) {
                is Result.Success -> throw AssertionError(
                    "a setup holding a private key was imported; stored descriptor holds it: " +
                        "${secret in result.value.config.rawDescriptor}"
                )
                is Result.Error -> {
                    assertTrue(result.error, result.error.contains("private key"))
                    assertFalse("the refusal quotes the key", result.error.contains(secret.take(12)))
                }
            }
        }
    }

    @Test
    fun theSameSetupWithPublicKeysOnlyStillImports_control() {
        val source = setupWithSecondKey("[${fingerprint(legal)}/48'/0'/0'/2']$publicB")
        val payload = scan(outputDescriptorUr(source))
        assertTrue("expected a multisig setup, got $payload", payload is ScannedPayload.MultisigSetup)
        val parsed = MultisigDescriptorParser().parse((payload as ScannedPayload.MultisigSetup).content, listOf(fingerprint(abandon)))
        assertTrue("$parsed", parsed is Result.Success && parsed.value.config.n == 2)
    }

    private fun bip48Path() = listOf(
        IndexPathComponent(48, true), IndexPathComponent(0, true), IndexPathComponent(0, true), IndexPathComponent(2, true)
    )

    private fun receiveAndChange() = listOf(
        PairPathComponent(IndexPathComponent(0, false), IndexPathComponent(1, false)), WildcardPathComponent(false)
    )
}
