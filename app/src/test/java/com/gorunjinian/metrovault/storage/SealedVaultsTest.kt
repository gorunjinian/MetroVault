package com.gorunjinian.metrovault.storage

import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.ALL_TARGETS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DECOY
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DURESS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_NONE
import com.gorunjinian.metrovault.core.crypto.FingerprintSettings
import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import com.gorunjinian.metrovault.core.crypto.SealedSecret
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.storage.AppStorage
import com.gorunjinian.metrovault.core.storage.DuressSession
import com.gorunjinian.metrovault.core.storage.PasswordHash
import com.gorunjinian.metrovault.core.storage.SealedVault
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.Base64

/**
 * What the storage shows to someone who got past the Keystore layer, that nothing gets lost on the
 * way there from an older release's layout, and that a vault opens for its own session only.
 */
class SealedVaultsTest {

    private val phone = Phone()
    private val context = RamContext(phone.dataDirectory)
    private val sessions = SessionKeyManager.getInstance()
    private lateinit var app: AppStorage
    private lateinit var storage: SecureStorage

    @After
    fun close() {
        storage.clearSession()
        phone.close()
    }

    /** A new process, locked. */
    private fun launch() {
        DuressSession.end()
        sessions.clearSession()
        app = phone.launch()
        storage = SecureStorage(context, { app }, ITERATIONS)
    }

    private fun unlock(password: String, byFingerprint: Boolean = false) {
        launch()
        assertTrue(storage.verifyPassword(password, byFingerprint).success)
    }

    private fun setUp(decoy: Boolean = false, duress: Boolean = false) {
        launch()
        assertTrue(storage.setMainPassword(MAIN))
        unlock(MAIN)
        if (decoy) assertEquals(true to null, storage.setDecoyPassword(DECOY))
        if (duress) assertEquals(true to null, storage.setDuressPassword(DURESS))
    }

    private fun wallet(id: String, vararg keyIds: String = arrayOf(id)) = WalletMetadata(
        id, "Savings of $id", DerivationPaths.NATIVE_SEGWIT, "00c0ffee", false, 1L, keyIds = keyIds.toList()
    )

    private fun key(id: String) = WalletKeys(id, "words of $id", "seed of $id", "00c0ffee")

    private fun addWallets(isDecoy: Boolean, vararg ids: String) =
        ids.forEach { assertTrue(storage.saveNewWallet(wallet(it), key(it), isDecoy)) }

    /** Unlocks with [password] and checks that its vault holds exactly the wallets [ids], in that order. */
    private fun assertOpens(password: String, isDecoy: Boolean, vararg ids: String) {
        launch()
        val result = storage.verifyPassword(password)
        assertTrue(result.success)
        assertEquals(isDecoy, result.isDecoy)
        assertHolds(isDecoy, *ids)
    }

    private fun assertHolds(isDecoy: Boolean, vararg ids: String) {
        assertEquals(ids.map { wallet(it) }, storage.loadAllWalletMetadata(isDecoy))
        assertEquals(ids.map { key(it) }.toSet(), storage.loadAllWalletKeys(isDecoy).toSet())
    }

    // ==================== An older release's data ====================

    /** A vault as releases up to 4.1.0 stored it. Its record is of [version], with [iterations]. */
    private inner class OldVault(password: String, private val iterations: Int = ITERATIONS, private val version: Int = 2) {
        private val salt = Phone.randomBytes(32)
        private val masterKey = KeyDerivation.pbkdf2(password, salt, iterations)
        private val key = KeyDerivation.deriveWalletEncryptionKey(masterKey)

        val record: String
            get() {
                val hash = if (version == 1) masterKey else KeyDerivation.deriveVerifier(masterKey)
                val record = PasswordHash(hash, salt, iterations, version).toStorageString()
                return if (version == 1) record.substringBeforeLast(":") else record
            }

        fun entries(vararg ids: String): Map<String, Any> = mapOf<String, Any>(
            "wallet_ids" to ids.toSet(),
            "wallet_key_ids" to ids.toSet(),
            "wallet_order" to JSONArray(ids.toList()).toString(),
            "migration_version" to 2
        ) + ids.associate { "wallet_meta_$it" to wallet(it).toJson() } + ids.associate { id ->
            val sealed = KeyDerivation.encryptAesGcm(key(id).toJson().toByteArray(), key)
            "wallet_key_$id" to Base64.getEncoder().encodeToString(sealed)
        }
    }

