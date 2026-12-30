package com.gorunjinian.metrovault.data.repository

import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.storage.DuressSession
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.manager.PassphraseManager
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.storage.RamContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * A lock resets the mode to main, also while a decoy wallet is being deleted. The deletion must
 * still end in the vault it started in. Runs on vaults held in RAM, as in a duress session.
 */
class WalletRepositoryVaultTest {

    private val sessions = SessionKeyManager.getInstance()
    private val walletList = WalletListStore()
    private lateinit var storage: SecureStorage
    private lateinit var repository: WalletRepository

    private val wallet = WalletMetadata(
        id = "wallet",
        name = "Wallet",
        derivationPath = DerivationPaths.NATIVE_SEGWIT,
        masterFingerprint = "00000000",
        hasPassphrase = false,
        createdAt = 1L,
        keyIds = listOf("key")
    )

    @Before
    fun openDecoyVault() {
        DuressSession.start(acceptAnyPassword = true)
        sessions.initializeSessionWithMasterKey(ByteArray(32) { 0x5A }, sessions.currentGeneration())
        storage = SecureStorage(RamContext())
        assertTrue(storage.saveWalletKey(WalletKeys("key", "words", "seed", "00000000"), true))
        assertTrue(storage.saveWalletMetadata(wallet, true))
        walletList.add(wallet)

        // The lock comes right after the mode was first asked for
        var asked = 0
        val bitcoinService = BitcoinService()
        repository = WalletRepository(
            storage, bitcoinService, PassphraseManager(storage, bitcoinService), ConcurrentHashMap(), walletList
        ) { asked++ == 0 }
    }

    @After
    fun close() {
        assertEquals("nothing reaches the main vault", emptySet<String>(), DuressSession.mainPrefs.all.keys)
        sessions.clearSession()
        DuressSession.end()
    }

    @Test
    fun aDeletedWalletLeavesNoSeedBehind() {
        assertTrue(runBlocking { repository.deleteWallet("wallet") })
        assertEquals(emptyList<WalletMetadata>(), storage.loadAllWalletMetadata(true))
        assertEquals(emptyList<WalletKeys>(), storage.loadAllWalletKeys(true))
    }
}
