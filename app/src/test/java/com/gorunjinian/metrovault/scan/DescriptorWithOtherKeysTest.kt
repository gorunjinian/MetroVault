package com.gorunjinian.metrovault.scan

import com.gorunjinian.bbqr.FileType
import com.gorunjinian.bcur.UR
import com.gorunjinian.bcur.registry.CryptoAccount
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoECKey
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
import com.gorunjinian.metrovault.domain.service.scan.ExtendedKeyChecker
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.KeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.KeyCheckWallet
import com.gorunjinian.metrovault.domain.service.scan.KeyIssue
import com.gorunjinian.metrovault.domain.service.scan.KeyOwnership
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedKeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.CheckedWallet
import com.gorunjinian.metrovault.feature.scan.KeyCheckLayout
import com.gorunjinian.metrovault.feature.scan.KeyVerdictTone
import com.gorunjinian.metrovault.feature.scan.arrangeKeyChecks
import com.gorunjinian.metrovault.feature.scan.verdict
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #46: "Matches this wallet" must not cover a scan that also brings in somebody else's key.
 *
 * Within one descriptor the scan is refused, whatever transport it came by: `tr(KEY, TREE)` commits
 * to the tree (BIP-386) and `musig()` to every participant (BIP-390), so no single key in it gives
 * its addresses. Across descriptors each line is valid on its own, but a wallet is usually two of
 * them, one for receiving and one for change (BIP-389), so a foreign key in one cautions the match.
 */
class DescriptorWithOtherKeysTest {

    // BIP-39 test vector seed, fingerprint 73c5da0a, and another seed
    private val ours = DeterministicWallet.generate(MnemonicCode.toSeed(List(11) { "abandon" } + "about", ""))
    private val theirs = DeterministicWallet.generate(MnemonicCode.toSeed(List(11) { "zoo" } + "wrong", ""))
    private val fingerprint = "73c5da0a"

    private val accountPath = KeyPath("m/86'/0'/0'")
    private val wallet = KeyCheckWallet(ours, accountPath, ScriptType.P2TR, isTestnet = false)
    private val checked = CheckedWallet("Savings", accountPath, fingerprint)

    private fun xpub(master: DeterministicWallet.ExtendedPrivateKey, path: String = "m/86'/0'/0'") =
        master.derivePrivateKey(KeyPath(path)).extendedPublicKey.encode(DeterministicWallet.xpub)

    private val ourKey = "[$fingerprint/86h/0h/0h]${xpub(ours)}"
    private val theirKey = xpub(theirs)

    private fun withChecksum(descriptor: String) = "$descriptor#${Descriptor.checksum(descriptor)}"

    // ==================== UR records ====================

    private val taprootPath = listOf(IndexPathComponent(86, true), IndexPathComponent(0, true), IndexPathComponent(0, true))

    private fun fingerprintOf(master: DeterministicWallet.ExtendedPrivateKey) =
        Descriptor.formatFingerprint(master.fingerprint()).hexToByteArray()

    private fun urKey(master: DeterministicWallet.ExtendedPrivateKey): URHDKey {
        val account = master.derivePrivateKey(accountPath).extendedPublicKey
        return URHDKey(
            privateKey = false,
            key = account.publickeybytes.toByteArray(),
            chainCode = account.chaincode.toByteArray(),
            useInfo = URCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
            origin = URKeypath(taprootPath, fingerprintOf(master), 3),
            children = null,
            parentFingerprint = null
        )
    }

    private fun cryptoOutput(
        master: DeterministicWallet.ExtendedPrivateKey,
        vararg scripts: ScriptExpression = arrayOf(ScriptExpression.TAPROOT)
    ): CryptoOutput {
        val account = master.derivePrivateKey(accountPath).extendedPublicKey
        return CryptoOutput(
            scripts.toList(),
            CryptoHDKey(
                privateKey = false,
                key = account.publickeybytes.toByteArray(),
                chainCode = account.chaincode.toByteArray(),
                useInfo = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
                origin = CryptoKeypath(taprootPath, fingerprintOf(master), 3),
                children = null,
                parentFingerprint = null
            )
        )
    }

    private fun classify(ur: UR) = ScanPayloadClassifier.classify(AssembledQR.Ur(ur, isMultipart = false))