    private fun installOldRelease(
        main: OldVault,
        decoy: OldVault? = null,
        duress: OldVault? = null,
        settings: Map<String, Any> = emptyMap()
    ) {
        phone.installOldRelease(
            main = main.entries("z", "a") + ("password_hash" to main.record) +
                (duress?.let { mapOf("duress_password_hash" to it.record) } ?: emptyMap()),
            decoy = decoy?.let { it.entries("d") + ("decoy_password_hash" to it.record) } ?: emptyMap(),
            settings = settings
        )
    }

    // ==================== What can be read without a password ====================

    /** All of the storage, as someone past the Keystore layer sees it. */
    private fun readable() = mapOf("main" to app.main.all, "decoy" to app.decoy.all, "settings" to app.settings.all)

    /** [readable] without what is random: which entries there are, and how large. */
    private fun shape() = readable().mapValues { [_, entries] ->
        entries.toSortedMap().map { [name, value] ->
            name to when {
                name.endsWith("password_hash") -> PasswordHash.fromStorageString(value as String)
                    .let { listOf(it.salt.size, it.hash.size, it.iterations, it.version) }
                value is String -> value.length
                else -> value
            }
        }
    }

    @Test
    fun `the storage looks the same whatever is set up`() {
        setUp()
        val fresh = shape()
        assertEquals(listOf("duress_password_hash", "password_hash", "vault"), fresh.getValue("main").map { it.first })
        assertEquals(listOf("decoy_password_hash", "vault"), fresh.getValue("decoy").map { it.first })
        assertEquals(emptyList<Any>(), fresh.getValue("settings"))
        assertFalse(storage.hasDecoyPassword())
        assertFalse(storage.hasDuressPassword())

        assertTrue(storage.setDecoyPassword(DECOY).first)
        assertEquals(fresh, shape())
        assertTrue(storage.setDuressPassword(DURESS).first)
        assertEquals(fresh, shape())
        addWallets(false, "a", "b", "c")
        assertEquals(fresh, shape())
        unlock(DECOY)
        addWallets(true, "d", "e")
        assertTrue(storage.setOpensSingleWallet(true, isDecoy = true))
        assertEquals(fresh, shape())
        unlock(MAIN)
        assertTrue(storage.removeDuressPassword())
        assertEquals(fresh, shape())
        assertTrue(storage.hasDecoyPassword())
        assertFalse(storage.hasDuressPassword())
    }

    @Test
    fun `an older release's storage looks like any other once its vaults were opened`() {
        setUp()
        val fresh = shape()
        val setups = listOf(
            Triple(OldVault(MAIN), null, null),
            Triple(OldVault(MAIN, 700, 1), OldVault(DECOY, 700, 1), null),
            Triple(OldVault(MAIN, 700), OldVault(DECOY), OldVault(DURESS)),
            Triple(OldVault(MAIN), null, OldVault(DURESS))
        )
        val nothing = phone.run { directory.listFiles()!!.forEach { it.delete() }; keystore.clear(); Saved() }
        for ([main, decoy, duress] in setups) {
            nothing.restore()
            installOldRelease(main, decoy, duress, mapOf("auto_open_single_wallet_main" to true, "auto_open_single_wallet_decoy" to false))
            unlock(MAIN)
            assertEquals(decoy != null, storage.hasDecoyPassword())
            assertEquals(duress != null, storage.hasDuressPassword())
            assertTrue(storage.opensSingleWallet(false))
            if (decoy != null) {
                unlock(DECOY)
                assertFalse(storage.opensSingleWallet(true))
            }
            assertEquals(fresh, shape())
        }
    }

    @Test
    fun `nothing about the wallets can be read`() {
        installOldRelease(OldVault(MAIN), OldVault(DECOY))
        launch()
        assertTrue("premise", "Savings of a" in readable().toString() && "00c0ffee" in readable().toString())
        unlock(MAIN)
        unlock(DECOY)
        for (secret in listOf("Savings", "00c0ffee", "wallet", "84'")) assertFalse(secret, secret in readable().toString())
    }

    @Test
    fun `every fingerprint setup looks the same`() {
        setUp(decoy = true, duress = true)
        val shapes = ALL_TARGETS.map { target ->
            assertTrue(storage.saveFingerprint(target, secretFor(target), slot("one"), isDecoy = false))
            assertEquals(target, storage.fingerprintTarget(isDecoy = false))
            shape()
        }
        unlock(DECOY)
        assertTrue(storage.saveFingerprint(TARGET_DECOY, DECOY, slot("two"), isDecoy = true))
        assertEquals(1, (shapes + listOf(shape())).distinct().size)
        for (target in ALL_TARGETS) assertFalse(target, app.settings.all.toString().contains(target))
    }

