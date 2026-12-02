package com.gorunjinian.metrovault.scan

import com.gorunjinian.metrovault.domain.service.scan.KeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.ScanNetwork
import com.gorunjinian.metrovault.domain.service.scan.ScannedExtendedKey
import com.gorunjinian.metrovault.domain.service.scan.ScannedKeyAddresses
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The first addresses a scanned key gives on its own, shown on Home when no wallet can check it.
 * Each must be the address a watch-only wallet built from the key shows, or none at all.
 */
class ScannedKeyAddressesTest {

    // BIP-39 / BIP-84 / BIP-86 test vector seed
    private val words = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" ")
    private val master = DeterministicWallet.generate(MnemonicCode.toSeed(words, ""))

    private fun encoded(path: String, prefix: Int) = master.derivePrivateKey(KeyPath(path)).extendedPublicKey.encode(prefix)

    private fun key(
        xpub: String,
        origin: String? = null,
        network: ScanNetwork = ScanNetwork.MAINNET,
        childPath: String? = null,
        script: ScriptType? = null
    ) = ScannedExtendedKey(xpub, origin?.let { "73c5da0a" }, origin, network, childPath, script)

    private fun derived(key: ScannedExtendedKey) = ScannedKeyAddresses.of(key) as KeyAddresses.Derived

    @Test
    fun `a zpub gives the BIP-84 test vector's addresses`() {
        val zpub = encoded("m/84'/0'/0'", DeterministicWallet.zpub)
        val addresses = derived(key(zpub))
        assertEquals("bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu", addresses.receive)
        assertEquals("bc1q8c6fshw2dlwun7ekn9qwf37cu2rn755upcp6el", addresses.change)
        assertEquals(ScriptType.P2WPKH, addresses.scriptType)
    }

    @Test
    fun `a plain xpub takes its address type from the purpose its origin names`() {
        val xpub = encoded("m/86'/0'/0'", DeterministicWallet.xpub)
        val addresses = derived(key(xpub, origin = "86'/0'/0'"))
        // The BIP-86 test vector's first receive and change addresses
        assertEquals("bc1p5cyxnuxmeuwuvkwfem96lqzszd02n6xdcjrs20cac6yqjjwudpxqkedrcr", addresses.receive)
        assertEquals("bc1p3qkhfews2uk44qtvauqyr2ttdsw7svhkl9nkm9s9c3x4ax5h60wqwruhk7", addresses.change)
        assertEquals(ScriptType.P2TR, addresses.scriptType)
    }

    @Test
    fun `a testnet key gives testnet addresses, the same ones its seed derives`() {
        val vpub = encoded("m/84'/1'/0'", DeterministicWallet.vpub)
        val addresses = derived(key(vpub, network = ScanNetwork.TESTNET))
        val chain = Block.Testnet4GenesisBlock.hash
        fun expected(path: String) =
            Bitcoin.computeP2WpkhAddress(master.derivePrivateKey(KeyPath(path)).publicKey, chain)
        assertEquals(expected("m/84'/1'/0'/0/0"), addresses.receive)
        assertEquals(expected("m/84'/1'/0'/1/0"), addresses.change)
        assertEquals("tb1", addresses.receive.take(3))
    }

    @Test
    fun `a descriptor's script decides, as it does for the watch-only wallet built from it`() {
        val xpub = encoded("m/49'/0'/0'", DeterministicWallet.xpub)
        // Its origin names BIP-84, but the descriptor wraps the key for nested SegWit
        val addresses = derived(key(xpub, origin = "84'/0'/0'", script = ScriptType.P2SH_P2WPKH, childPath = "<0;1>/*"))
        val chain = Block.LivenetGenesisBlock.hash
        val receive = master.derivePrivateKey(KeyPath("m/49'/0'/0'/0/0")).publicKey
        assertEquals(Bitcoin.computeP2ShOfP2WpkhAddress(receive, chain), addresses.receive)
        assertEquals("3", addresses.receive.take(1))
    }

    @Test
    fun `receive and change branches give the same addresses, whichever the descriptor names`() {
        val zpub = encoded("m/84'/0'/0'", DeterministicWallet.zpub)
        val plain = derived(key(zpub))
        for (branch in listOf("0/*", "1/*", "<0;1>/*")) {
            assertEquals(branch, plain, derived(key(zpub, childPath = branch)))
        }
    }

    @Test
    fun `a key on another branch shows no addresses rather than the wrong ones`() {
        val zpub = encoded("m/84'/0'/0'", DeterministicWallet.zpub)
        assertEquals(KeyAddresses.OtherBranch("2/*"), ScannedKeyAddresses.of(key(zpub, childPath = "2/*")))
    }

    @Test
    fun `a multisig cosigner key has no addresses of its own`() {
        val bip48 = "m/48'/0'/0'/2'"
        assertEquals(KeyAddresses.Multisig, ScannedKeyAddresses.of(key(encoded(bip48, DeterministicWallet.Zpub))))
        assertEquals(KeyAddresses.Multisig, ScannedKeyAddresses.of(key(encoded(bip48, DeterministicWallet.xpub), origin = "48'/0'/0'/2'")))
    }

    @Test
    fun `a key that names no address type shows none`() {
        val xpub = encoded("m/84'/0'/0'", DeterministicWallet.xpub)
        assertEquals(KeyAddresses.UnknownType, ScannedKeyAddresses.of(key(xpub)))
        assertEquals(KeyAddresses.UnknownType, ScannedKeyAddresses.of(key(xpub, origin = "0'/5")))
    }

    @Test
    fun `an unreadable key shows none`() {
        assertEquals(KeyAddresses.Unreadable, ScannedKeyAddresses.of(key("zpub-not-base58!")))
    }
}
