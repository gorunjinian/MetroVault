package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.data.model.WalletMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A key whose wallets already disagree about its passphrase, as older versions could leave one: it
 * holds the full seed, which some wallets read without asking, while others ask for the passphrase
 * that seed contains. Nothing on it is changed automatically, and no new wallet may join it, with
 * or without saving the passphrase, until one side is removed.
 */
class StoredPassphraseConflictTest {

    private fun wallet(
        name: String,
        path: String,
        keyId: String = "k",
        hasPassphrase: Boolean = false,
        isMultisig: Boolean = false
    ) = WalletMetadata(
        id = "wallet-$name",
        name = name,
        derivationPath = path,
        masterFingerprint = "a1b2c3d4",
        hasPassphrase = hasPassphrase,
        createdAt = 0L,
        isMultisig = isMultisig,
        keyIds = listOf(keyId)
    )

    private val asking = wallet("Imported Wallet", "m/84'/0'/0'", hasPassphrase = true)
    private val saving = wallet("New Wallet", "m/86'/0'/0'")

    @Test
    fun aFullSeedKeyWithWalletsThatAskAndWalletsThatDontIsReported() {
        val conflict = PassphraseManager.storedPassphraseConflict("k", listOf(asking, saving), keyHoldsFullSeed = true)

        assertEquals(listOf(asking), conflict?.asking)
        assertEquals(listOf(saving), conflict?.saving)
    }

    @Test
    fun aMultisigReadsTheStoredSeedWithoutAsking() {
        val vault = wallet("Vault", "multisig/2of3", isMultisig = true)

        assertEquals(listOf(vault), PassphraseManager.storedPassphraseConflict("k", listOf(asking, vault), true)?.saving)
    }

    @Test
    fun keysWhoseWalletsAgreeAreNotReported() {
        // On the base seed the passphrase is not stored, whoever asks
        assertNull(PassphraseManager.storedPassphraseConflict("k", listOf(asking, saving), keyHoldsFullSeed = false))
        assertNull(PassphraseManager.storedPassphraseConflict("k", listOf(saving), keyHoldsFullSeed = true))
        // A full seed no wallet reads is dropped at the next login
        assertNull(PassphraseManager.storedPassphraseConflict("k", listOf(asking), keyHoldsFullSeed = true))
        // Wallets on other keys don't count
        assertNull(PassphraseManager.storedPassphraseConflict("k", listOf(asking, saving.copy(keyIds = listOf("other"))), true))
    }

    @Test
    fun aNewWalletIsRefusedNamingBothSides() {
        val message = WalletCreationManager.storedPassphraseConflictMessage(
            PassphraseManager.StoredPassphraseConflict("k", listOf(asking), listOf(saving))
        )

        assertTrue(message, message.startsWith("“New Wallet” (m/86'/0'/0') opens without this passphrase"))
        assertTrue(message, message.contains("while “Imported Wallet” (m/84'/0'/0'), with the same seed and passphrase, asks for it"))
        assertTrue(message, message.contains("remove “New Wallet” (m/86'/0'/0') to take the passphrase off the device"))
    }
}
