package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.data.model.WalletMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notice shown once after unlock for each key whose wallets disagree about its passphrase: a
 * wallet asks for the passphrase while another reads the full seed holding it without asking.
 * It names both, and changes nothing.
 */
class StoredPassphraseNoticeTest {

    private fun wallet(
        name: String,
        path: String,
        keyId: String,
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

    private val asking = wallet("Imported Wallet", "m/84'/0'/0'", "mixed", hasPassphrase = true)
    private val saving = wallet("New Wallet", "m/86'/0'/0'", "mixed")

    @Test
    fun theKeysToTellAboutAreTheFullSeedKeysWithBothKindsOfWallet() {
        val wallets = listOf(
            asking, saving,
            // Both kinds, but the key holds only the base seed
            wallet("Asks", "m/84'/0'/1'", "base", hasPassphrase = true), wallet("Saves", "m/86'/0'/1'", "base"),
            // One kind only
            wallet("Session only", "m/84'/0'/2'", "asking", hasPassphrase = true),
            wallet("Saved", "m/84'/0'/3'", "saving"),
        )
        val asked = mutableListOf<String>()

        val found = PassphraseManager.storedPassphraseConflicts(wallets) { keyId -> asked += keyId; keyId != "base" }

        assertEquals(listOf(PassphraseManager.StoredPassphraseConflict("mixed", listOf(asking), listOf(saving))), found)
        assertEquals("only keys with both kinds of wallet are loaded", listOf("mixed", "base"), asked)
    }

    @Test
    fun theNoticeNamesBothWalletsAndWhatTakesThePassphraseOffTheDevice() {
        val notice = PassphraseManager.StoredPassphraseConflict("mixed", listOf(asking), listOf(saving)).notice()

        assertTrue(notice, notice.startsWith("“Imported Wallet” (m/84'/0'/0') asks for its passphrase, but the passphrase is stored on this device: “New Wallet” (m/86'/0'/0') uses the same seed and passphrase without asking"))
        assertTrue(notice, notice.contains("To take the passphrase off the device, remove “New Wallet” (m/86'/0'/0'). “Imported Wallet” (m/84'/0'/0') keeps asking for it."))
        assertTrue(notice, notice.contains("move the funds to a new passphrase"))
        assertTrue(notice, notice.endsWith("This notice is shown once."))
    }

    @Test
    fun severalWalletsOnEachSideAreAllNamed() {
        val vault = wallet("Vault", "multisig/2of3", "mixed", isMultisig = true)
        val other = wallet("Savings", "m/49'/0'/0'", "mixed", hasPassphrase = true)
        val notice = PassphraseManager.StoredPassphraseConflict("mixed", listOf(asking, other), listOf(saving, vault)).notice()

        assertTrue(notice, notice.startsWith("“Imported Wallet” (m/84'/0'/0'), “Savings” (m/49'/0'/0') ask for their passphrase"))
        assertTrue(notice, notice.contains("“New Wallet” (m/86'/0'/0'), “Vault” (multisig/2of3) use the same seed and passphrase without asking"))
    }
}