    // ==================== Nothing gets lost ====================

    @Test
    fun `old vaults are sealed with everything in them, each at its own unlock`() {
        for ([iterations, version] in listOf(ITERATIONS to 2, 700 to 2, 700 to 1)) {
            installOldRelease(OldVault(MAIN, iterations, version), OldVault(DECOY, iterations, version))
            launch()
            val decoyBefore = app.decoy.all
            assertOpens(MAIN, false, "z", "a")
            assertEquals("the decoy vault waits for its password", decoyBefore, app.decoy.all)
            assertThrows(IllegalStateException::class.java) { storage.loadAllWalletMetadata(true) }

            assertOpens(DECOY, true, "d")
            assertOpens(MAIN, false, "z", "a")
            assertOpens(DECOY, true, "d")
            phone.directory.listFiles()!!.forEach { it.delete() }
        }
    }

    /**
     * Up to 3.8.7, changing the decoy password from a main session left the decoy vault's seeds
     * under the old password. The record held the vault's key then, so it can't stay as it is.
     */
    @Test
    fun `an old record gives no key away although none of its vault's seeds can be read`() {
        val decoy = OldVault(DECOY, 700, 1)
        val lostSeed = OldVault("the password before").entries("d").getValue("wallet_key_d")
        phone.installOldRelease(
            OldVault(MAIN).let { it.entries("z", "a") + ("password_hash" to it.record) },
            decoy.entries("d") + mapOf("decoy_password_hash" to decoy.record, "wallet_key_d" to lostSeed)
        )
        repeat(2) {
            unlock(DECOY)
            val record = PasswordHash.fromStorageString(app.decoy.getString("decoy_password_hash", null)!!)
            assertEquals(PasswordHash.VERSION_VERIFIER, record.version)
            assertThrows(IllegalStateException::class.java) {
                SealedVault.open(app.decoy.getString("vault", null)!!, KeyDerivation.deriveWalletEncryptionKey(record.hash))
            }
            // A main wallet made right after that change is under this password and salt
            assertEquals(PasswordHash.fromStorageString(decoy.record).salt.toList(), record.salt.toList())
            assertEquals(listOf(wallet("d")), storage.loadAllWalletMetadata(true))
            val vaultKey = KeyDerivation.deriveWalletEncryptionKey(sessions.withMasterKey { it.copyOf() })
            assertEquals(lostSeed, SealedVault.open(app.decoy.getString("vault", null)!!, vaultKey)["wallet_key_d"])
        }
        assertOpens(MAIN, false, "z", "a")
    }

    @Test
    fun `an old vault opens and works although it can't be sealed yet`() {
        installOldRelease(OldVault(MAIN, 700, 1), OldVault(DECOY), OldVault(DURESS))
        launch()
        assertTrue(storage.hasMainPassword())
        phone.diskFull = true
        assertOpens(MAIN, false, "z", "a")
        assertTrue(storage.hasDecoyPassword())
        assertTrue(storage.hasDuressPassword())
        assertFalse(app.main.contains("vault"))
        assertFalse(storage.saveNewWallet(wallet("new"), key("new"), false))
        assertHolds(false, "z", "a")

        phone.diskFull = false
        addWallets(false, "new")
        assertOpens(MAIN, false, "z", "a", "new")
        assertOpens(DECOY, true, "d")
    }

    /**
     * Runs [change] on the phone as it is now, killing the app before each of its steps in turn,
     * and [check] after a new start each time.
     */
    private fun killedBeforeEveryStep(prepare: () -> Unit = {}, change: () -> Unit, check: (finished: Boolean) -> Unit) {
        val before = phone.Saved()
        var step = 1
        do {
            before.restore()
            prepare()
            phone.crashBefore(step++)
            val finished = try {
                change()
                true
            } catch (_: Crash) {
                false
            }
            phone.noCrash()
            check(finished)
        } while (!finished)
        assertTrue("premise: it reaches the disk", step > 4)
    }

    @Test
    fun `an unlock that seals an old vault can be killed anywhere`() {
        for (password in listOf(MAIN, DECOY)) {
            clearDisk()
            installOldRelease(OldVault(MAIN, 700, 1), OldVault(DECOY, 700))
            killedBeforeEveryStep(
                prepare = ::launch,
                change = { storage.verifyPassword(password) },
                check = {
                    assertOpens(MAIN, false, "z", "a")
                    assertTrue(storage.hasDecoyPassword())
                    assertOpens(DECOY, true, "d")
                    assertOpens(MAIN, false, "z", "a")
                }
            )
        }
    }

