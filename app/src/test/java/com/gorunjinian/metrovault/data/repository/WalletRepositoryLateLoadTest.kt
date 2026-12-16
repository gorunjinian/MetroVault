package com.gorunjinian.metrovault.data.repository

import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletState
import com.gorunjinian.metrovault.domain.manager.PassphraseManager
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ABANDON
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ZOO
import com.gorunjinian.metrovault.storage.RamContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * Opening a wallet derives its keys on a background thread, and the lock or a return to Home can
 * unload every wallet meanwhile. Keys loaded after that must not stay in memory. The load itself
 * needs android.util.Base64, a stub in unit tests, so the step that keeps its result is tested.
 */
class WalletRepositoryLateLoadTest {

    private val bitcoinService = BitcoinService()
    private val states = ConcurrentHashMap<String, WalletState>()
    private val repository = SecureStorage(RamContext()).let { storage ->
        WalletRepository(storage, bitcoinService, PassphraseManager(storage, bitcoinService), states, WalletListStore()) { false }
    }

    private fun derived(phrase: String): WalletState {
        val keys = bitcoinService.createWalletFromMnemonic(phrase.split(" "), "", DerivationPaths.NATIVE_SEGWIT)!!
        return WalletState(
            name = "Wallet",
            mnemonic = null,
            derivationPath = DerivationPaths.NATIVE_SEGWIT,
            fingerprint = keys.fingerprint,
            masterPrivateKey = keys.masterPrivateKey,
            accountPrivateKey = keys.accountPrivateKey,
            accountPublicKey = keys.accountPublicKey
        )
    }

    private fun assertWiped(state: WalletState) {
        assertThrows(IllegalStateException::class.java) { state.getMasterPrivateKey() }
    }

    private fun assertNotKeptAfter(unload: () -> Unit) {
        val since = repository.unloadCount() // the wallet starts loading
        val loaded = derived(ABANDON)
        unload()

        assertFalse(repository.keepLoaded("wallet", loaded, since))
        assertTrue(states.isEmpty())
        assertWiped(loaded)
    }

    @Test
    fun aWalletLoadedAfterTheLockIsWiped() = assertNotKeptAfter { repository.unloadAllWallets() }

    @Test
    fun aWalletLoadedAfterAReturnToHomeIsWiped() = assertNotKeptAfter { repository.unloadAllWalletKeys() }

    @Test
    fun aWalletLoadedInTimeIsKeptUntilTheLock() {
        val loaded = derived(ABANDON)

        assertTrue(repository.keepLoaded("wallet", loaded, repository.unloadCount()))
        assertSame(loaded, repository.getActiveWalletState("wallet"))
        assertNotNull(loaded.getMasterPrivateKey())

        repository.unloadAllWallets()
        assertTrue(states.isEmpty())
        assertWiped(loaded)
    }

    @Test
    fun unloadingOneWalletDoesNotStopALoad() {
        // As switching an account does: the wallet is unloaded and loaded again
        val since = repository.unloadCount()
        repository.keepLoaded("wallet", derived(ZOO), since)
        repository.unloadWallet("wallet")

        assertTrue(repository.keepLoaded("wallet", derived(ABANDON), since))
    }
}
