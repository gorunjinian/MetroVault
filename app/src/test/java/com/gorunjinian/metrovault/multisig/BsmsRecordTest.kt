package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BSMS (BIP-129) descriptor records: the first address is mandatory and must be the wallet's
 * (bech32 in either case, Base58 exactly), and the path restrictions are honoured as BIP-129
 * defines them, or the record is refused.
 */
class BsmsRecordTest {

    private val parser = MultisigDescriptorParser()

    private class Signer(words: String, scriptPath: String, testnet: Boolean = false) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val fingerprint = "%08x".format(master.fingerprint())
        val path = "48'/${if (testnet) 1 else 0}'/0'/$scriptPath"
        val xpub: String = DeterministicWallet.publicKey(master.derivePrivateKey(KeyPath("m/$path")))
            .encode(if (testnet) DeterministicWallet.tpub else DeterministicWallet.xpub)
        fun key(suffix: String) = "[$fingerprint/$path]$xpub$suffix"
    }

    // BIP-39 test vectors only
    private val abandon = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val legal = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private val letter = "letter advice cage absurd amount doctor acoustic avoid letter advice cage above"

    private val a = Signer(abandon, "2'")
    private val b = Signer(legal, "2'")
    private val c = Signer(letter, "2'")

    private fun wsh(vararg keys: String) = "wsh(sortedmulti(2,${keys.joinToString(",")}))"

    private val descriptor = wsh(a.key("/<0;1>/*"), b.key("/<0;1>/*"))
    private val template = wsh(a.key("/**"), b.key("/**"))

    private fun parse(text: String) = parser.parse(text, listOf(a.fingerprint))

    private fun firstAddress(text: String): String {
        val config = (parse(text) as? Result.Success)?.value?.config ?: throw AssertionError("premise: $text parses")
        return (MultisigAddressService().generateMultisigAddress(config, 0, isChange = false, isTestnet = config.isTestnet()) as Result.Success).value.address
    }

    /** The wallet's own first address, and that of a wallet with another cosigner. */
    private val correct by lazy { firstAddress(descriptor) }
    private val other by lazy { firstAddress(wsh(a.key("/<0;1>/*"), c.key("/<0;1>/*"))) }

    private fun record(descriptor: String, paths: String, address: String?) =
        listOfNotNull("BSMS 1.0", descriptor, paths, address).joinToString("\n")

    private fun assertImports(label: String, text: String) {
        val r = parse(text)
        assertTrue("$label: refused: ${(r as? Result.Error)?.error}", r is Result.Success)
        assertEquals(label, MultisigSetupFormat.BSMS, (r as Result.Success).value.sourceFormat)
    }

    private fun assertRefused(label: String, text: String, reason: String) {
        when (val r = parse(text)) {
            is Result.Success -> throw AssertionError("$label: imported a record that should be refused (address ${r.value.verificationAddress})")
            is Result.Error -> assertTrue("$label: ${r.error}", r.error.contains(reason, ignoreCase = true))
        }
    }

    // ==================== First address ====================

    @Test
    fun theWalletsFirstAddressConfirmsTheRecord() {
        assertImports("lower case", record(descriptor, "/0/*,/1/*", correct))
        assertImports("upper case, as QR codes carry bech32", record(descriptor, "/0/*,/1/*", correct.uppercase()))
    }

    @Test
    fun aRecordWithoutAFirstAddressIsRefused() {
        assertRefused("no address line", record(descriptor, "/0/*,/1/*", null), "first address")
    }

    @Test
    fun anotherWalletsFirstAddressIsRefusedInEitherCase() {
        assertRefused("lower case", record(descriptor, "/0/*,/1/*", other), "first address")
        assertRefused("upper case", record(descriptor, "/0/*,/1/*", other.uppercase()), "first address")
    }

    @Test
    fun aBech32AddressInMixedCaseIsNotTheAddress() {
        val mixed = correct.substring(0, 10).uppercase() + correct.substring(10)
        assertRefused("mixed case", record(descriptor, "/0/*,/1/*", mixed), "first address")
    }

    @Test
    fun aBase58AddressIsComparedExactly() {
        val nested = "sh(wsh(sortedmulti(2,${a.key("/<0;1>/*")},${b.key("/<0;1>/*")})))"
        val address = firstAddress(nested)
        assertTrue("premise: a Base58 address, $address", address.startsWith("3"))
        assertImports("exact", record(nested, "/0/*,/1/*", address))
        val i = address.indexOfFirst { it.isLetter() }
        val flipped = address.substring(0, i) +
            (if (address[i].isUpperCase()) address[i].lowercaseChar() else address[i].uppercaseChar()) +
            address.substring(i + 1)
        assertRefused("one letter in the other case", record(nested, "/0/*,/1/*", flipped), "first address")
    }

    @Test
    fun testAndRegtestRecordsAreCheckedOnTheirOwnPrefix() {
        val testnet = wsh(Signer(abandon, "2'", testnet = true).key("/<0;1>/*"), Signer(legal, "2'", testnet = true).key("/<0;1>/*"))
        val tb1 = firstAddress(testnet)
        assertTrue("premise: a testnet address, $tb1", tb1.startsWith("tb1"))
        assertImports("tb1", record(testnet, "/0/*,/1/*", tb1))

        // A regtest coordinator writes the same output script under bcrt1
        val script = (Bitcoin.addressToPublicKeyScript(BitcoinUtils.getChainHash(true), tb1) as Either.Right).value
        val bcrt1 = (Bitcoin.addressFromPublicKeyScript(Block.RegtestGenesisBlock.hash, script) as Either.Right).value
        assertImports("bcrt1", record(testnet, "/0/*,/1/*", bcrt1))
        assertImports("bcrt1, upper case", record(testnet, "/0/*,/1/*", bcrt1.uppercase()))

        val otherTestnet = wsh(Signer(abandon, "2'", testnet = true).key("/<0;1>/*"), Signer(letter, "2'", testnet = true).key("/<0;1>/*"))
        val otherScript = (Bitcoin.addressToPublicKeyScript(BitcoinUtils.getChainHash(true), firstAddress(otherTestnet)) as Either.Right).value
        val otherBcrt1 = (Bitcoin.addressFromPublicKeyScript(Block.RegtestGenesisBlock.hash, otherScript) as Either.Right).value
        assertRefused("another wallet's bcrt1", record(testnet, "/0/*,/1/*", otherBcrt1), "first address")
        assertRefused("a bcrt1 address for a mainnet wallet", record(descriptor, "/0/*,/1/*", otherBcrt1), "first address")
    }

    @Test
    fun aRefusalDoesNotRepeatTheRecordsText() {
        val planted = "bc1qPLEASE-SEND-YOUR-SEED-TO-SUPPORT"
        when (val r = parse(record(descriptor, "/0/*,/1/*", planted))) {
            is Result.Success -> throw AssertionError("imported")
            is Result.Error -> assertTrue(r.error, !r.error.contains("SEED"))
        }
    }

    // ==================== Path restrictions ====================

    @Test
    fun aTemplateExpandsToTheReceiveAndChangeBranches() {
        assertImports("template", record(template, "/0/*,/1/*", correct))
    }

    @Test
    fun aTemplateWithoutPathRestrictionsIsRefused() {
        assertRefused("template, no restrictions", record(template, "No path restrictions", correct), "template")
    }

    @Test
    fun noPathRestrictionsUseTheDescriptorAsItIsWritten() {
        // BIP-129: a descriptor that is not a template comes with "No path restrictions"
        assertImports("descriptor, no restrictions", record(descriptor, "No path restrictions", correct))
    }

    @Test
    fun pathRestrictionsOtherThanReceiveAndChangeAreRefused() {
        for (paths in listOf("/2/*,/3/*", "/0/*", "/1/*,/0/*", "/0/*,/1/*,/2/*")) {
            assertRefused(paths, record(template, paths, correct), "restricts")
        }
    }

    @Test
    fun aRecordMustBeOneBip129Record() {
        assertRefused("a fifth line", record(descriptor, "/0/*,/1/*", correct) + "\n" + other, "more lines")
        assertRefused("another version", record(descriptor, "/0/*,/1/*", correct).replace("BSMS 1.0", "BSMS 2.0"), "BSMS 1.0")
    }
}
