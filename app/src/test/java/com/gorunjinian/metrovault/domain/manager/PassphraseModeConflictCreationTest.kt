package com.gorunjinian.metrovault.domain.manager

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.storage.DuressSession
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.WalletCreationError
import com.gorunjinian.metrovault.data.model.WalletCreationResult
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The passphrase-mode refusals as the wizards reach them: the real [Wallet.createWallet] and
 * [Wallet.createMultisigWallet], down to the keys they store. A refused wallet must write nothing.
 *
 * The vault is kept in RAM the way a duress session keeps it ([DuressSession] holds both vault files
 * in memory), under a throwaway session key, so no Keystore is needed. The mnemonic is the public
 * "abandon … about" test vector and the passphrase a test value.
 */
class PassphraseModeConflictCreationTest {

    private val words =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" ")
    private val passphrase = "test passphrase"
    private val baseSeed = hex(MnemonicCode.toSeed(words, ""))
    private val fullSeed = hex(MnemonicCode.toSeed(words, passphrase))

    /** A context whose SharedPreferences live in RAM; nothing else of it is used. */
    private class RamContext : ContextWrapper(null) {
        private val files = HashMap<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            files.getOrPut(name.orEmpty()) { InMemorySharedPreferences() }
    }

    private lateinit var wallet: Wallet
    private lateinit var storage: SecureStorage

    @Before
    fun openVault() {
        DuressSession.start(acceptAnyPassword = true)
        SessionKeyManager.getInstance().initializeSessionWithMasterKey(ByteArray(32) { 0x5A })
        val context = RamContext()
        wallet = Wallet(context)
        storage = SecureStorage(context)
    }

    @After
    fun closeVault() {
        SessionKeyManager.getInstance().clearSession()
        DuressSession.end()
    }

    private fun create(name: String, path: String, savesPassphrase: Boolean): WalletCreationResult = runBlocking {
        wallet.createWallet(name, words, path, passphrase, savePassphraseLocally = savesPassphrase, accountNumber = 0)
    }

    private fun created(name: String, path: String, savesPassphrase: Boolean): WalletMetadata =
        (create(name, path, savesPassphrase) as? WalletCreationResult.Success)?.metadata
            ?: throw AssertionError("premise: “$name” is created")

    /** Everything the vault file holds, as stored. */
    private fun vault(): Map<String, Any?> = HashMap(DuressSession.mainPrefs.all)

    private fun storedSeeds(): List<String> = storage.loadAllWalletKeys(false).map { it.bip39Seed.lowercase() }

    /** As an older version could leave a key: its full seed stored, read by one wallet, asked for by another. */
    private fun keyWhoseWalletsDisagree() {
        created("Saves", "m/84'/0'/0'", savesPassphrase = true)
        val asks = created("Asks", "m/86'/0'/0'", savesPassphrase = true)
        assertTrue(storage.updateWalletMetadata(asks.copy(hasPassphrase = true), false))
    }

    // ========== Single-sig wallets ==========

    @Test
    fun aWalletThatSavesThePassphraseOnAKeyAWalletAsksItForIsNotCreatedAndNothingIsWritten() {
        created("Asks", "m/84'/0'/0'", savesPassphrase = false)
        val before = vault()

        val result = create("Saves", "m/86'/0'/0'", savesPassphrase = true)

        assertTrue("created: $result", result is WalletCreationResult.Error)
        assertEquals("the vault changed", before, vault())
        assertEquals("the passphrase is off the device", listOf(baseSeed), storedSeeds())
    }

    @Test
    fun theRefusalNamesTheWalletThatAsksForThePassphrase() {
        created("Asks", "m/84'/0'/0'", savesPassphrase = false)

        val result = create("Saves", "m/86'/0'/0'", savesPassphrase = true) as WalletCreationResult.Error

        assertEquals(WalletCreationError.PASSPHRASE_MODE_CONFLICT, result.reason)
        assertTrue(result.message, result.message.contains("“Asks” (m/84'/0'/0')"))
    }

    @Test
    fun aWalletThatAsksForThePassphraseOnAKeyAWalletSavesItOnIsNotCreated() {
        created("Saves", "m/84'/0'/0'", savesPassphrase = true)
        val before = vault()

        val result = create("Asks", "m/86'/0'/0'", savesPassphrase = false)

        assertEquals(WalletCreationError.PASSPHRASE_MODE_CONFLICT, (result as? WalletCreationResult.Error)?.reason)
        assertEquals("the vault changed", before, vault())
        assertEquals(listOf(fullSeed), storedSeeds())
    }

    @Test
    fun aKeyWhoseWalletsAlreadyDisagreeTakesNoNewWallet() {
        keyWhoseWalletsDisagree()
        val before = vault()

        for (savesPassphrase in listOf(true, false)) {
            val result = create("New", "m/49'/0'/0'", savesPassphrase)
            assertEquals("saves=$savesPassphrase", WalletCreationError.PASSPHRASE_MODE_CONFLICT, (result as? WalletCreationResult.Error)?.reason)
        }
        assertEquals("the vault changed", before, vault())
    }

    @Test
    fun walletsWithTheSameSettingShareTheKey() {
        created("Asks", "m/84'/0'/0'", savesPassphrase = false)
        created("Asks too", "m/86'/0'/0'", savesPassphrase = false)
        assertEquals(listOf(baseSeed), storedSeeds())

        closeVault()
        openVault()
        created("Saves", "m/84'/0'/0'", savesPassphrase = true)
        created("Saves too", "m/86'/0'/0'", savesPassphrase = true)
        assertEquals(listOf(fullSeed), storedSeeds())
    }

    // ========== Multisig wallets ==========

    /** A 2-of-2 of this mnemonic and passphrase and another seed, both cosigners as imported. */
    private fun multisigConfig(): MultisigConfig {
        fun cosigner(master: DeterministicWallet.ExtendedPrivateKey) = CosignerInfo(
            xpub = DeterministicWallet.encode(master.derivePrivateKey(KeyPath("m/48'/0'/0'/2'")).extendedPublicKey, DeterministicWallet.xpub),
            fingerprint = Descriptor.formatFingerprint(BitcoinUtils.computeFingerprintLong(master.publicKey)),
            derivationPath = "48h/0h/0h/2h",
            isLocal = false
        )
        val ours = DeterministicWallet.generate(MnemonicCode.toSeed(words, passphrase))
        val other = DeterministicWallet.generate(
            MnemonicCode.toSeed("legal winner thank year wave sausage worth useful legal winner thank yellow".split(" "), "")
        )
        return MultisigConfig(
            m = 2, n = 2, cosigners = listOf(cosigner(ours), cosigner(other)),
            localKeyFingerprints = emptyList(), scriptType = MultisigScriptType.P2WSH, rawDescriptor = ""
        )
    }

    private fun createMultisig(): String? = runBlocking { wallet.createMultisigWallet("Multisig", multisigConfig()) }

    @Test
    fun aMultisigTakesAPassphraseOffTheDeviceThatOnlyAWalletAskingForItUsed() {
        // A full seed that only a wallet asking for the passphrase uses, as a drop cut short leaves
        // it (the next login would drop it). A multisig signing with the key would keep it stored.
        created("Asks", "m/84'/0'/0'", savesPassphrase = false)
        val key = storage.loadAllWalletKeys(false).single()
        assertTrue(storage.saveWalletKey(key.copy(bip39Seed = fullSeed), false))

        val id = createMultisig()

        assertNotNull("the multisig is created", id)
        assertEquals(listOf(key.keyId), storage.loadWalletMetadata(id!!, false)?.keyIds)
        assertEquals("the passphrase is off the device", listOf(baseSeed), storedSeeds())
    }

    @Test
    fun aMultisigIsRefusedOnAKeyWhoseWalletsDisagreeAndNothingIsWritten() {
        keyWhoseWalletsDisagree()
        val before = vault()

        val refusal = runCatching { createMultisig() }.exceptionOrNull()

        assertTrue("$refusal", refusal is WalletCreationManager.PassphraseModeConflictException)
        val message = refusal?.message.orEmpty()
        assertTrue(message, message.contains("“Saves” (m/84'/0'/0')") && message.contains("“Asks” (m/86'/0'/0')"))
        assertEquals("the vault changed", before, vault())
    }

    @Test
    fun aMultisigSignsWithAKeyWhoseWalletsAgree() {
        created("Saves", "m/84'/0'/0'", savesPassphrase = true)
        assertNotNull(createMultisig())
        assertEquals(listOf(fullSeed), storedSeeds())

        closeVault()
        openVault()
        created("Asks", "m/84'/0'/0'", savesPassphrase = false)
        assertNotNull(createMultisig())
        assertEquals(listOf(baseSeed), storedSeeds())
    }

    private companion object {
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
