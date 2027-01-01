package com.gorunjinian.metrovault.storage

import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.storage.DuressSession
import com.gorunjinian.metrovault.core.storage.SealedVault
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ABANDON
import com.gorunjinian.metrovault.multisig.LocalKeyVectors.ZOO
import com.gorunjinian.metrovault.multisig.TestSeed
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/**
 * Seeds stored by releases before 3.5.0 (one `wallet_secrets_` entry per wallet) become shared
 * keys at login. Releases up to 4.1.0 marked the vault upgraded even when a wallet had been
 * skipped, and never tried it again. Runs on a vault held in RAM, as in a duress session.
 */
class SeedUpgradeTest {

    private val sessions = SessionKeyManager.getInstance()

    /** What the main vault holds, inside its seal. */
    private val vault: Map<String, Any>
        get() = SealedVault.open(DuressSession.mainPrefs.getString("vault", null)!!, vaultKey)
    private val vaultKey = KeyDerivation.deriveWalletEncryptionKey(MASTER_KEY)
    private lateinit var storage: SecureStorage

    @Before
    fun open() {
        DuressSession.start(acceptAnyPassword = true)
        sessions.initializeSessionWithMasterKey(MASTER_KEY.copyOf(), sessions.currentGeneration())
        storage = SecureStorage(RamContext())
    }

    @After
    fun close() {
        sessions.clearSession()
        DuressSession.end()
    }

    /** A wallet as releases before 3.5.0 left it: listed, with its seed in an entry of its own. */
    private fun storeOldWallet(id: String, seed: TestSeed, secrets: String = secretsOf(seed)) {
        val metadata = WalletMetadata(
            id = id,
            name = id,
            derivationPath = DerivationPaths.NATIVE_SEGWIT,
            masterFingerprint = seed.fingerprint,
            hasPassphrase = false,
            createdAt = 1L
        )
        assertTrue(storage.saveWalletMetadata(metadata, false))
        val sealed = SealedVault.seal(vault + ("wallet_secrets_$id" to secrets), vaultKey)
        DuressSession.mainPrefs.edit().putString("vault", sealed).commit()
    }

    private fun secretsOf(seed: TestSeed): String {
        val json = JSONObject().put("mnemonic", seed.words.joinToString(" ")).put("passphrase", "")
        return Base64.getEncoder().encodeToString(sessions.encrypt(json.toString().toByteArray()))
    }

    private fun markedUpgraded() = vault["migration_version"] == 2

    private fun mnemonicOf(walletId: String): String {
        val keyId = storage.loadWalletMetadata(walletId, false)!!.keyIds.single()
        return storage.loadWalletKey(keyId, false)!!.mnemonic
    }

    @Test
    fun `every wallet gets its key and the old entries go`() {
        storeOldWallet("a", TestSeed(ABANDON))
        storeOldWallet("z", TestSeed(ZOO))

        assertTrue(storage.runMigrationIfNeeded(false))

        assertEquals(ABANDON, mnemonicOf("a"))
        assertEquals(ZOO, mnemonicOf("z"))
        assertEquals(setOf("Key 1", "Key 2"), storage.loadAllWalletKeys(false).map { it.label }.toSet())
        assertTrue(vault.keys.none { it.startsWith("wallet_secrets_") })
        assertTrue(markedUpgraded())
    }

    @Test
    fun `a wallet that can't be read keeps its entry and the vault isn't marked upgraded`() {
        storeOldWallet("a", TestSeed(ABANDON))
        storeOldWallet("broken", TestSeed(ZOO), secrets = "bm90IGVuY3J5cHRlZCB3aXRoIHRoZSBzZXNzaW9uIGtleQ==")

        assertFalse(storage.runMigrationIfNeeded(false))

        assertEquals(ABANDON, mnemonicOf("a"))
        assertTrue("wallet_secrets_broken" in vault)
        assertFalse(markedUpgraded())
    }

    @Test
    fun `a wallet skipped by an older release is upgraded although the vault is marked`() {
        storeOldWallet("a", TestSeed(ABANDON))
        assertTrue(storage.runMigrationIfNeeded(false))
        storeOldWallet("skipped", TestSeed(ZOO))
        storeOldWallet("skipped-same-seed", TestSeed(ABANDON))
        assertTrue(markedUpgraded())

        assertTrue(storage.runMigrationIfNeeded(false))

        assertEquals(ZOO, mnemonicOf("skipped"))
        // The seed the vault already holds isn't stored a second time
        assertEquals(
            storage.loadWalletMetadata("a", false)!!.keyIds,
            storage.loadWalletMetadata("skipped-same-seed", false)!!.keyIds
        )
        assertEquals(2, storage.loadAllWalletKeys(false).size)
        assertEquals(listOf("Key 1", "Key 2"), storage.loadAllWalletKeys(false).map { it.label }.sorted())
    }

    @Test
    fun `a lock during the upgrade leaves it to the next login`() {
        storeOldWallet("a", TestSeed(ABANDON))
        sessions.clearSession()

        assertFalse(storage.runMigrationIfNeeded(false))
        assertTrue("wallet_secrets_a" in vault)
        assertFalse(markedUpgraded())
    }

    @Test
    fun `deleting a wallet takes it out of the list, the index and the order`() {
        storeOldWallet("a", TestSeed(ABANDON))
        storeOldWallet("z", TestSeed(ZOO))
        storage.saveWalletOrder(listOf("z", "a"), false)

        assertTrue(storage.deleteWallet("a", false))

        assertEquals(setOf("z"), storage.getWalletIds(false))
        assertEquals(listOf("z"), storage.loadWalletOrder(false))
        assertTrue(vault.keys.none { it.endsWith("_a") })
    }

    private companion object {
        val MASTER_KEY = ByteArray(32) { 0x5A }
    }
}
