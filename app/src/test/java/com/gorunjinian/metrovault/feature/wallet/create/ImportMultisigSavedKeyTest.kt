package com.gorunjinian.metrovault.feature.wallet.create

import android.app.Application
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.MultisigImportWallet
import com.gorunjinian.metrovault.domain.manager.LocalCosignerCheck
import com.gorunjinian.metrovault.domain.manager.LocalCosigners
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.wallet.create.ImportMultisigViewModel.ScreenState
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ABANDON
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.LEGAL
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.PASSPHRASE
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.STRANGER
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ZOO
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.wsh
import com.gorunjinian.metrovault.multisig.TestSeed
import com.gorunjinian.vaultovich.MnemonicCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Import Multisig with keys saved on the phone: what the screen shows, asks and keeps. The wallet
 * is a stand-in that holds the saved keys and session seeds and answers with the app's own check.
 */
class ImportMultisigSavedKeyTest {

    private val abandon = TestSeed(ABANDON)
    private val legal = TestSeed(LEGAL)
    private val zoo = TestSeed(ZOO)
    private val stranger = TestSeed(STRANGER)
    private val legalWithPassphrase = TestSeed(LEGAL, PASSPHRASE)

    private class SavedKeysWallet(private val keys: List<WalletKeys>) : MultisigImportWallet {
        val sessionSeeds = mutableMapOf<String, String>()
        override val wallets = MutableStateFlow(keys.map {
            WalletMetadata(
                id = "wallet-${it.keyId}", name = "Saved", derivationPath = "m/84'/0'/0'",
                masterFingerprint = it.fingerprint, hasPassphrase = false, createdAt = 0L, keyIds = listOf(it.keyId)
            )
        })
        override suspend fun checkLocalCosigners(config: MultisigConfig): LocalCosignerCheck =
            LocalCosigners.check(config, keys, sessionSeeds::get)
        override suspend fun createMultisigWallet(name: String, config: MultisigConfig): String? = null
        override fun calculateFingerprint(mnemonic: List<String>, passphrase: String): String? =
            BitcoinService().calculateFingerprint(mnemonic, passphrase)
        override suspend fun setSessionKeyPassphrase(keyId: String, passphrase: String) {
            val words = keys.first { it.keyId == keyId }.mnemonic.split(" ")
            sessionSeeds[keyId] = MnemonicCode.toSeed(words, passphrase).toHexString()
        }
        override fun clearSessionKeyPassphrase(keyId: String) {
            sessionSeeds.remove(keyId)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun close() = scope.cancel()

    private fun viewModel(wallet: MultisigImportWallet) = ImportMultisigViewModel(Application(), wallet, scope)

    /** Waits for what the screen started. */
    private fun settle() = runBlocking { scope.coroutineContext.job.children.toList().forEach { it.join() } }

    private fun ImportMultisigViewModel.scan(text: String) {
        onScan(CompletedScan(ScannedPayload.MultisigSetup(text, MultisigSetupFormat.DESCRIPTOR), text))
        settle()
    }

    private fun ImportMultisigViewModel.enter(passphrase: String) {
        enterKeyPassphrase(passphrase)
        settle()
    }

    private val ImportMultisigViewModel.state get() = uiState.value
    private val ImportMultisigViewModel.localFlags get() = state.parsedConfig?.cosigners?.map { it.isLocal }

    @Test
    fun aSavedKeysFingerprintBesideAnotherKeyIsRefusedBeforeAnythingIsShown() {
        val vm = viewModel(SavedKeysWallet(listOf(abandon.saved("key-abandon"))))
        vm.scan(wsh(abandon.key(xpub = stranger.xpub()), legal.key(), zoo.key()))

        assertEquals(ScreenState.ERROR, vm.state.screenState)
        assertNull(vm.state.parsedConfig)
        assertTrue(vm.state.errorMessage, vm.state.errorMessage.startsWith("Key 73C5DA0A is saved on this phone, but it doesn't give"))
    }

    @Test
    fun anHonestSetupShowsTheSavedKeyAsLocal() {
        val vm = viewModel(SavedKeysWallet(listOf(abandon.saved("key-abandon"))))
        vm.scan(wsh(abandon.key(), legal.key(), zoo.key()))

        assertEquals(ScreenState.PARSED, vm.state.screenState)
        assertEquals(listOf(true, false, false), vm.localFlags)
        assertEquals(listOf(abandon.fingerprint), vm.state.parsedConfig!!.localKeyFingerprints)
    }

    private val withPassphraseKey = wsh(abandon.key(), legalWithPassphrase.key(), zoo.key())

    @Test
    fun aKeyThatAsksForItsPassphraseIsLocalOnlyOnceItIsEntered() {
        val wallet = SavedKeysWallet(listOf(legalWithPassphrase.saved("key-p", savePassphrase = false)))
        val vm = viewModel(wallet)
        vm.scan(withPassphraseKey)
        assertEquals(ScreenState.PARSED, vm.state.screenState)
        assertEquals(listOf(false, false, false), vm.localFlags)
        assertEquals("key-p", vm.state.keyAwaitingPassphrase?.keyId)
        assertFalse("the screen state prints no seed words", vm.state.toString().contains("sausage"))

        vm.enter("Throwaway passphrase 7")
        assertEquals("still asked for", "key-p", vm.state.keyAwaitingPassphrase?.keyId)
        assertTrue(vm.state.keyPassphraseError.startsWith("With that passphrase, the key's fingerprint is "))
        assertTrue("a wrong passphrase is not kept", wallet.sessionSeeds.isEmpty())

        vm.enter(PASSPHRASE)
        assertNull(vm.state.keyAwaitingPassphrase)
        assertEquals(listOf(false, true, false), vm.localFlags)
        assertEquals(setOf("key-p"), wallet.sessionSeeds.keys)
    }

    @Test
    fun cancellingThePassphraseRefusesTheSetupAndDropsTheKeysWords() {
        val vm = viewModel(SavedKeysWallet(listOf(legalWithPassphrase.saved("key-p", savePassphrase = false))))
        vm.scan(withPassphraseKey)
        vm.cancelKeyPassphrase()

        assertEquals(ScreenState.ERROR, vm.state.screenState)
        assertNull(vm.state.keyAwaitingPassphrase)
    }

    @Test
    fun aSetupRefusedOnceThePassphraseIsInDropsThePassphrase() {
        val wallet = SavedKeysWallet(listOf(legalWithPassphrase.saved("key-p", savePassphrase = false)))
        val vm = viewModel(wallet)
        vm.scan(wsh(abandon.key(), legalWithPassphrase.key(xpub = stranger.xpub()), zoo.key()))
        vm.enter(PASSPHRASE)

        assertEquals(ScreenState.ERROR, vm.state.screenState)
        assertNull(vm.state.keyAwaitingPassphrase)
        assertTrue(wallet.sessionSeeds.isEmpty())
    }

    @Test
    fun cancellingTheImportDropsThePassphrase() {
        val wallet = SavedKeysWallet(listOf(legalWithPassphrase.saved("key-p", savePassphrase = false)))
        val vm = viewModel(wallet)
        vm.scan(withPassphraseKey)
        vm.enter(PASSPHRASE)
        assertEquals("premise", setOf("key-p"), wallet.sessionSeeds.keys)

        vm.resetToInitial()
        assertTrue(wallet.sessionSeeds.isEmpty())
    }
}
