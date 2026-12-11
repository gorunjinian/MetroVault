package com.gorunjinian.metrovault.domain.manager

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.storage.DuressSession
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.data.repository.WalletListStore
import com.gorunjinian.metrovault.data.repository.WalletRepository
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ABANDON
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.LEGAL
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.PASSPHRASE
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.STRANGER
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ZOO
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.parseSetup
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.wsh
import com.gorunjinian.metrovault.multisig.TestSeed
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * Which saved keys a multisig wallet is registered with: [WalletCreationManager.createMultisigWallet]
 * and [SecureStorage.refreshMultisigKeyBindings] on a vault held in RAM, as in a duress session.
 * A key can't be stored here (SecureStorage encodes it with android.util.Base64, a stub in unit
 * tests), so the manager is given the saved keys; the wallets it writes are read back from the vault.
 */
class MultisigKeyBindingTest {

    private val abandon = TestSeed(ABANDON)
    private val legal = TestSeed(LEGAL)
    private val zoo = TestSeed(ZOO)
    private val stranger = TestSeed(STRANGER)
    private val legalWithPassphrase = TestSeed(LEGAL, PASSPHRASE)

    private val savedAbandon = abandon.saved("key-abandon")
    private val savedLegal = legal.saved("key-legal")

    private val honest = wsh(abandon.key(), legal.key(), zoo.key())
    private val forged = wsh(abandon.key(xpub = stranger.xpub()), legal.key(), zoo.key())

    private var mainKeys = emptyList<WalletKeys>()
    private var decoyKeys = emptyList<WalletKeys>()
    private lateinit var storage: SecureStorage
    private lateinit var manager: WalletCreationManager

    /** A Context whose SharedPreferences live in RAM; nothing else of it is used. */
    private class RamContext : ContextWrapper(null) {
        private val prefs = HashMap<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefs.getOrPut(name.orEmpty()) { InMemorySharedPreferences() }
    }

    @Before
    fun open() {
        DuressSession.start(acceptAnyPassword = true)
        val sessions = SessionKeyManager.getInstance()
        sessions.initializeSessionWithMasterKey(ByteArray(32) { 0x5A }, sessions.currentGeneration())
        storage = SecureStorage(RamContext())
        val bitcoinService = BitcoinService()
        val passphraseManager = PassphraseManager(storage, bitcoinService)
        val walletList = WalletListStore()
        val repository = WalletRepository(storage, bitcoinService, passphraseManager, ConcurrentHashMap(), walletList) { false }
        manager = WalletCreationManager(
            storage, bitcoinService, SilentPaymentManager(), passphraseManager, SessionKeyManager.getInstance(),
            repository, walletList, savedKeys = { decoy -> if (decoy) decoyKeys else mainKeys }
        )
    }

    @After
    fun close() {
        SessionKeyManager.getInstance().clearSession()
        DuressSession.end()
    }

    /** [text] parsed as the import screen parses it, cosigners with [local] fingerprints marked local. */
    private fun create(text: String, local: List<String>, decoy: Boolean = false): String? =
        runBlocking { manager.createMultisigWallet("Multisig", parseSetup(text, local), decoy) }

    private fun stored(id: String): WalletMetadata = storage.loadWalletMetadata(id, false) ?: throw AssertionError("not stored")

    // ==================== createMultisigWallet ====================

    @Test
    fun creationRefusesAForgedSlotItIsHandedAsLocal() {
        mainKeys = listOf(savedAbandon)
        assertNull(create(forged, listOf(abandon.fingerprint)))
        assertTrue(storage.loadAllWalletMetadata(false).isEmpty())
    }

    @Test
    fun creationBindsTheProvenKeyWhateverTheCallerMarked() {
        mainKeys = listOf(savedAbandon)
        val marked = parseSetup(honest, emptyList()).let { config ->
            config.copy(cosigners = config.cosigners.map { it.copy(isLocal = true, keyId = "made-up") })
        }
        val id = runBlocking { manager.createMultisigWallet("Multisig", marked, false) } ?: throw AssertionError("refused")

        val wallet = stored(id)
        assertEquals(listOf("key-abandon"), wallet.keyIds)
        assertEquals(listOf(true, false, false), wallet.multisigConfig!!.cosigners.map { it.isLocal })
        assertEquals(listOf("key-abandon", null, null), wallet.multisigConfig!!.cosigners.map { it.keyId })
        assertEquals(listOf(abandon.fingerprint), wallet.multisigConfig!!.localKeyFingerprints)
    }

    @Test
    fun creationRefusesAKeyNotCheckedForWantOfItsPassphrase() {
        mainKeys = listOf(legalWithPassphrase.saved("key-p", savePassphrase = false))
        assertNull(create(wsh(abandon.key(), legalWithPassphrase.key(), zoo.key()), listOf(legalWithPassphrase.fingerprint)))
    }

    @Test
    fun creationReadsTheOpenVaultsKeys() {
        decoyKeys = listOf(savedAbandon)
        assertNull("the main vault holds no key of the setup", create(honest, listOf(abandon.fingerprint)))
        assertNull(create(forged, listOf(abandon.fingerprint), decoy = true))
        assertNotNull(create(honest, listOf(abandon.fingerprint), decoy = true))
    }

    // ==================== refreshMultisigKeyBindings ====================

    /**
     * A multisig registered with LEGAL saved and ABANDON not, ABANDON's slot listing [abandonXpub];
     * then ABANDON is saved and the bindings are refreshed, as creating its wallet does.
     */
    private fun registerThenSaveAbandon(
        abandonXpub: String,
        proves: (WalletKeys, com.gorunjinian.metrovault.data.model.CosignerInfo) -> Boolean =
            { key, cosigner -> LocalCosigners.proves(key, cosigner, sessionSeed = null) }
    ): WalletMetadata {
        mainKeys = listOf(savedLegal)
        val id = create(wsh(abandon.key(xpub = abandonXpub), legal.key(), zoo.key()), listOf(legal.fingerprint))
            ?: throw AssertionError("premise: registered with LEGAL")
        mainKeys = listOf(savedLegal, savedAbandon)
        storage.refreshMultisigKeyBindings(false, mainKeys, proves)
        return stored(id)
    }

    @Test
    fun aKeySavedLaterIsNotBoundToAForgedSlot() {
        val wallet = registerThenSaveAbandon(stranger.xpub())
        assertEquals(listOf(false, true, false), wallet.multisigConfig!!.cosigners.map { it.isLocal })
        assertEquals(listOf("key-legal"), wallet.keyIds)
    }

    @Test
    fun aKeySavedLaterIsBoundToItsHonestSlot() {
        val wallet = registerThenSaveAbandon(abandon.xpub())
        assertEquals(listOf(true, true, false), wallet.multisigConfig!!.cosigners.map { it.isLocal })
        assertEquals(setOf("key-abandon", "key-legal"), wallet.keyIds.toSet())
    }

    @Test
    fun aKeyAlreadyBoundStaysBound() {
        mainKeys = listOf(savedAbandon)
        val id = create(honest, listOf(abandon.fingerprint)) ?: throw AssertionError("premise: registered")
        storage.refreshMultisigKeyBindings(false, mainKeys) { _, _ -> false }
        assertEquals(listOf("key-abandon"), stored(id).keyIds)
    }
}
