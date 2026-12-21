package com.gorunjinian.metrovault.feature.transaction

import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.KeysElsewhere
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch.OpenWallet
import com.gorunjinian.metrovault.feature.transaction.SigningSubject.MESSAGE
import com.gorunjinian.metrovault.feature.transaction.SigningSubject.TRANSACTION
import com.gorunjinian.metrovault.feature.wallet.details.Derivation
import com.gorunjinian.metrovault.feature.wallet.details.derivationSwitchText
import com.gorunjinian.metrovault.feature.wallet.details.derivationSwitchTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the screen says about a PSBT for the network the wallet isn't on, and before it switches. */
class NetworkMismatchMessagesTest {

    private fun mismatch(
        isTestnet: Boolean = true,
        wallet: OpenWallet = OpenWallet.SINGLE_KEY,
        elsewhere: KeysElsewhere? = null,
        otherWallet: String? = null,
    ) = PsbtNetworkMismatch(isTestnet, wallet, AddressFormat.NATIVE_SEGWIT.takeIf { wallet != OpenWallet.MULTISIG }, elsewhere, otherWallet)

    @Test
    fun itNamesBothNetworksTheRightWayRound() {
        assertEquals("This transaction is for testnet", mismatch().title(TRANSACTION))
        assertEquals(
            "This wallet is set to mainnet. Switch it to testnet to review and sign this transaction.",
            mismatch().explanation(TRANSACTION)
        )
        assertEquals("Switch to Testnet", mismatch().switchLabel())

        val mainnet = mismatch(isTestnet = false)
        assertEquals("This message request is for mainnet", mainnet.title(MESSAGE))
        assertEquals(
            "This wallet is set to testnet. Switch it to mainnet to review and sign this message.",
            mainnet.explanation(MESSAGE)
        )
        assertEquals("Switch to Mainnet", mainnet.switchLabel())
    }

    @Test
    fun itSaysWhatElseHasToChangeAndWhere() {
        fun elsewhere(format: AddressFormat?, account: Int?) =
            mismatch(elsewhere = KeysElsewhere.OtherAccount(format, account)).explanation(TRANSACTION)

        val both = elsewhere(AddressFormat.TAPROOT, 2)
        assertTrue(both, both.contains("spends from Taproot addresses of account 2,"))
        assertTrue(both, both.contains("change that in Address Type & Network and Different Accounts,"))
        val format = elsewhere(AddressFormat.TAPROOT, null)
        assertTrue(format, format.contains("spends from Taproot addresses,") && format.contains("in Address Type & Network,"))
        val account = elsewhere(null, 2)
        assertTrue(account, account.contains("spends from account 2,") && account.contains("in Different Accounts,"))
    }

    @Test
    fun onlyASwitchThatWouldHelpIsOffered() {
        assertTrue(mismatch().canSwitch)
        assertTrue(mismatch(elsewhere = KeysElsewhere.OtherAccount(AddressFormat.TAPROOT, null)).canSwitch)
        for (stuck in listOf(
            mismatch(elsewhere = KeysElsewhere.OtherKey),
            mismatch(wallet = OpenWallet.MULTISIG),
            mismatch(wallet = OpenWallet.STATELESS),
        )) {
            assertFalse(stuck.canSwitch)
            assertFalse(stuck.explanation(TRANSACTION), stuck.explanation(TRANSACTION).contains("Switch"))
        }
    }

    @Test
    fun aStatelessWalletIsToldWhichWayToTurnTestnet() {
        assertTrue(mismatch(wallet = OpenWallet.STATELESS).explanation(TRANSACTION).endsWith("with Testnet turned on."))
        assertTrue(mismatch(false, OpenWallet.STATELESS).explanation(TRANSACTION).endsWith("with Testnet turned off."))
    }

    @Test
    fun aSavedWalletThatCanSignIsNamedOnce() {
        assertNull(mismatch().otherWalletNote())
        val named = mismatch(wallet = OpenWallet.MULTISIG, otherWallet = "Savings")
        assertEquals("Your wallet \"Savings\" is already on testnet and can sign this.", named.otherWalletNote())
        assertFalse(named.explanation(TRANSACTION).contains("import"))
        assertTrue(mismatch(wallet = OpenWallet.MULTISIG).explanation(TRANSACTION).contains("import that wallet first"))
    }

    @Test
    fun realBitcoinIsMentionedOnlyForAMainnetTransaction() {
        fun warns(isTestnet: Boolean, subject: SigningSubject) = "real bitcoin" in mismatch(isTestnet).switchNote(subject)
        assertTrue(warns(isTestnet = false, TRANSACTION))
        assertFalse(warns(isTestnet = true, TRANSACTION))
        assertFalse(warns(isTestnet = false, MESSAGE))
        assertTrue(mismatch().switchNote(TRANSACTION).startsWith("The wallet stays on testnet until you switch it back"))
    }

    @Test
    fun theConfirmationSaysWhatChanges() {
        val segwit = Derivation(AddressFormat.NATIVE_SEGWIT, testnet = false)
        assertEquals("Switch to Testnet?", derivationSwitchTitle(segwit, segwit.copy(testnet = true)))
        assertEquals("Switch to Mainnet?", derivationSwitchTitle(segwit.copy(testnet = true), segwit))
        assertEquals("Switch to Taproot?", derivationSwitchTitle(segwit, segwit.copy(format = AddressFormat.TAPROOT)))
        assertEquals(
            "This wallet's addresses will change from Native SegWit (bc1q…) to Native SegWit (tb1q…). " +
                "The same seed is used — switching back restores the previous addresses.",
            derivationSwitchText(segwit, segwit.copy(testnet = true))
        )
        val silent = Derivation(AddressFormat.SILENT_PAYMENTS, testnet = false)
        assertTrue(derivationSwitchText(silent, silent.copy(testnet = true)).contains("Export the scan key"))
    }
}
