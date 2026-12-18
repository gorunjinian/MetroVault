package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The multisig import reads a descriptor by its grammar and takes it only when it registers the
 * keys and script a descriptor parser (Bitcoin Core, Sparrow) reads from the same text; anything
 * else is refused. Coordinator exports keep importing, and reading is linear in the text.
 */
class StrictMultisigDescriptorTest {

    private class Signer(val words: String, coin: Int = 0, accountIndex: Int = 0) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val fingerprint = "%08x".format(master.fingerprint())
        val path = "48'/$coin'/$accountIndex'/2'"
        val account: DeterministicWallet.ExtendedPublicKey = DeterministicWallet.publicKey(master.derivePrivateKey(KeyPath("m/$path")))
        val xpub: String = account.encode(if (coin == 1) DeterministicWallet.tpub else DeterministicWallet.xpub)
        fun key(suffix: String = "/<0;1>/*", origin: Boolean = true) = (if (origin) "[$fingerprint/$path]" else "") + xpub + suffix
        fun child(branch: Long, index: Long): PublicKey = account.derivePublicKey(listOf(branch, index)).publicKey
    }

    // BIP-39 test vectors only
    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val c = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

    private val parser = MultisigDescriptorParser()

    private fun wsh(m: Int, vararg keys: String, fn: String = "sortedmulti") = "wsh($fn($m,${keys.joinToString(",")}))"

    private fun parse(text: String) = parser.parse(text, listOf(a.fingerprint))

    private fun parseOk(text: String): MultisigDescriptorParser.ParsedMultisig = when (val r = parse(text)) {
        is Result.Success -> r.value
        is Result.Error -> throw AssertionError("refused: ${r.error}\n$text")
    }

    private fun assertRefused(label: String, text: String, because: String? = null) {
        val r = parse(text)
        assertTrue("$label: imported as ${(r as? Result.Success)?.value?.config?.let { "${it.m}-of-${it.n} ${it.scriptType}" }}", r is Result.Error)
        if (because != null) assertTrue("$label: ${(r as Result.Error).error}", because in r.error)
    }

    private fun firstAddress(config: MultisigConfig): String =
        (MultisigAddressService().generateMultisigAddress(config, 0, isChange = false, isTestnet = config.isTestnet()) as Result.Success).value.address

    /** The P2WSH address of [keys] (already the child keys), by vaultovich alone. */
    private fun p2wsh(m: Int, keys: List<PublicKey>, sorted: Boolean = true): String {
        val ordered = if (sorted) keys.sortedBy { it.value.toHex() } else keys
        val script = Script.pay2wsh(Script.createMultiSigMofN(m, ordered))
        return (Bitcoin.addressFromPublicKeyScript(BitcoinUtils.getChainHash(false), script) as Either.Right).value
    }

    // ==================== What a descriptor parser reads differently is refused ====================

    @Test
    fun aKeyWithoutAnOriginIsRefusedRatherThanDropped() {
        // Valid BIP-380, a 2-of-3; it used to import as a 2-of-2 of the other two keys
        assertRefused("origin-less key", wsh(2, a.key(), b.key(origin = false), c.key()), "Key 2 has no origin")
    }

    @Test
    fun anEmptyKeyPlaceIsCalledMissingNotOriginless() {
        // What a QR code's key that couldn't be written leaves behind
        assertRefused("empty middle key", wsh(2, a.key(), "", c.key()), "Key 2 is missing")
        assertRefused("empty last key", wsh(2, a.key(), c.key(), ""), "Key 3 is missing")
    }

    @Test
    fun branchesOtherThanReceiveAndChangeAreRefused() {
        assertRefused("<2;3>", wsh(2, a.key(), c.key("/<2;3>/*")))
        assertRefused("/0/* and /1/* in one descriptor", wsh(2, a.key("/0/*"), c.key("/1/*")))
        assertRefused("no wildcard", wsh(2, a.key("/0/0"), c.key("/0/0")))
        // In text, a key with no branches is one fixed key (BIP-380), not a wallet's chains
        assertRefused("no branches", wsh(2, a.key(""), c.key("")))
        assertRefused("hardened wildcard", wsh(2, a.key("/<0;1>/*'"), c.key("/<0;1>/*'")))
    }

    @Test
    fun aScriptOtherThanMultiIsRefused() {
        // B alone can spend from or_d(pk(B),multi(2,A,C))
        assertRefused("or_d", "wsh(or_d(pk(${b.key()}),multi(2,${a.key()},${c.key()})))")
        assertRefused("tr()", "tr(sortedmulti(2,${a.key()},${c.key()}))")
        assertRefused("no wrapper", "sortedmulti(2,${a.key()},${c.key()})")
    }

    @Test
    fun textAfterTheDescriptorIsRefused() {
        assertRefused("a second multi", "wsh(sortedmulti(2,${c.key()},${a.key()}),multi(1,zz))")
        assertRefused("trailing text", wsh(2, a.key(), c.key()) + "garbage")
        assertRefused("a line of other text", wsh(2, a.key(), c.key()) + "\nnot a descriptor")
    }

    @Test
    fun repeatedKeysAndMixedNetworksAreRefused() {
        assertRefused("the same key twice", wsh(2, a.key(), a.key()))
        assertRefused("a tpub beside an xpub", wsh(2, a.key(), Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong", coin = 1).key()))
        // The wallet's network is read from paths too: a mainnet key at coin type 1' would show testnet addresses
        assertRefused("a mainnet key at a testnet path", wsh(2, a.key(), "[${c.fingerprint}/48'/1'/0'/2']${c.xpub}/<0;1>/*"))
        // ...and testnet keys at coin type 0' would show testnet addresses for a mainnet path
        fun tpubAt(signer: Signer, path: String) = "[${signer.fingerprint}/$path]${signer.account.encode(DeterministicWallet.tpub)}/<0;1>/*"
        assertRefused("testnet keys at 48'/0'", wsh(2, tpubAt(a, "48'/0'/0'/2'"), tpubAt(c, "48'/0'/0'/2'")), "testnet key at a mainnet path")
        assertRefused("testnet keys at 87'/0'", wsh(2, tpubAt(a, "87'/0'/0'"), tpubAt(c, "87'/0'/0'")), "testnet key at a mainnet path")
        // Testnet keys at coin type 1' are a testnet wallet
        val testnet = listOf(a, c).map { Signer(it.words, coin = 1) }
        assertTrue(parseOk(wsh(2, *testnet.map { it.key() }.toTypedArray())).config.isTestnet())
    }

    @Test
    fun aSetupFileWhoseKeysAndPathsNameDifferentNetworksIsRefused() {
        fun file(derivation: String, keys: List<Pair<String, String>>) =
            (listOf("Name: Vault", "Policy: 2 of 2", "Format: P2WSH", "Derivation: $derivation") +
                keys.map { "${it.first}: ${it.second}" }).joinToString("\n")
        val mainnet = listOf(a, c).map { it.fingerprint to it.xpub }
        val testnet = listOf(a, c).map { it.fingerprint to it.account.encode(DeterministicWallet.tpub) }
        assertEquals(MultisigSetupFormat.SETUP_FILE, parseOk(file("m/48'/0'/0'/2'", mainnet)).sourceFormat)
        assertRefused("mainnet keys under m/48'/1'", file("m/48'/1'/0'/2'", mainnet), "mainnet key at a testnet path")
        assertRefused("testnet keys under m/48'/0'", file("m/48'/0'/0'/2'", testnet), "testnet key at a mainnet path")
        // The network check reads the path as text, so 01' and 00' can't stand in for 1' and 0'
        assertRefused("mainnet keys under m/48'/01'", file("m/48'/01'/0'/2'", mainnet), "Invalid derivation path")
        assertRefused("testnet keys under m/48'/00'", file("m/48'/00'/0'/2'", testnet), "Invalid derivation path")
    }

    @Test
    fun aSetupFileWrittenWithCapitalHStoresADescriptorThatImportsAgain() {
        // BIP-380 takes ' or h as the hardened mark, not H. The setup file's path is the
        // stored descriptor's, which is the wallet's "Descriptor" export.
        val file = listOf(
            "Name: Vault", "Policy: 2 of 2", "Format: P2WSH", "Derivation: m/48H/0H/0H/2H",
            "${a.fingerprint}: ${a.xpub}", "${c.fingerprint}: ${c.xpub}"
        ).joinToString("\n")
        val imported = parseOk(file).config
        assertEquals(listOf("48h/0h/0h/2h", "48h/0h/0h/2h"), imported.cosigners.map { it.derivationPath })
        assertTrue(imported.rawDescriptor, "48h/0h/0h/2h" in imported.rawDescriptor)

        val again = parseOk(imported.rawDescriptor)
        assertEquals(MultisigSetupFormat.DESCRIPTOR, again.sourceFormat)
        assertEquals(imported.cosigners, again.config.cosigners)
        assertEquals(p2wsh(2, listOf(a.child(0, 0), c.child(0, 0))), firstAddress(again.config))
    }

    @Test
    fun anOriginMustBeAKeyPath() {
        assertRefused("a letter in the path", wsh(2, a.key(), "[${c.fingerprint}/48'/0'/0'/2'/x]${c.xpub}/<0;1>/*"))
        assertRefused("an index of 2^31", wsh(2, a.key(), "[${c.fingerprint}/48'/0'/0'/2147483648]${c.xpub}/<0;1>/*"))
        assertRefused("a short fingerprint", wsh(2, a.key(), "[${c.fingerprint.take(6)}/48'/0'/0'/2']${c.xpub}/<0;1>/*"))
        // BIP-380 marks a hardened step with ' or h; it lists H among its invalid examples
        assertRefused("H as the hardened mark", wsh(2, "[${a.fingerprint}/48H/0H/0H/2H]${a.xpub}/<0;1>/*", "[${c.fingerprint}/48H/0H/0H/2H]${c.xpub}/<0;1>/*"))
        // Paths are compared as text (the network check, one wallet's descriptors), so an index
        // has one spelling: a mainnet key at 01' would pass for coin type 0' there
        assertRefused("a leading zero in the coin type", wsh(2, a.key(), "[${c.fingerprint}/48'/01'/0'/2']${c.xpub}/<0;1>/*"), "leading zero")
        assertRefused("a leading zero in the purpose", wsh(2, a.key(), "[${c.fingerprint}/048'/0'/0'/2']${c.xpub}/<0;1>/*"), "leading zero")
        val testnet = listOf(a, c).map { "[${it.fingerprint}/48'/1'/0'/2']${it.account.encode(DeterministicWallet.tpub)}/<0;1>/*" }
        assertRefused("a testnet key at 00'", wsh(2, testnet[0], testnet[1].replace("/48'/1'/", "/48'/00'/")), "leading zero")
    }

    @Test
    fun invalidAndPrivateKeysAreRefused() {
        // BIP-32 test vector 5: a public key off the curve
        val offCurve = "xpub661MyMwAqRbcEYS8w7XLSVeEsBXy79zSzH1J8vCdxAZningWLdN3zgtU6Q5JXayek4PRsn35jii4veMimro1xefsM58PgBMrvdYre8QyULY"
        assertRefused("off-curve key", wsh(1, a.key(), "[00000001/48'/0'/0'/2']$offCurve/<0;1>/*"))
        val xprv = DeterministicWallet.generate(MnemonicCode.toSeed("legal winner thank year wave sausage worth useful legal winner thank yellow".split(" "), ""))
            .derivePrivateKey(KeyPath("m/${b.path}")).encode(DeterministicWallet.xprv)
        assertRefused("private key", wsh(1, a.key(), "[${b.fingerprint}/${b.path}]$xprv/<0;1>/*"))
    }

    @Test
    fun keyCountsStayWithinWhatTheScriptCanHold() {
        val sixteen = (0 until 16).map { Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", accountIndex = it) }
        // A 16-key P2SH redeem script is 547 bytes, over the 520-byte limit: unspendable
        assertRefused("16 keys in sh()", "sh(sortedmulti(2,${sixteen.joinToString(",") { it.key() }}))")
        val seventeen = sixteen + Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
        assertRefused("17 keys in wsh()", wsh(2, *seventeen.map { it.key() }.toTypedArray()))
        assertEquals(16, parseOk(wsh(2, *sixteen.map { it.key() }.toTypedArray())).config.n)
        assertEquals(15, parseOk("sh(sortedmulti(2,${sixteen.take(15).joinToString(",") { it.key() }}))").config.n)
    }

    @Test
    fun aChangeDescriptorAloneIsRefused() {
        assertRefused("/1/* only", wsh(2, a.key("/1/*"), c.key("/1/*")))
    }

    @Test
    fun descriptorsOfDifferentWalletsInOneTextAreRefused() {
        assertRefused("two wallets", wsh(2, a.key(), c.key()) + "\n" + wsh(2, a.key(), b.key()))
    }

    // ==================== What is read, is read exactly ====================

    @Test
    fun receiveAndChangeFormsRegisterTheSameWallet() {
        val correct = p2wsh(2, listOf(a.child(0, 0), c.child(0, 0)))
        for (text in listOf(
            wsh(2, a.key(), c.key()),
            wsh(2, a.key("/0/*"), c.key("/0/*")),
            wsh(2, a.key("/0/*"), c.key("/0/*")) + "\n" + wsh(2, a.key("/1/*"), c.key("/1/*"))
        )) {
            val config = parseOk(text).config
            assertEquals(text, 2, config.n)
            assertEquals(text, correct, firstAddress(config))
        }
    }

    @Test
    fun theStoredDescriptorIsTheReceiveOneWhateverTheOrder() {
        val receive = wsh(2, a.key("/0/*"), c.key("/0/*"))
        val change = wsh(2, a.key("/1/*"), c.key("/1/*"))
        val both = wsh(2, a.key(), c.key())
        assertEquals(receive, parseOk("$change\n$receive").config.rawDescriptor)
        assertEquals(both, parseOk("$change\n$receive\n$both").config.rawDescriptor)
    }

    @Test
    fun multiKeepsTheDescriptorsKeyOrder() {
        val config = parseOk(wsh(2, c.key(), a.key(), fn = "multi")).config
        assertEquals(p2wsh(2, listOf(c.child(0, 0), a.child(0, 0)), sorted = false), firstAddress(config))
    }

    @Test
    fun eachWrapperGivesItsScriptType() {
        val keys = "${a.key()},${c.key()}"
        assertEquals(MultisigScriptType.P2WSH, parseOk("wsh(sortedmulti(2,$keys))").config.scriptType)
        assertEquals(MultisigScriptType.P2SH_P2WSH, parseOk("sh(wsh(sortedmulti(2,$keys)))").config.scriptType)
        assertEquals(MultisigScriptType.P2SH, parseOk("sh(sortedmulti(2,$keys))").config.scriptType)
    }

    @Test
    fun theChecksumIsCheckedWhenPresent() {
        val body = wsh(2, a.key(), c.key())
        parseOk("$body#${Descriptor.checksum(body)}")
        parseOk(body)
        assertRefused("wrong checksum", "$body#aaaaaaaa")
    }

    // ==================== Coordinator exports ====================

    @Test
    fun sparrowsDescriptorExportImports() {
        // Sparrow's Output Descriptor export: receive and change, receive, then change, with comments
        fun checksummed(d: String) = "$d#${Descriptor.checksum(d)}"
        val keysH = listOf(a, c).map { "[${it.fingerprint}/48h/0h/0h/2h]${it.xpub}" }
        val export = "# Receive and change descriptor:\n" +
            checksummed("wsh(sortedmulti(2,${keysH.joinToString(",") { "$it/<0;1>/*" }}))") + "\n\n\n" +
            "# Receive descriptor:\n" +
            checksummed("wsh(sortedmulti(2,${keysH.joinToString(",") { "$it/0/*" }}))") + "\n\n" +
            "# Change descriptor:\n" +
            checksummed("wsh(sortedmulti(2,${keysH.joinToString(",") { "$it/1/*" }}))") + "\n"
        val parsed = parseOk(export)
        assertEquals(MultisigSetupFormat.DESCRIPTOR, parsed.sourceFormat)
        assertEquals(p2wsh(2, listOf(a.child(0, 0), c.child(0, 0))), firstAddress(parsed.config))
        assertTrue(parsed.config.rawDescriptor.contains("/<0;1>/*"))
    }

    @Test
    fun aJsonExportImportsWithItsChecksumAndScript() {
        // Specter-style wallet file, as Sparrow also writes it
        val body = "sh(wsh(sortedmulti(2,${a.key()},${c.key()})))"
        val descriptor = "$body#${Descriptor.checksum(body)}"
        val json = """{"label": "Vault", "blockheight": 0, "descriptor": "$descriptor", "devices": [{"type": "other", "label": "A"}]}"""
        val config = parseOk(json).config
        assertEquals(MultisigScriptType.P2SH_P2WSH, config.scriptType)
        assertEquals(descriptor, config.rawDescriptor)
    }

    @Test
    fun aBsmsTemplateImports() {
        // Nunchuk and BIP-129 coordinators write the keys of a BSMS record as a template
        val record = "BSMS 1.0\n${wsh(2, a.key("/**"), c.key("/**"))}\n/0/*,/1/*\n${p2wsh(2, listOf(a.child(0, 0), c.child(0, 0)))}"
        val parsed = parseOk(record)
        assertEquals(MultisigSetupFormat.BSMS, parsed.sourceFormat)
        assertEquals(p2wsh(2, listOf(a.child(0, 0), c.child(0, 0))), firstAddress(parsed.config))
        assertRefused("a template outside BSMS", wsh(2, a.key("/**"), c.key("/**")))
    }

    @Test
    fun aWalletImportedFromABsmsTemplateStoresADescriptorThatImportsAgain() {
        // The stored descriptor is the wallet's "Descriptor" export, so a template's keys are
        // stored with the branches they expand to, and a checksum is recomputed
        val receive = p2wsh(2, listOf(a.child(0, 0), c.child(0, 0)))
        val template = wsh(2, a.key("/**"), c.key("/**"))
        val expanded = wsh(2, a.key(), c.key())
        for ((line, expected) in listOf(
            template to expanded,
            "$template#${Descriptor.checksum(template)}" to "$expanded#${Descriptor.checksum(expanded)}"
        )) {
            val stored = parseOk("BSMS 1.0\n$line\n/0/*,/1/*\n$receive").config.rawDescriptor
            assertEquals(expected, stored)
            val again = parseOk(stored)
            assertEquals(MultisigSetupFormat.DESCRIPTOR, again.sourceFormat)
            assertEquals(receive, firstAddress(again.config))
        }
    }

    @Test
    fun aBsmsRecordWithNoPathRestrictionsUsesItsDescriptorsBranches() {
        // BIP-129 pairs "No path restrictions" with a descriptor written out in full, whose own
        // branches then apply; branches the wallet doesn't derive are refused, whatever the address
        val receive = p2wsh(2, listOf(a.child(0, 0), c.child(0, 0)))
        assertEquals(MultisigSetupFormat.BSMS, parseOk("BSMS 1.0\n${wsh(2, a.key(), c.key())}\nNo path restrictions\n$receive").sourceFormat)
        assertRefused(
            "<2;3> with no path restrictions",
            "BSMS 1.0\n${wsh(2, a.key("/<2;3>/*"), c.key("/<2;3>/*"))}\nNo path restrictions\n$receive"
        )
    }

    // ==================== Linear reading ====================

    /** [parse] of [text] on a daemon thread, or null if it hasn't returned after [millis]. */
    private fun parseWithin(millis: Long, text: String): Result<MultisigDescriptorParser.ParsedMultisig, String>? {
        var result: Result<MultisigDescriptorParser.ParsedMultisig, String>? = null
        val done = CountDownLatch(1)
        Thread { try { result = parse(text) } finally { done.countDown() } }.apply { isDaemon = true }.start()
        return if (done.await(millis, TimeUnit.MILLISECONDS)) result else null
    }

    @Test
    fun textOverTheLengthBoundIsRefusedBeforeItIsRead() {
        // 200,000 characters of "[aaaaaaaa/" with no "]"
        val text = "wsh(multi(2," + "[aaaaaaaa/".repeat(20_000)
        val result = parseWithin(3_000, text)
        assertTrue("parse did not return within 3 s", result != null)
        assertTrue("$result", result is Result.Error && "too long" in result.error)
    }

    @Test
    fun readingUpToTheLengthBoundIsLinear() {
        // Under the 32 KiB bound, each text is read to its end: a key's Base58 run, which is
        // refused by its length before any decoding, and an origin of 16,300 steps
        val longKey = "wsh(multi(1,[aaaaaaaa/48'/0'/0'/2']" + "2".repeat(32_600) + "/0/*))"
        val longOrigin = "wsh(multi(1,[aaaaaaaa" + "/0".repeat(16_300)
        for ((label, text) in listOf("a 32,600-character key" to longKey, "a 16,300-step origin" to longOrigin)) {
            assertTrue("premise: $label is under the bound", text.length <= 32 * 1024)
            val result = parseWithin(1_000, text)
            assertTrue("parse of $label did not return within 1 s", result != null)
            assertTrue("$label: $result", result is Result.Error)
        }
        val keyRefusal = (parse(longKey) as Result.Error).error
        assertTrue(keyRefusal, "Key 1 isn't a valid extended public key" in keyRefusal)
    }
}