    @Test
    fun `setup, password changes and new passwords can be killed anywhere`() {
        killedBeforeEveryStep(
            prepare = ::launch,
            change = { storage.setMainPassword(MAIN) },
            check = { finished ->
                launch()
                if (finished) assertTrue(storage.hasMainPassword())
                if (storage.hasMainPassword()) assertOpens(MAIN, false) else storage.wipeResidueIfUnprovisioned()
            }
        )
        unlock(MAIN)
        addWallets(false, "a", "b")
        killedBeforeEveryStep(
            prepare = { unlock(MAIN) },
            change = { storage.setDecoyPassword(DECOY) },
            check = { finished ->
                unlock(MAIN)
                assertHolds(false, "a", "b")
                val isSet = storage.hasDecoyPassword()
                if (finished) assertTrue(isSet)
                launch()
                assertEquals(isSet, storage.verifyPassword(DECOY).success)
            }
        )
        unlock(DECOY)
        addWallets(true, "d")
        for ([old, new, isDecoy] in listOf(Triple(MAIN, "another main", false), Triple(DECOY, "another decoy", true))) {
            killedBeforeEveryStep(
                prepare = { unlock(if (isDecoy) "another main" else MAIN) },
                change = {
                    assertTrue(if (isDecoy) storage.changeDecoyPassword(old, new).first else storage.changeMainPassword(old, new).first)
                },
                check = { finished ->
                    launch()
                    val changed = storage.verifyPassword(new).success
                    if (finished) assertTrue(changed)
                    assertOpens(if (changed) new else old, isDecoy, *if (isDecoy) arrayOf("d") else arrayOf("a", "b"))
                    launch()
                    assertFalse(storage.verifyPassword(if (changed) old else new).success)
                }
            )
        }
        assertOpens("another main", false, "a", "b")
    }

    @Test
    fun `an unreadable seed is kept through a password change, but never all of them`() {
        setUp()
        addWallets(false, "a", "b")
        val vaultKey = KeyDerivation.deriveWalletEncryptionKey(sessions.withMasterKey { it.copyOf() })
        fun damage(vararg names: String) {
            val vault = SealedVault.open(app.main.getString("vault", null)!!, vaultKey)
            app.main.edit().putString("vault", SealedVault.seal(vault + names.map { it to "bm90IGEgc2VlZA==" }, vaultKey)).commit()
        }
        damage("wallet_key_a", "wallet_key_b")
        assertFalse(storage.changeMainPassword(MAIN, "another main").first)
        unlock(MAIN)

        assertTrue(storage.saveWalletKey(key("b"), false))
        assertTrue(storage.changeMainPassword(MAIN, "another main").first)
        unlock("another main")
        assertEquals(listOf("a", "b"), storage.loadAllWalletMetadata(false).map { it.id })
        assertEquals(listOf(key("b")), storage.loadAllWalletKeys(false))
    }

    @Test
    fun `the session follows a changed password and works on`() {
        setUp(decoy = true)
        addWallets(false, "a")
        assertTrue(storage.changeMainPassword(MAIN, "another main").first)
        addWallets(false, "b")
        assertTrue(storage.changeDecoyPassword(DECOY, "another decoy").first)
        assertHolds(false, "a", "b")
        assertOpens("another main", false, "a", "b")
        assertOpens("another decoy", true)
    }

    @Test
    fun `entries an older release left without a decoy password come back with a new one`() {
        val lost = OldVault(DECOY)
        phone.installOldRelease(OldVault(MAIN).let { it.entries("a") + ("password_hash" to it.record) }, lost.entries("d"))
        unlock(MAIN)
        assertFalse(storage.hasDecoyPassword())
        assertEquals(lost.entries("d").keys, app.decoy.all.keys)
        assertTrue(storage.setDecoyPassword(DECOY).first)
        unlock(DECOY)
        assertEquals(listOf(wallet("d")), storage.loadAllWalletMetadata(true))
    }

    // ==================== A vault opens for its own session only ====================

