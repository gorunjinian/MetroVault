package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.data.model.WalletMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether a new wallet may share a key with the wallets already on it. Wallets with the same
 * mnemonic and passphrase share one key, and the key stores one seed for all of them: the full
 * seed (mnemonic + passphrase) when they save the passphrase, the base seed when they ask for it.
 * A new wallet with the other setting is refused, naming those wallets. Otherwise saving the
 * passphrase for it would store the passphrase of wallets that ask for it, or a wallet created to
 * ask for its passphrase would find it already stored.
 */
class PassphraseModeConflictTest {

    private fun wallet(
        name: String,
        keyId: String = "k",
        hasPassphrase: Boolean = false,
        isMultisig: Boolean = false
    ) = WalletMetadata(
        id = "wallet-$name",
        name = name,
        derivationPath = if (isMultisig) "multisig/2of3" else "m/84'/0'/0'",
        masterFingerprint = "a1b2c3d4",
        hasPassphrase = hasPassphrase,
        createdAt = 0L,
        isMultisig = isMultisig,
        keyIds = listOf(keyId)
    )

    private fun conflicts(
        wallets: List<WalletMetadata>,
        keyHoldsFullSeed: Boolean,
        savesPassphrase: Boolean
    ): List<String> =
        PassphraseManager.passphraseModeConflicts("k", wallets, keyHoldsFullSeed, savesPassphrase).map { it.name }

    // ==================== Refused ====================

    @Test
    fun savingThePassphraseIsRefusedOnAKeyAWalletAsksItFor() {
        val wallets = listOf(wallet("Session only", hasPassphrase = true))

        assertEquals(listOf("Session only"), conflicts(wallets, keyHoldsFullSeed = false, savesPassphrase = true))
    }

    @Test
    fun savingThePassphraseIsRefusedOnAKeyAMultisigAsksItForWhenSigning() {
        val wallets = listOf(wallet("Vault", isMultisig = true))

        assertEquals(listOf("Vault"), conflicts(wallets, keyHoldsFullSeed = false, savesPassphrase = true))
    }

    @Test
    fun askingForThePassphraseIsRefusedOnAKeyWhoseFullSeedAWalletSaves() {
        val wallets = listOf(wallet("Saved", hasPassphrase = false), wallet("Session only", hasPassphrase = true))

        assertEquals(listOf("Saved"), conflicts(wallets, keyHoldsFullSeed = true, savesPassphrase = false))
    }

    @Test
    fun askingForThePassphraseIsRefusedOnAKeyAMultisigSignsFromWithoutAsking() {
        val wallets = listOf(wallet("Vault", isMultisig = true))

        assertEquals(listOf("Vault"), conflicts(wallets, keyHoldsFullSeed = true, savesPassphrase = false))
    }

    @Test
    fun savingThePassphraseIsRefusedOnAFullSeedKeyAWalletAsksFor() {
        // The key holds the full seed that no wallet reads (a drop cut short): another wallet that
        // saves the passphrase would keep it stored for good
        val wallets = listOf(wallet("Session only", hasPassphrase = true), wallet("Vault", isMultisig = true))

        assertEquals(listOf("Session only"), conflicts(wallets, keyHoldsFullSeed = true, savesPassphrase = true))
    }

    // ==================== Allowed ====================

    @Test
    fun walletsWithTheSameSettingShareTheKey() {
        val asking = listOf(wallet("A", hasPassphrase = true), wallet("Vault", isMultisig = true))
        val saving = listOf(wallet("B", hasPassphrase = false), wallet("Vault", isMultisig = true))

        assertEquals(emptyList<String>(), conflicts(asking, keyHoldsFullSeed = false, savesPassphrase = false))
        assertEquals(emptyList<String>(), conflicts(saving, keyHoldsFullSeed = true, savesPassphrase = true))
    }

    @Test
    fun aKeyLeftOnTheBaseSeedForWalletsThatSaveThePassphraseTakesTheFullSeed() {
        val wallets = listOf(wallet("Saved", hasPassphrase = false))

        assertEquals(emptyList<String>(), conflicts(wallets, keyHoldsFullSeed = false, savesPassphrase = true))
    }

    @Test
    fun aFullSeedNoWalletReadsIsNoConflict() {
        val wallets = listOf(wallet("Session only", hasPassphrase = true))

        assertEquals(emptyList<String>(), conflicts(wallets, keyHoldsFullSeed = true, savesPassphrase = false))
    }

    @Test
    fun walletsOnOtherKeysAreIgnored() {
        val wallets = listOf(
            wallet("Other session only", keyId = "other", hasPassphrase = true),
            wallet("Other vault", keyId = "other", isMultisig = true)
        )

        assertEquals(emptyList<String>(), conflicts(wallets, keyHoldsFullSeed = false, savesPassphrase = true))
    }

    // ==================== Message ====================

    @Test
    fun theMessageNamesTheWalletsAndTheSwitchToChange() {
        val saving = WalletCreationManager.passphraseModeConflictMessage(
            listOf(wallet("Savings", hasPassphrase = true)), savesPassphrase = true
        )
        assertTrue(saving, saving.contains("“Savings” (m/84'/0'/0')"))
        assertTrue(saving, saving.contains("Turn on “Don't save passphrase on device”"))

        val asking = WalletCreationManager.passphraseModeConflictMessage(
            listOf(wallet("Spending"), wallet("Vault", isMultisig = true)), savesPassphrase = false
        )
        assertTrue(asking, asking.contains("“Spending” (m/84'/0'/0'), “Vault” (multisig/2of3)"))
        assertTrue(asking, asking.contains("Turn off “Don't save passphrase on device”"))
    }
}
