package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integration tests for the multisig content-format router: plain descriptors,
 * BSMS records, and ColdCard setup files must all produce equivalent configs.
 */
class MultisigDescriptorParserTest {

    private val parser = MultisigDescriptorParser()

    private fun accountXpub(words: String): String {
        val seed = MnemonicCode.toSeed(words.split(" "), "")
        val master = DeterministicWallet.generate(seed)
        val accountPriv = master.derivePrivateKey(KeyPath("m/48'/0'/0'/2'"))
        val accountPub = DeterministicWallet.publicKey(accountPriv)
        return DeterministicWallet.encode(accountPub, DeterministicWallet.xpub)
    }

    private val xpub1 by lazy {
        accountXpub("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    }
    private val xpub2 by lazy {
        accountXpub("legal winner thank year wave sausage worth useful legal winner thank yellow")
    }

    private fun parseOk(
        input: String,
        localFingerprints: List<String> = listOf("aaaaaaaa")
    ): MultisigDescriptorParser.ParsedMultisig =
        when (val r = parser.parse(input, localFingerprints)) {
            is Result.Success -> r.value
            is Result.Error -> throw AssertionError("Expected success but got error: ${r.error}")
        }

    /** The first receive address of a plain [descriptor], as a BSMS record must state it. */
    private fun firstAddressOf(descriptor: String): String =
        when (val r = MultisigAddressService().generateMultisigAddress(parseOk(descriptor).config, 0, isChange = false, isTestnet = false)) {
            is Result.Success -> r.value.address
            is Result.Error -> throw AssertionError("Address generation failed: ${r.error}")
        }

    // ==================== Routing ====================

    @Test
    fun routesSetupFileAndSuggestsName() {
        val file = """
            # Passport Multisig setup file (created by Bitcoin Safe)
            Name: My_Wallet
            Policy: 2 of 2
            Format: P2WSH
            Derivation: m/48'/0'/0'/2'
            aaaaaaaa: $xpub1
            Derivation: m/48'/0'/0'/2'
            bbbbbbbb: $xpub2
        """.trimIndent()

        val parsed = parseOk(file)
        assertEquals(MultisigSetupFormat.SETUP_FILE, parsed.sourceFormat)
        assertEquals("My_Wallet", parsed.suggestedName)
        assertNull(parsed.verificationAddress)
        assertEquals(2, parsed.config.m)
        assertEquals(2, parsed.config.n)
        assertEquals(listOf("aaaaaaaa"), parsed.config.localKeyFingerprints)
        assertTrue(parsed.config.cosigners.first { it.fingerprint == "aaaaaaaa" }.isLocal)
        // rawDescriptor is synthesized and parseable by the descriptor branch
        val reparsed = parseOk(parsed.config.rawDescriptor)
        assertEquals(MultisigSetupFormat.DESCRIPTOR, reparsed.sourceFormat)
        assertEquals(parsed.config.cosigners.map { it.xpub }, reparsed.config.cosigners.map { it.xpub })
    }

    @Test
    fun routesPlainDescriptor() {
        val descriptor =
            "wsh(sortedmulti(2,[aaaaaaaa/48'/0'/0'/2']$xpub1/<0;1>/*,[bbbbbbbb/48'/0'/0'/2']$xpub2/<0;1>/*))"

        val parsed = parseOk(descriptor)
        assertEquals(MultisigSetupFormat.DESCRIPTOR, parsed.sourceFormat)
        assertNull(parsed.suggestedName)
        assertEquals(2, parsed.config.m)
    }

    @Test
    fun routesBsmsRecordWithVerificationAddress() {
        val address = firstAddressOf(descriptorBody)
        val bsms = """
            BSMS 1.0
            wsh(sortedmulti(2,[aaaaaaaa/48'/0'/0'/2']$xpub1/<0;1>/*,[bbbbbbbb/48'/0'/0'/2']$xpub2/<0;1>/*))
            /0/*,/1/*
            $address
        """.trimIndent()

        val parsed = parseOk(bsms)
        assertEquals(MultisigSetupFormat.BSMS, parsed.sourceFormat)
        assertEquals(address, parsed.verificationAddress)
    }

    // ==================== Validation ====================

    @Test
    fun parsesASetupWithNoLocalKey() {
        // Its cosigners may all be held off the phone; the import screen proves one by its seed
        val file = """
            Name: Foreign
            Policy: 2 of 2
            Format: P2WSH
            Derivation: m/48'/0'/0'/2'
            cccccccc: $xpub1
            dddddddd: $xpub2
        """.trimIndent()

        val config = parseOk(file).config
        assertEquals(emptyList<String>(), config.localKeyFingerprints)
        assertTrue(config.cosigners.none { it.isLocal })
        assertEquals(false, config.canSignHere)
    }

    @Test
    fun matchesLocalFingerprintsCaseInsensitively() {
        val file = """
            Policy: 1 of 2
            Format: P2WSH
            Derivation: m/48'/0'/0'/2'
            AAAAAAAA: $xpub1
            bbbbbbbb: $xpub2
        """.trimIndent()

        val parsed = parseOk(file, localFingerprints = listOf("AaAaAaAa"))
        assertEquals(listOf("aaaaaaaa"), parsed.config.localKeyFingerprints)
    }

    // ==================== Format detection ====================

    @Test
    fun detectedFormatMatchesWhatTheParserReads() {
        val bare = descriptorBody.removePrefix("wsh(").removeSuffix(")")
        val inputs = listOf(
            descriptorBody,
            "# comment\n$descriptorBody",
            """{"label":"Vault","descriptor":"$descriptorBody"}""",
            "BSMS 1.0\n$descriptorBody\n/0/*,/1/*\n${firstAddressOf(descriptorBody)}"
        )
        for (input in inputs) {
            assertEquals(input, parseOk(input).sourceFormat, MultisigDescriptorParser.detectFormat(input))
        }
        // With no script around it, multi() is a bare multisig output to a descriptor parser, not
        // P2WSH: it reaches the import screen, which refuses it
        assertEquals(MultisigSetupFormat.DESCRIPTOR, MultisigDescriptorParser.detectFormat(bare))
        parseErr(bare)
    }

    @Test
    fun textThatIsNotAMultisigSetupHasNoFormat() {
        for (input in listOf("hello", "wpkh([aaaaaaaa/84'/0'/0']$xpub1/<0;1>/*)", xpub1, "a multi-line\nnote")) {
            assertNull(input, MultisigDescriptorParser.detectFormat(input))
        }
    }

    // ==================== Checksum ====================

    private val descriptorBody by lazy {
        "wsh(sortedmulti(2,[aaaaaaaa/48'/0'/0'/2']$xpub1/<0;1>/*,[bbbbbbbb/48'/0'/0'/2']$xpub2/<0;1>/*))"
    }

    private fun parseErr(input: String): String =
        when (val r = parser.parse(input, listOf("aaaaaaaa"))) {
            is Result.Error -> r.error
            is Result.Success -> throw AssertionError("Expected an error but parsed ${r.value.config}")
        }

    @Test
    fun acceptsCorrectChecksumInDescriptorAndBsms() {
        val withChecksum = "$descriptorBody#${Descriptor.checksum(descriptorBody)}"
        assertEquals(MultisigSetupFormat.DESCRIPTOR, parseOk(withChecksum).sourceFormat)
        assertEquals(
            MultisigSetupFormat.BSMS,
            parseOk("BSMS 1.0\n$withChecksum\n/0/*,/1/*\n${firstAddressOf(descriptorBody)}").sourceFormat
        )
    }

    @Test
    fun rejectsChecksumThatDoesNotMatchTheDescriptor() {
        // The checksum of the real descriptor, attached to one whose threshold was lowered to 1
        val checksum = Descriptor.checksum(descriptorBody)
        val altered = descriptorBody.replaceFirst("sortedmulti(2,", "sortedmulti(1,")

        assertTrue(parseErr("$altered#$checksum").contains("checksum"))
        assertTrue(parseErr("BSMS 1.0\n$altered#$checksum\n/0/*,/1/*").contains("checksum"))
        assertTrue("an empty checksum is not a checksum", parseErr("$descriptorBody#").contains("checksum"))
    }

    @Test
    fun rejectsMoreThanOneHash() {
        val checksum = Descriptor.checksum(descriptorBody)
        assertTrue(parseErr("$descriptorBody#$checksum#$checksum").contains("more than one"))
    }

    @Test
    fun nonDescriptorTextKeepsItsOwnError() {
        // A comment's '#' must not turn "this isn't a descriptor" into a checksum complaint
        assertTrue(parseErr("hello # not a descriptor").contains("threshold"))
    }

    // ==================== multi / sortedmulti ====================

    @Test
    fun importsMultiAsUnsortedAndSortedmultiAsSorted() {
        val multi = descriptorBody.replace("sortedmulti(", "multi(")
        assertFalse(parseOk(multi).config.sortedKeys)
        assertFalse(parseOk("$multi#${Descriptor.checksum(multi)}").config.sortedKeys)
        assertTrue(parseOk(descriptorBody).config.sortedKeys)
    }

    // ==================== Cross-Format Equivalence ====================

    /**
     * A wallet imported from a setup file must generate the same addresses as the
     * same wallet imported from an equivalent descriptor.
     */
    @Test
    fun setupFileImportMatchesDescriptorImport() {
        val addressService = MultisigAddressService()

        val setupFile = """
            Name: Equivalence
            Policy: 2 of 2
            Format: P2WSH
            Derivation: m/48'/0'/0'/2'
            aaaaaaaa: $xpub1
            Derivation: m/48'/0'/0'/2'
            bbbbbbbb: $xpub2
        """.trimIndent()
        val descriptor =
            "wsh(sortedmulti(2,[aaaaaaaa/48'/0'/0'/2']$xpub1/<0;1>/*,[bbbbbbbb/48'/0'/0'/2']$xpub2/<0;1>/*))"

        val fromSetupFile = parseOk(setupFile).config
        val fromDescriptor = parseOk(descriptor).config

        fun firstAddress(config: com.gorunjinian.metrovault.data.model.MultisigConfig): String =
            when (val r = addressService.generateMultisigAddress(config, 0, isChange = false, isTestnet = false)) {
                is Result.Success -> r.value.address
                is Result.Error -> throw AssertionError("Address generation failed: ${r.error}")
            }

        assertEquals(firstAddress(fromDescriptor), firstAddress(fromSetupFile))
    }
}