    private fun assertUnavailable(isDecoy: Boolean) {
        val before = readable()
        assertThrows(IllegalStateException::class.java) { storage.loadAllWalletMetadata(isDecoy) }
        assertThrows(IllegalStateException::class.java) { storage.loadAllWalletKeys(isDecoy) }
        assertThrows(IllegalStateException::class.java) { storage.loadWalletKey("a", isDecoy) }
        assertNull(storage.loadWalletMetadata("a", isDecoy))
        assertFalse(storage.saveWalletMetadata(wallet("a"), isDecoy))
        assertFalse(storage.saveNewWallet(wallet("a"), key("a"), isDecoy))
        assertFalse(storage.saveWalletKey(key("a"), isDecoy))
        assertFalse(storage.saveWalletOrder(listOf("a"), isDecoy))
        assertFalse(storage.deleteWallet("a", isDecoy))
        assertFalse(storage.deleteWalletKey("a", isDecoy))
        assertFalse(storage.runMigrationIfNeeded(isDecoy))
        assertFalse(storage.setOpensSingleWallet(true, isDecoy))
        assertFalse(storage.opensSingleWallet(isDecoy))
        assertEquals("nothing is written", before, readable())
    }

    @Test
    fun `a vault that isn't the session's is never taken for an empty one`() {
        installOldRelease(OldVault(MAIN), OldVault(DECOY))
        launch()
        repeat(2) { // as older releases left it, then sealed
            launch()
            assertUnavailable(false)
            assertUnavailable(true)
            assertFalse(storage.hasDecoyPassword())
            assertFalse(storage.setDecoyPassword("another decoy").first)
            assertFalse(storage.setDuressPassword("a duress password").first)
            assertFalse(storage.removeDuressPassword())
            unlock(MAIN)
            assertUnavailable(true)
            unlock(DECOY)
            assertUnavailable(false)
            assertFalse(storage.hasDuressPassword())
        }
        assertOpens(MAIN, false, "z", "a")
        assertOpens(DECOY, true, "d")
    }

    @Test
    fun `a filled up decoy vault opens for no one, and a second decoy password can't replace the first`() {
        setUp()
        assertUnavailable(true)
        launch()
        assertFalse(storage.verifyPassword(DECOY).success)
        unlock(MAIN)
        assertTrue(storage.setDecoyPassword(DECOY).first)
        assertFalse(storage.setDecoyPassword("another decoy").first)
        assertOpens(DECOY, true)
    }

    // ==================== Wallets and their keys in one write ====================

    @Test
    fun `a deleted wallet takes its keys along, except those another wallet uses`() {
        setUp()
        addWallets(false, "a", "b")
        assertTrue(storage.saveWalletMetadata(wallet("shares-a", "a"), false))

        assertTrue(storage.deleteWallet("a", false))
        assertEquals(setOf("a", "b"), storage.loadAllWalletKeys(false).map { it.keyId }.toSet())
        assertTrue(storage.deleteWallet("shares-a", false))
        assertHolds(false, "b")
        assertTrue(storage.deleteWallet("b", false))
        assertHolds(false)
    }

    @Test
    fun `a wallet that can't be read keeps every key`() {
        val old = OldVault(MAIN)
        phone.installOldRelease(old.entries("a", "b") + mapOf("password_hash" to old.record, "wallet_meta_b" to "not json"))
        unlock(MAIN)
        assertTrue(storage.deleteWallet("a", false))
        assertEquals(setOf("a", "b"), storage.loadAllWalletKeys(false).map { it.keyId }.toSet())
    }

    @Test
    fun `a key goes with its wallets or not at all`() {
        setUp()
        addWallets(false, "a", "b")
        val multisig = wallet("m", "a", "b")
        assertTrue(storage.saveNewWallet(multisig, null, false))

        assertFalse("the multisig uses it", storage.deleteWalletKey("a", setOf("a"), emptyList(), false))
        assertEquals(listOf("a", "b", "m"), storage.loadAllWalletMetadata(false).map { it.id })
        assertTrue(storage.deleteWalletKey("a", setOf("a"), listOf(multisig.copy(keyIds = listOf("b"))), false))
        assertEquals(listOf("b", "m"), storage.loadAllWalletMetadata(false).map { it.id })
        assertEquals(listOf(key("b")), storage.loadAllWalletKeys(false))
    }

    // ==================== Fingerprint ====================

    private fun slot(name: String) = SealedSecret("$name-ciphertext", "$name-iv")

    private fun secretFor(target: String) = when (target) {
        TARGET_MAIN -> MAIN
        TARGET_DECOY -> DECOY
        else -> "random"
    }