    /** [descriptor] by every transport that carries descriptor text, alone and next to one that is fine. */
    private fun everyTransport(descriptor: String): List<Pair<String, ScannedPayload>> {
        val good = withChecksum("tr($ourKey/<0;1>/*)")
        val line = withChecksum(descriptor)
        val text = listOf("\n", "\r\n", "\r").flatMap { end ->
            val name = end.replace("\r", "CR").replace("\n", "LF")
            listOf("after a good line, $name" to "$good$end$line", "before a good line, $name" to "$line$end$good")
        } + listOf("plain" to descriptor, "with its checksum" to line, "after a comment" to "# Taproot wallet\n$line")
        return text.map { (label, content) -> "text $label" to ScanPayloadClassifier.classifyText(content) } + listOf(
            "BBQr text" to ScanPayloadClassifier.classify(AssembledQR.BBQr(FileType.UnicodeText, line.encodeToByteArray(), numParts = 1)),
            "ur:bytes" to classify(UR.fromBytes(line.encodeToByteArray())),
            "ur:output-descriptor" to classify(UROutputDescriptor(descriptor).toUR()),
            "ur:account-descriptor" to classify(
                URAccountDescriptor(
                    fingerprint.hexToByteArray(),
                    listOf(UROutputDescriptor("tr($ourKey/<0;1>/*)"), UROutputDescriptor(descriptor))
                ).toUR()
            )
        )
    }

    private fun assertRefused(label: String, payload: ScannedPayload) {
        assertTrue("$label: $payload", payload is ScannedPayload.Invalid)
        assertEquals(label, InvalidKind.EXTENDED_KEY, (payload as ScannedPayload.Invalid).kind)
        assertTrue("$label: ${payload.reason}", payload.reason.startsWith("This taproot descriptor isn't just one key."))
    }

    // ==================== One descriptor ====================

    @Test
    fun everyTransportTakesASingleKeyDescriptor_control() {
        for ((label, payload) in everyTransport("tr($ourKey/<0;1>/*)")) {
            assertTrue("$label: $payload", payload is ScannedPayload.ExtendedKeys)
            val layout = layout(payload)
            assertTrue(label, layout.shown.all { it.verdict(checked).tone == KeyVerdictTone.MATCH } && layout.more.isEmpty())
        }
    }

    @Test
    fun everyTransportRefusesAScriptTreeOrASecondKey() {
        val descriptors = listOf(
            "tr($theirKey/<0;1>/*,pk($ourKey/<0;1>/*))",
            "tr($ourKey/<0;1>/*,{pk($theirKey/<0;1>/*),pk($theirKey/<2;3>/*)})",
            // Their key as 64 hex characters (BIP-386), so the only extended key is ours
            "tr($ourKey/<0;1>/*,pk(669b8afcec803a0d323e9a17f3ea8e68e8abe5a278020a929adbec52421adbd0))",
            "tr(musig($ourKey,$theirKey)/<0;1>/*)",
            "tr(musig($ourKey/<0;1>/*,$theirKey/<0;1>/*))"
        )
        for (descriptor in descriptors) {
            for ((label, payload) in everyTransport(descriptor)) assertRefused("$label: ${descriptor.take(12)}", payload)
        }
    }

    /** An `output-descriptor` may also name its keys by position (BCR-2023-010), in the leaf too. */
    @Test
    fun aUrOutputDescriptorWithItsKeysInARecordIsRefusedToo() {
        val keys = listOf(urKey(ours), urKey(theirs))
        assertTrue(classify(UROutputDescriptor("tr(@0)", keys = keys.take(1)).toUR()) is ScannedPayload.ExtendedKeys)
        for (source in listOf("tr(@1,pk(@0))", "tr(@0/<0;1>/*,{pk(@1/<0;1>/*),pk(@1/<2;3>/*)})", "tr(musig(@0,@1)/<0;1>/*)")) {
            assertRefused(source, classify(UROutputDescriptor(source, keys = keys).toUR()))
        }
    }

