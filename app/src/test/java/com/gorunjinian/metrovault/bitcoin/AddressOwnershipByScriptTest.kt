package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.psbt.PsbtOutputClassifier
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether an address is the wallet's is decided by its output script, not by its text. Base58 is
 * case-sensitive: a string that differs from a wallet address only in the case of one letter is
 * another address (or, as here, none), and must never be reported as the wallet's. Bech32 is read
 * in either case, as BIP-173 allows, but not in mixed case.
 */
class AddressOwnershipByScriptTest {

    private val abandon = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val legal = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private fun master(words: String) = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
    private val addressService = AddressService()
    private val multisigService = MultisigAddressService()
    private val range = 20

    private fun accountKey(path: String) = master(abandon).derivePrivateKey(KeyPath(path)).extendedPublicKey

    private fun address(path: String, scriptType: ScriptType, isChange: Boolean, isTestnet: Boolean = false) =
        addressService.generateAddress(accountKey(path), 0, isChange, scriptType, isTestnet)!!.address

    private fun belongs(address: String, path: String, scriptType: ScriptType) =
        addressService.checkAddressBelongsToWallet(address, accountKey(path), scriptType, scanRange = range)?.belongs == true

    private val base58Alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private fun swapCase(c: Char) = if (c.isUpperCase()) c.lowercaseChar() else c.uppercaseChar()

    /** [address] with the case of its first letter swapped whose other case is also Base58. */
    private fun base58CaseVariant(address: String): String {
        val i = address.indices.first { address[it].isLetter() && swapCase(address[it]) in base58Alphabet }
        return address.substring(0, i) + swapCase(address[i]) + address.substring(i + 1)
    }

    /** [address] with its last letter upper-cased: neither all lowercase nor all uppercase. */
    private fun mixedCase(address: String): String {
        val i = address.indices.last { address[it].isLowerCase() }
        return address.substring(0, i) + address[i].uppercaseChar() + address.substring(i + 1)
    }

    @Test
    fun aBase58CaseVariantOfASingleSigAddressIsNotTheWallets() {
        for ((path, scriptType) in listOf("m/44'/0'/0'" to ScriptType.P2PKH, "m/49'/0'/0'" to ScriptType.P2SH_P2WPKH)) {
            for (isChange in listOf(false, true)) {
                val ours = address(path, scriptType, isChange)
                val variant = base58CaseVariant(ours)
                assertNotEquals(ours, variant)
                assertTrue("$path: $ours", belongs(ours, path, scriptType))
                assertFalse("$path: $variant, a case variant of $ours", belongs(variant, path, scriptType))
            }
        }
    }

    @Test
    fun theReviewDoesNotCallACaseVariantOfTheChangeAddressChange() {
        val path = "m/49'/0'/0'"
        val variant = base58CaseVariant(address(path, ScriptType.P2SH_P2WPKH, isChange = true))
        val ownership = PsbtOutputClassifier.classify(listOf(variant), null) {
            addressService.checkAddressBelongsToWallet(it, accountKey(path), ScriptType.P2SH_P2WPKH, scanRange = range)
        }
        assertEquals(listOf(PsbtOutputOwnership.External), ownership)
    }

    @Test
    fun bech32IsReadInEitherCaseButNotInMixedCase() {
        for ((path, scriptType) in listOf("m/84'/0'/0'" to ScriptType.P2WPKH, "m/86'/0'/0'" to ScriptType.P2TR)) {
            val ours = address(path, scriptType, isChange = true)
            assertTrue("$path: ${ours.uppercase()}", belongs(ours.uppercase(), path, scriptType))
            assertFalse("$path: ${mixedCase(ours)} is not valid bech32", belongs(mixedCase(ours), path, scriptType))
        }
    }

    @Test
    fun anAddressOnAnotherNetworkIsNotTheWallets() {
        val path = "m/84'/0'/0'"
        val testnetEncoding = address(path, ScriptType.P2WPKH, isChange = false, isTestnet = true)
        assertFalse(belongs(testnetEncoding, path, ScriptType.P2WPKH))
    }

    @Test
    fun theBatchLookupAgreesWithTheSingleCheck() {
        // A scanned transaction's outputs are looked up all at once: same answers as one at a time
        for ((path, scriptType) in listOf(
            "m/44'/0'/0'" to ScriptType.P2PKH,
            "m/49'/0'/0'" to ScriptType.P2SH_P2WPKH,
            "m/84'/0'/0'" to ScriptType.P2WPKH,
        )) {
            val ours = address(path, scriptType, isChange = false)
            val candidates = setOf(ours, ours.uppercase(), mixedCase(ours), base58CaseVariant(ours))
            val found = addressService.findAddresses(candidates, accountKey(path), scriptType, scanRange = range)
            assertEquals(path, candidates.filterTo(HashSet()) { belongs(it, path, scriptType) }, found.keys)
            assertTrue(path, ours in found.keys)
        }
    }

    // ========== Multisig ==========

    private fun multisigConfig(scriptType: MultisigScriptType): MultisigConfig {
        val cosigners = listOf(abandon, legal).mapIndexed { i, words ->
            val xpub = DeterministicWallet.encode(
                DeterministicWallet.publicKey(master(words).derivePrivateKey(KeyPath("m/48'/0'/0'/1'"))),
                DeterministicWallet.xpub
            )
            CosignerInfo(xpub, "0000000${i + 1}", "48'/0'/0'/1'", isLocal = false)
        }
        return MultisigConfig(
            m = 2,
            n = 2,
            cosigners = cosigners,
            localKeyFingerprints = emptyList(),
            scriptType = scriptType,
            rawDescriptor = ""
        )
    }

    private fun multisigAddress(config: MultisigConfig, isChange: Boolean): String =
        when (val r = multisigService.generateMultisigAddress(config, 0, isChange, isTestnet = false)) {
            is Result.Success -> r.value.address
            is Result.Error -> throw AssertionError(r.error)
        }

    private fun multisigBelongs(address: String, config: MultisigConfig) =
        multisigService.checkAddressBelongsToMultisig(address, config, isTestnet = false, scanRange = range).belongs

    @Test
    fun aBase58CaseVariantOfAMultisigAddressIsNotTheWallets() {
        for (scriptType in listOf(MultisigScriptType.P2SH_P2WSH, MultisigScriptType.P2SH)) {
            val config = multisigConfig(scriptType)
            for (isChange in listOf(false, true)) {
                val ours = multisigAddress(config, isChange)
                val variant = base58CaseVariant(ours)
                assertTrue("$scriptType: $ours", multisigBelongs(ours, config))
                assertFalse("$scriptType: $variant, a case variant of $ours", multisigBelongs(variant, config))
            }
        }
    }

    @Test
    fun aMultisigBech32AddressIsReadInEitherCaseButNotInMixedCase() {
        val config = multisigConfig(MultisigScriptType.P2WSH)
        val ours = multisigAddress(config, isChange = true)
        val found = multisigService.checkAddressBelongsToMultisig(ours.uppercase(), config, isTestnet = false, scanRange = range)
        assertTrue(found.belongs)
        assertEquals(true, found.isChange)
        assertFalse(multisigBelongs(mixedCase(ours), config))
    }
}