    @Test
    fun `each session knows what it may about the fingerprint`() {
        setUp(decoy = true)
        for (target in ALL_TARGETS) {
            unlock(MAIN)
            assertTrue(storage.saveFingerprint(target, secretFor(target), slot(target), isDecoy = false))
            unlock(MAIN)
            assertEquals(target, storage.fingerprintTarget(false))
            unlock(DECOY)
            assertEquals(if (target == TARGET_DECOY) TARGET_DECOY else TARGET_NONE, storage.fingerprintTarget(true))
            launch()
            assertEquals(TARGET_NONE, storage.fingerprintTarget(false))
        }
        unlock(DECOY)
        assertFalse(storage.saveFingerprint(TARGET_MAIN, MAIN, slot("x"), isDecoy = true))
        assertTrue(storage.saveFingerprint(TARGET_DECOY, DECOY, slot("x"), isDecoy = true))
        unlock(MAIN)
        assertEquals(TARGET_DECOY, storage.fingerprintTarget(false))
        assertFalse("not the decoy password", storage.saveFingerprint(TARGET_DECOY, "wrong", slot("y"), isDecoy = false))
        storage.disableFingerprint()
        assertEquals(TARGET_NONE, storage.fingerprintTarget(false))
        assertEquals(mapOf("biometrics_enabled" to false, "biometric_auto_prompt" to false), app.settings.all)
    }

    @Test
    fun `a fingerprint opens only the vault it was set up for`() {
        setUp(decoy = true)
        assertTrue(storage.saveFingerprint(TARGET_DECOY, DECOY, slot("one"), isDecoy = false))
        launch()
        assertTrue(storage.verifyPassword(DECOY, byFingerprint = true).isDecoy)
        launch()
        assertFalse(storage.verifyPassword(MAIN, byFingerprint = true).success)
        assertFalse(sessions.isSessionActive.value)
        assertEquals("no guess", 0, storage.getFailedAttemptCount())
    }

    @Test
    fun `a password change ends the fingerprint setup that holds the old one, and no other`() {
        for (target in ALL_TARGETS) for (changed in listOf(TARGET_MAIN, TARGET_DECOY)) {
            setUpAgain()
            assertTrue(storage.saveFingerprint(target, secretFor(target), slot("one"), isDecoy = false))
            assertTrue(
                if (changed == TARGET_MAIN) storage.changeMainPassword(MAIN, "another").first
                else storage.changeDecoyPassword(DECOY, "another").first
            )
            assertEquals(if (target == changed) TARGET_NONE else target, storage.fingerprintTarget(false))
            assertEquals(target != changed, app.settings.getBoolean("biometrics_enabled", false))
            assertEquals(target != changed, FingerprintSettings.read(app.settings.all) != null)
        }
    }

    private fun setUpAgain() {
        launch()
        storage.wipeAllData()
        setUp(decoy = true)
    }

    private val oldFingerprintFile get() = context.getSharedPreferences("biometric_prefs", 0)

    private fun installOldFingerprint(target: Int, version: Int = 2, autoPrompt: Boolean = true) {
        installOldRelease(
            OldVault(MAIN, 700), OldVault(DECOY), OldVault(DURESS),
            mapOf("biometrics_enabled" to true, "biometric_target_code" to target, "biometric_auto_prompt" to autoPrompt)
        )
        oldFingerprintFile.edit().putString("encrypted_pass", "ct").putString("iv", "iv").putInt("slot_version", version).commit()
        launch()
        storage.takeOverFingerprintSlot()
        assertTrue(oldFingerprintFile.all.isEmpty())
    }

    private fun plainTargetStored() = app.settings.contains("biometric_target_code")

    @Test
    fun `a target in the clear goes once the fingerprint has opened its vault`() {
        for ([code, target, password] in listOf(Triple(1, TARGET_MAIN, MAIN), Triple(2, TARGET_DECOY, DECOY))) {
            installOldFingerprint(code)
            val isDecoy = target == TARGET_DECOY
            unlock(password)
            assertTrue("typing the password proves nothing about the slot", plainTargetStored())
            assertEquals(target, storage.fingerprintTarget(isDecoy))

            unlock(password, byFingerprint = true)
            assertFalse(plainTargetStored())
            assertEquals(target, storage.fingerprintTarget(isDecoy))
            unlock(MAIN)
            assertEquals(target, storage.fingerprintTarget(false))
            assertTrue(FingerprintSettings.mayPromptByItself(app.settings.all))
            unlock(password, byFingerprint = true)
            clearDisk()
        }
    }

    @Test
    fun `a duress target in the clear goes at the first main unlock`() {
        installOldFingerprint(3)
        assertFalse(FingerprintSettings.mayPromptByItself(app.settings.all))
        unlock(DECOY)
        assertTrue(plainTargetStored())
        assertEquals(TARGET_NONE, storage.fingerprintTarget(true))
        unlock(MAIN)
        assertFalse(plainTargetStored())
        assertEquals(TARGET_DURESS, storage.fingerprintTarget(false))
        assertFalse(FingerprintSettings.mayPromptByItself(app.settings.all))
        // The slot turns out to hold the main password: an old setup cut short. It opens nothing
        launch()
        assertFalse(storage.verifyPassword(MAIN, byFingerprint = true).success)
    }