    /**
     * BIP-386's vector for `tr(KEY, TREE)`, with its private keys written as public ones. Its first
     * script is another one than the internal key alone gives, which the key details used to show.
     */
    @Test
    fun theBip386VectorWithAScriptTreeIsRefused() {
        val (_, key) = DeterministicWallet.ExtendedPrivateKey.decode(
            "xprvA1RpRA33e1JQ7ifknakTFpgNXPmW2YvmhqLQYMmrj4xJXXWYpDPS3xz7iAxn8L39njGVyuoseXzU6rcxFLJ8HFsTjSyQbLYnMpCqE2VbFWc"
        )
        val xpub = key.extendedPublicKey.encode(DeterministicWallet.xpub)
        assertRefused("BIP-386", ScanPayloadClassifier.classifyText(withChecksum("tr($xpub/0/*,pk($xpub/1/*))")))

        val alone = ScanPayloadClassifier.classifyText(withChecksum("tr($xpub/0/*)")) as ScannedPayload.ExtendedKeys
        val receive = (ScannedKeyAddresses.of(alone.keys.single()) as KeyAddresses.Derived).receive
        val script = Bitcoin.addressToPublicKeyScript(Block.LivenetGenesisBlock.hash, receive).right!!
        assertNotEquals("512078bc707124daa551b65af74de2ec128b7525e10f374dc67b64e00ce0ab8b3e12", Script.write(script).toHexString())
    }

    /** BIP-390's vectors with extended keys. Nobody spends from `musig()` alone, so the reason may not say so. */
    @Test
    fun theBip390VectorsAreRefusedWithoutSayingTheOtherKeysCanSpendAlone() {
        val a = "xpub6ERApfZwUNrhLCkDtcHTcxd75RbzS1ed54G1LkBUHQVHQKqhMkhgbmJbZRkrgZw4koxb5JaHWkY4ALHY2grBGRjaDMzQLcgJvLJuZZvRcEL"
        val b = "xpub68NZiKmJWnxxS6aaHmn81bvJeTESw724CRDs6HbuccFQN9Ku14VQrADWgqbhhTHBaohPX4CjNLf9fq9MYo6oDaPPLPxSb7gwQN3ih19Zm4Y"
        val hex = "f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9"
        val vectors = listOf(
            "tr(musig($a,$b)/0/*,pk($hex))",
            "tr($hex,pk(musig($a,$b)/0/*))",
            "tr(musig($a/1,$a/1)/2)"
        )
        for (vector in vectors) {
            val payload = ScanPayloadClassifier.classifyText(withChecksum(vector))
            assertRefused(vector, payload)
            assertFalse(vector, (payload as ScannedPayload.Invalid).reason.contains("can spend too"))
        }
    }

    // ==================== Several descriptors ====================

    private fun layout(payload: ScannedPayload): KeyCheckLayout {
        assertTrue("expected keys, got $payload", payload is ScannedPayload.ExtendedKeys)
        return arrangeKeyChecks(ExtendedKeyChecker.check((payload as ScannedPayload.ExtendedKeys).keys, wallet))
    }

    private fun export(vararg descriptors: String) =
        ScanPayloadClassifier.classifyText(descriptors.joinToString("\n") { withChecksum(it) })

    private fun assertCautioned(label: String, payload: ScannedPayload, foreignTone: KeyVerdictTone = KeyVerdictTone.NOT_OURS) {
        val layout = layout(payload)
        val verdicts = layout.shown.map { it.verdict(checked) }
        assertEquals(label, listOf(KeyVerdictTone.CAUTION, foreignTone), verdicts.map { it.tone })
        assertTrue("$label: ${verdicts.first().issues}", verdicts.first().issues.single().startsWith("This QR code also holds a key"))
        assertTrue(label, layout.more.isEmpty())
    }

    /** Used to read "Matches this wallet", with the other key folded under "1 more key, not from this wallet". */
    @Test
    fun aReceiveOrChangeDescriptorWithAForeignKeyCautionsTheMatch() {
        assertCautioned("their change", export("tr($ourKey/0/*)", "tr($theirKey/1/*)"))
        assertCautioned("their receive", export("tr($theirKey/0/*)", "tr($ourKey/1/*)"))
        assertCautioned("their receive and change, listed first", export("tr($theirKey/<0;1>/*)", "tr($ourKey/<0;1>/*)"))
        // Under our fingerprint, it is also told apart as forged
        assertCautioned("forged", export("tr($ourKey/0/*)", "tr([$fingerprint/86h/0h/0h]$theirKey/1/*)"), KeyVerdictTone.MISMATCH)
    }

