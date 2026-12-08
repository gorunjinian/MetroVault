package com.gorunjinian.metrovault.feature.wallet.create

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Where a new wallet's BIP-39 passphrase goes when "Don't save passphrase on device" is left
 * alone. Both wizards keep it off the device: saving it stores the seed of mnemonic + passphrase,
 * which is what the passphrase is there to keep out of storage.
 */
class PassphraseDefaultTest {

    @Test
    fun createKeepsThePassphraseOffTheDeviceByDefault() {
        assertFalse(CreateWalletViewModel(Application()).uiState.value.savePassphraseLocally)
    }

    @Test
    fun importKeepsThePassphraseOffTheDeviceByDefault() {
        assertFalse(ImportWalletViewModel(Application()).uiState.value.savePassphraseLocally)
    }
}