    @Test
    fun `a slot of 4_0_0 or older keeps its target until it is set up again`() {
        for ([code, target] in listOf(1 to TARGET_MAIN, 2 to TARGET_DECOY, 3 to TARGET_DURESS)) {
            installOldFingerprint(code, version = 1)
            if (target != TARGET_DURESS) unlock(secretFor(target), byFingerprint = true)
            unlock(MAIN)
            assertEquals("biometric_key_$target", FingerprintSettings.read(app.settings.all)!!.keyAlias)
            assertEquals(target, storage.fingerprintTarget(false))

            assertTrue(storage.saveFingerprint(target, secretFor(target), slot("new"), isDecoy = false))
            assertFalse(plainTargetStored())
            assertEquals(target, storage.fingerprintTarget(false))
            clearDisk()
        }
    }

    @Test
    fun `a target without a slot is forgotten`() {
        installOldRelease(OldVault(MAIN), settings = mapOf("biometrics_enabled" to false, "biometric_target_code" to 0))
        unlock(MAIN)
        assertEquals(mapOf("biometrics_enabled" to false), app.settings.all)
    }

    private fun clearDisk() {
        phone.directory.listFiles()!!.forEach { it.delete() }
        phone.keystore.clear()
    }

    @Test
    fun `taking over the old slot can be killed anywhere`() {
        installOldRelease(OldVault(MAIN), settings = mapOf("biometrics_enabled" to true, "biometric_target_code" to 1))
        repeat(2) { launch(); storage.hasMainPassword() }
        val old = mapOf("encrypted_pass" to "ct", "iv" to "iv")
        killedBeforeEveryStep(
            prepare = {
                val editor = oldFingerprintFile.edit().putInt("slot_version", 2)
                old.forEach { [name, value] -> editor.putString(name, value) }
                editor.commit()
                launch()
            },
            change = { storage.takeOverFingerprintSlot() },
            check = {
                launch()
                storage.takeOverFingerprintSlot()
                assertEquals("ct", FingerprintSettings.read(app.settings.all)!!.ciphertext)
                assertTrue(oldFingerprintFile.all.isEmpty())
            }
        )
    }

    /** An older release's fingerprint setup for [target], which can't be moved at the first launch. */
    private fun failToMoveOldFingerprint(target: Int, failure: Phone.() -> Unit) {
        installOldRelease(
            OldVault(MAIN, 700), OldVault(DECOY), OldVault(DURESS),
            mapOf("biometrics_enabled" to true, "biometric_target_code" to target)
        )
        oldFingerprintFile.edit().putString("encrypted_pass", "ct").putString("iv", "iv").putInt("slot_version", 2).commit()
        launch()
        app.open()
        phone.failure()
        try {
            storage.takeOverFingerprintSlot()
        } catch (_: IOException) {
            // As SettingsViewModel does: the app goes on without the fingerprint
        }
        phone.diskFull = false
        assertNull(FingerprintSettings.read(app.settings.all))
        assertTrue(slotFile.exists())
    }

    private val slotFile get() = context.preferenceFile("biometric_prefs")

    @Test
    fun `an old slot that can't be moved at one launch is moved at the next, whatever is unlocked meanwhile`() {
        val failures = listOf<Phone.() -> Unit>(
            { diskFull = true },
            { // The file can't be read: here because a directory is in its place
                context.failToLoad("biometric_prefs")
                slotFile.renameTo(File(slotFile.path + ".aside"))
                slotFile.mkdir()
            }
        )
        for ([code, target] in listOf(1 to TARGET_MAIN, 2 to TARGET_DECOY, 3 to TARGET_DURESS)) for (failure in failures) {
            failToMoveOldFingerprint(code, failure)
            for ((password, isDecoy) in listOf(MAIN to false, DECOY to true)) {
                assertTrue(storage.verifyPassword(password).success)
                assertHolds(isDecoy, *if (isDecoy) arrayOf("d") else arrayOf("z", "a"))
                assertEquals("nothing to open yet", TARGET_NONE, storage.fingerprintTarget(isDecoy))
                sessions.clearSession()
            }
            File(slotFile.path + ".aside").let { if (it.exists()) { slotFile.delete(); it.renameTo(slotFile) } }

            launch()
            storage.takeOverFingerprintSlot()
            assertEquals("ct", FingerprintSettings.read(app.settings.all)!!.ciphertext)
            assertFalse(slotFile.exists())
            assertTrue(storage.verifyPassword(MAIN).success)
            assertEquals(target, storage.fingerprintTarget(false))
            clearDisk()
        }
    }