    /** A UR account's descriptors all come from its one master key (BCR-2023-019), so another's is no part of it. */
    @Test
    fun aUrAccountWithAForeignKeyCautionsTheMatch() {
        val account = URAccountDescriptor(
            fingerprint.hexToByteArray(),
            listOf(UROutputDescriptor("tr(@0)", keys = listOf(urKey(ours))), UROutputDescriptor("tr(@0)", keys = listOf(urKey(theirs))))
        )
        assertCautioned("ur:account-descriptor", classify(account.toUR()))
        assertCautioned(
            "ur:crypto-account",
            classify(CryptoAccount(fingerprint.hexToByteArray(), listOf(cryptoOutput(ours), cryptoOutput(theirs))).toUR())
        )
    }

    /**
     * A descriptor the scanner can't check was left out of an account without a word, so our
     * receiving key beside somebody else's change still read "Matches this wallet".
     */
    @Test
    fun aUrAccountWithADescriptorThatCantBeCheckedIsRefused() {
        fun assertAccountRefused(label: String, ur: UR) {
            val payload = classify(ur)
            assertTrue("$label: $payload", payload is ScannedPayload.Invalid)
            assertEquals(label, InvalidKind.EXTENDED_KEY, (payload as ScannedPayload.Invalid).kind)
            assertTrue("$label: ${payload.reason}", payload.reason.startsWith("This account export holds a descriptor"))
        }
        val master = fingerprint.hexToByteArray()
        for (other in listOf("rawtr($theirKey/1/*)", "pk($theirKey/1/*)", "wsh(pk($theirKey/1/*))", "wsh(multi(1,$ourKey/1/*,$theirKey/1/*))", "# a comment")) {
            assertAccountRefused(
                other, URAccountDescriptor(master, listOf(UROutputDescriptor("tr($ourKey/0/*)"), UROutputDescriptor(other))).toUR()
            )
        }
        val theirPublicKey = theirs.derivePrivateKey(accountPath).publicKey.value.toByteArray()
        val ecKey = CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), CryptoECKey(curve = null, privateKey = null, data = theirPublicKey))
        assertAccountRefused("EC key", CryptoAccount(master, listOf(cryptoOutput(ours), ecKey)).toUR())
    }

    /** Cosigner keys give no addresses, so an account with them is still checked, however a signer tags them. */
    @Test
    fun aUrAccountsCosignerKeysAreLeftOut() {
        val cosigners = listOf(
            arrayOf(ScriptExpression.SCRIPT_HASH),
            arrayOf(ScriptExpression.WITNESS_SCRIPT_HASH),
            arrayOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_SCRIPT_HASH),
            arrayOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.COSIGNER)
        ).map { cryptoOutput(ours, *it) }
        val layout = layout(classify(CryptoAccount(fingerprint.hexToByteArray(), listOf(cryptoOutput(ours)) + cosigners).toUR()))
        assertEquals(listOf(KeyVerdictTone.MATCH), layout.shown.map { it.verdict(checked).tone })
        assertTrue(layout.more.isEmpty())
    }

    @Test
    fun theCautionAddsToTheKeysOwnIssues() {
        val keys = (export("wpkh($ourKey/0/*)", "wpkh($theirKey/1/*)") as ScannedPayload.ExtendedKeys).keys
        assertEquals(
            listOf(KeyOwnership.WalletAccount(setOf(KeyIssue.ADDRESS_TYPE, KeyIssue.FOREIGN_KEY)), KeyOwnership.NotOurs),
            ExtendedKeyChecker.check(keys, wallet).map { it.ownership }
        )
    }

    /** What coordinators and signers really export, all from this wallet's seed: no caution. */
    @Test
    fun exportsOfOneSeedStillMatch() {
        fun key(path: String) = "[$fingerprint/${path.removePrefix("m/").replace('\'', 'h')}]${xpub(ours, path)}"
        val exports = listOf(
            "receive and change" to export("tr($ourKey/0/*)", "tr($ourKey/1/*)"),
            "Sparrow's three" to export("tr($ourKey/<0;1>/*)", "tr($ourKey/0/*)", "tr($ourKey/1/*)"),
            "every address type" to export(
                "pkh(${key("m/44'/0'/0'")}/<0;1>/*)",
                "sh(wpkh(${key("m/49'/0'/0'")}/<0;1>/*))",
                "wpkh(${key("m/84'/0'/0'")}/<0;1>/*)",
                "tr($ourKey/<0;1>/*)"
            )
        )
        for ((label, payload) in exports) {
            val layout = layout(payload)
            assertTrue(label, layout.shown.all { it.verdict(checked).tone == KeyVerdictTone.MATCH })
            assertTrue(label, layout.more.all { it.ownership is KeyOwnership.SameSeed })
        }
    }

    /** BCR-2023-019's own example: a signer's whole account, its multisig cosigner keys included. */
    @Test
    fun theAccountDescriptorSpecsExampleStillMatchesItsSeed() {
        val seed = "shield group erode awake lock sausage cash glare wave crew flame glove".split(" ")
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(seed, ""))
        val sources = listOf(
            "pkh([37b5eed4/44'/0'/0']xpub6CnQkivUEH9bSbWVWfDLCtigKKgnSWGaVSRyCbN2QNBJzuvHT1vUQpgSpY1NiVvoeNEuVwk748Cn9G3NtbQB1aGGsEL7aYEnjVWgjj9tefu)",
            "sh(wpkh([37b5eed4/49'/0'/0']xpub6CtR1iF4dZPkEyXDwVf3HE74tSwXNMcHtBzX4gwz2UnPhJ54Jz5unHx2syYCCDkvVUmsmoYTmcaHXe1wJppvct4GMMaN5XAbRk7yGScRSte))",
            "wpkh([37b5eed4/84'/0'/0']xpub6BkU445MSEBXbPjD3g2c2ch6mn8yy1SXXQUM7EwjgYiq6Wt1NDwDZ45npqWcV8uQC5oi2gHuVukoCoZZyT4HKq8EpotPMqGqxdZRuapCQ23)",
            "sh(cosigner([37b5eed4/45']xpub68JFLJTH96GUqC6SoVw5c2qyLSt776PGu5xde8ddVACuPYyarvSL827TbZGavuNbKQ8DG3VP9fCXPhQRBgPrS4MPG3zaZgwAGuPHYvVuY9X))",
            "sh(wsh(cosigner([37b5eed4/48'/0'/0'/1']xpub6EC9f7mLFJQoPaqDJ72Zbv67JWzmpXvCYQSecER9GzkYy5eWLsVLbHnxoAZ8NnnsrjhMLduJo9dG6fNQkmMFL3Qedj2kf5bEy5tptHPApNf)))",
            "wsh(cosigner([37b5eed4/48'/0'/0'/2']xpub6EC9f7mLFJQoRQ6qiTvWQeeYsgtki6fBzSUgWgUtAujEMtAfJSAn3AVS4KrLHRV2hNX77YwNkg4azUzuSwhNGtcq4r2J8bLGMDkrQYHvoed))",
            "tr([37b5eed4/86'/0'/0']xpub6DAvL2L5bgGSpDygSQUDpjwE47saoMk2rSRtYhN7Dma7HvnFLTXNrcSC1AmEN8G2SCD958bUwgc6Bew4sAFa2kqYynF8Rmu6P5jMt2FDPtm)"
        )
        val account = URAccountDescriptor("37b5eed4".hexToByteArray(), sources.map { UROutputDescriptor(it) })
        val keys = (classify(account.toUR()) as ScannedPayload.ExtendedKeys).keys
        assertEquals(
            listOf(
                KeyOwnership.SameSeed(KeyPath("m/44'/0'/0'"), emptySet()),
                KeyOwnership.SameSeed(KeyPath("m/49'/0'/0'"), emptySet()),
                KeyOwnership.SameSeed(KeyPath("m/84'/0'/0'"), emptySet()),
                KeyOwnership.WalletAccount(emptySet())
            ),
            ExtendedKeyChecker.check(keys, KeyCheckWallet(master, accountPath, ScriptType.P2TR, isTestnet = false)).map { it.ownership }
        )
    }
}
