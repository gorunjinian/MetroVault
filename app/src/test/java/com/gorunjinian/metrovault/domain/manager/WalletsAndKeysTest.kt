package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.storage.AppStorage
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletCreationError
import com.gorunjinian.metrovault.data.model.WalletCreationResult
import com.gorunjinian.metrovault.data.repository.WalletListStore
import com.gorunjinian.metrovault.data.repository.WalletRepository
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ABANDON
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.LEGAL
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.PASSPHRASE
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ZOO
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.parseSetup
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.wsh
import com.gorunjinian.metrovault.multisig.TestSeed
import com.gorunjinian.metrovault.storage.Phone
import com.gorunjinian.metrovault.storage.RamContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** Creating wallets and deleting keys on a real vault: a wallet and its key come and go together. */
class WalletsAndKeysTest {

    private val phone = Phone()
    private val walletList = WalletListStore()
    private lateinit var app: AppStorage
    private lateinit var storage: SecureStorage
    private lateinit var repository: WalletRepository
    private lateinit var manager: WalletCreationManager

    @Before
    fun open() {
        app = phone.launch()
        storage = SecureStorage(RamContext(phone.dataDirectory), { app }, iterations = 1000)
        assertTrue(storage.setMainPassword(PASSWORD))
        assertTrue(storage.verifyPassword(PASSWORD).success)
        val bitcoinService = BitcoinService()
        val passphrases = PassphraseManager(storage, bitcoinService)
        repository = WalletRepository(storage, bitcoinService, passphrases, ConcurrentHashMap(), walletList) { false }
        manager = WalletCreationManager(
            storage, bitcoinService, SilentPaymentManager(), passphrases, SessionKeyManager.getInstance(), repository, walletList
        )
    }

    @After
    fun close() {
        storage.clearSession()
        phone.close()
    }

    private fun create(mnemonic: String, passphrase: String = "", savePassphrase: Boolean = true) = runBlocking {
        manager.createWallet("Wallet", mnemonic.split(" "), DerivationPaths.NATIVE_SEGWIT, passphrase, savePassphrase, 0, false)
    }

    private fun createMultisig(text: String, vararg local: TestSeed): String = runBlocking {
        manager.createMultisigWallet("Multisig", parseSetup(text, local.map { it.fingerprint }), false)
    }!!

    private fun stored() = storage.loadAllWalletMetadata(false)
    private fun keys() = storage.loadAllWalletKeys(false)
    private fun keyOf(seed: TestSeed) = keys().single { it.fingerprint == seed.fingerprint }

    @Test
    fun `a new wallet is saved with its key, or neither is`() {
        phone.diskFull = true
        val failed = create(ABANDON) as WalletCreationResult.Error
        assertEquals(WalletCreationError.STORAGE_FAILED, failed.reason)
        phone.diskFull = false
        assertTrue(stored().isEmpty() && keys().isEmpty() && walletList.current.isEmpty())

        assertTrue(create(ABANDON) is WalletCreationResult.Success)
        assertTrue(create(ZOO) is WalletCreationResult.Success)
        assertEquals(stored(), walletList.current)
        assertEquals(stored().flatMap { it.keyIds }.toSet(), keys().map { it.keyId }.toSet())
        assertEquals(listOf("Key 1", "Key 2"), keys().map { it.label }.sorted())
    }

    @Test
    fun `a second wallet of a seed shares its key, which takes the full seed when needed`() {
        create(LEGAL, PASSPHRASE, savePassphrase = false)
        val baseSeed = keys().single().bip39Seed
        create(LEGAL, PASSPHRASE, savePassphrase = false)
        assertEquals(baseSeed, keys().single().bip39Seed)

        phone.diskFull = true
        assertTrue(create(LEGAL, PASSPHRASE) is WalletCreationResult.Error)
        assertEquals(baseSeed, keys().single().bip39Seed)
        phone.diskFull = false
        create(LEGAL, PASSPHRASE)
        assertFalse(baseSeed == keys().single().bip39Seed)
        assertEquals(3, stored().size)

        // Without the wallet that saved the passphrase, the key goes back to the base seed
        assertTrue(runBlocking { repository.deleteWallet(stored().last().id) })
        assertEquals(baseSeed, keys().single().bip39Seed)
    }

    @Test
    fun `a deleted key takes the wallets with it that can't sign without it`() {
        val [abandon, legal, zoo] = listOf(ABANDON, LEGAL, ZOO).map { TestSeed(it) }
        listOf(ABANDON, LEGAL).forEach { create(it) }
        val onlyAbandon = createMultisig(wsh(abandon.key(), zoo.key()), abandon)
        val both = createMultisig(wsh(abandon.key(), legal.key(), zoo.key()), abandon, legal)
        assertEquals(listOf(true, true, false), walletList.find(both)!!.multisigConfig?.cosigners?.map { it.isLocal })

        phone.diskFull = true
        val before = stored()
        assertFalse(runBlocking { repository.deleteKey(keyOf(abandon)) })
        assertEquals(before, stored())
        assertEquals(before, walletList.current)
        phone.diskFull = false

        assertTrue(runBlocking { repository.deleteKey(keyOf(abandon)) })
        assertEquals(stored(), walletList.current)
        assertEquals(listOf(legal.fingerprint), keys().map { it.fingerprint })
        assertEquals(2, stored().size)
        assertTrue(stored().none { it.id == onlyAbandon })
        val left = stored().single { it.isMultisig }
        assertEquals(both, left.id)
        assertEquals(listOf(keyOf(legal).keyId), left.keyIds)
        assertEquals(legal.fingerprint, left.masterFingerprint)
        assertEquals(listOf(false, true, false), left.multisigConfig?.cosigners?.map { it.isLocal })
        assertEquals(listOf(legal.fingerprint), left.multisigConfig?.localKeyFingerprints)
        assertNotNull(left.multisigConfig)
    }

    private companion object {
        const val PASSWORD = "main password"
    }
}