    @Test
    fun `a slot still waiting to be moved doesn't outlive the password it holds`() {
        for ([code, changesDecoy, stays] in listOf(
            Triple(1, false, false), Triple(1, true, true), Triple(2, true, false), Triple(3, false, true)
        )) {
            failToMoveOldFingerprint(code) { diskFull = true }
            assertTrue(storage.verifyPassword(MAIN).success)
            val change = if (changesDecoy) storage.changeDecoyPassword(DECOY, "new one") else storage.changeMainPassword(MAIN, "new one")
            assertEquals(true to null, change)

            launch()
            storage.takeOverFingerprintSlot()
            assertEquals("target $code, decoy $changesDecoy", stays, FingerprintSettings.read(app.settings.all) != null)
            assertEquals(stays, app.settings.getBoolean("biometrics_enabled", false))
            assertFalse(slotFile.exists())
            clearDisk()
        }
    }

    @Test
    fun `an old slot file that holds nothing, or is damaged, goes with its target`() {
        for (content in listOf(RamContext.PREFERENCE_XML_HEADER + "<map />", RamContext.PREFERENCE_XML_HEADER + "<map>\n    <string na", "")) {
            installOldRelease(OldVault(MAIN), settings = mapOf("biometrics_enabled" to true, "biometric_target_code" to 1))
            context.failToLoad("biometric_prefs")
            slotFile.run { parentFile!!.mkdirs(); writeText(content) }
            launch()
            storage.takeOverFingerprintSlot()
            assertFalse(slotFile.exists())
            assertTrue(storage.verifyPassword(MAIN).success)
            assertFalse(plainTargetStored())
            clearDisk()
        }
    }

    // ==================== Duress ====================

    /** Opens the fake session and says whether it takes any password, or else only the duress one. */
    private fun duressSessionTakesAnything(fingerprintSecret: String?): Boolean {
        launch()
        storage.enterDuressSession(fingerprintSecret)
        assertNull(phone.storedBytes())
        assertTrue(storage.saveNewWallet(wallet("fake"), key("fake"), true))
        assertHolds(true, "fake")
        assertNull("the fake wallet stays in RAM", phone.storedBytes())
        val takesAnything = storage.classifyPassword("whatever") == SecureStorage.PasswordOwner.DECOY
        assertEquals(SecureStorage.PasswordOwner.DECOY, storage.classifyPassword(DURESS))
        return takesAnything
    }

    @Test
    fun `a duress session's prompts take the duress password if there is one`() {
        setUp(duress = true)
        val withPassword = phone.Saved()
        assertFalse(duressSessionTakesAnything(fingerprintSecret = null))

        withPassword.restore()
        unlock(MAIN)
        assertTrue(storage.saveFingerprint(TARGET_DURESS, "random", slot("one"), isDecoy = false))
        val withBoth = phone.Saved()
        assertFalse(duressSessionTakesAnything("random"))

        withBoth.restore()
        unlock(MAIN)
        assertTrue(storage.removeDuressPassword())
        assertTrue("the record is a filler", duressSessionTakesAnything("random"))

        withBoth.restore()
        unlock(MAIN)
        assertTrue(storage.removeDuressPassword())
        assertTrue(storage.setDuressPassword(DURESS).first)
        assertEquals(TARGET_DURESS, storage.fingerprintTarget(false))
        assertFalse(duressSessionTakesAnything("random"))
    }

    @Test
    fun `the duress password is recognized after every way to get there`() {
        installOldRelease(OldVault(MAIN, 700, 1), duress = OldVault(DURESS))
        launch()
        assertTrue(storage.verifyPassword(DURESS).isDuress)
        unlock(MAIN)
        launch()
        assertTrue(storage.verifyPassword(DURESS).isDuress)
        unlock(MAIN)
        assertTrue(storage.changeMainPassword(MAIN, "another main").first)
        launch()
        assertTrue(storage.verifyPassword(DURESS).isDuress)
        unlock("another main")
        assertTrue(storage.removeDuressPassword())
        launch()
        assertFalse(storage.verifyPassword(DURESS).isDuress)
        assertNotEquals(null, phone.storedBytes())
    }

    private companion object {
        const val MAIN = "main password"
        const val DECOY = "decoy password"
        const val DURESS = "duress password"

        /** Far fewer than the app's, so that every case can be tried. */
        const val ITERATIONS = 1000
    }
}
