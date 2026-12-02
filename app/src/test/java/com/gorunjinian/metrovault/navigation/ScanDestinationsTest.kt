package com.gorunjinian.metrovault.navigation

import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.data.model.WalletKind
import com.gorunjinian.metrovault.data.model.WalletProfile
import com.gorunjinian.metrovault.domain.service.bitcoin.SignMessageRequest
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.KeyDetailsReason
import com.gorunjinian.metrovault.domain.service.scan.KeyMatch
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScanNetwork
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.domain.service.scan.SeedFormat
import com.gorunjinian.metrovault.domain.service.scan.SignatureEncoding
import com.gorunjinian.metrovault.domain.service.scan.WalletTarget
import com.gorunjinian.metrovault.feature.scan.HomeScanStep
import com.gorunjinian.metrovault.feature.scan.homeStep
import com.gorunjinian.metrovault.feature.scan.unopenedMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Where a scan opens, inside a wallet or on Home with none, and what the scan screen says when
 * nothing does. Wallet features go through [routeFor], so a scan reaches only screens the wallet
 * offers.
 */
class ScanDestinationsTest {

    private val singleSig = WalletProfile(WalletKind.SINGLE_SIG, isStateless = false)
    private val silentPayment = WalletProfile(WalletKind.SILENT_PAYMENT, isStateless = false)
    private val multisig = WalletProfile(WalletKind.MULTISIG, isStateless = false)
    private val statelessSingleSig = WalletProfile(WalletKind.SINGLE_SIG, isStateless = true)
    private val profiles = listOf(singleSig, silentPayment, multisig, statelessSingleSig)

    private val here = WalletTarget.ActiveWallet

    private val signPsbt = ScanAction.SignPsbt(
        ScannedPayload.Psbt("cHNidP8=", OutputFormat.UR_MODERN, setOf("73c5da0a")), here, KeyMatch.MATCHED
    )
    private val signMessagePsbt = ScanAction.SignMessagePsbt(
        ScannedPayload.MessagePsbt("cHNidP8=", OutputFormat.UR_LEGACY, setOf("73c5da0a")), here, KeyMatch.MATCHED
    )
    private val signTextRequest = ScanAction.SignTextRequest(
        ScannedPayload.SignRequest(SignMessageRequest.parse("signmessage m/84h/0h/0h/0/5 ascii:hi")!!), here
    )
    private val verifySignedMessage = ScanAction.VerifySignedMessage(ScannedPayload.SignedMessage("m", "a", "s"))
    private val verifySignature =
        ScanAction.VerifySignature(ScannedPayload.Signature("sig", SignatureEncoding.BIP322_SIMPLE))
    private val checkAddress = ScanAction.CheckAddress(ScannedPayload.Address("bc1qexample", ScanNetwork.MAINNET), here)
    private val importMultisig =
        ScanAction.ImportMultisig(ScannedPayload.MultisigSetup("wsh(...)", MultisigSetupFormat.DESCRIPTOR))
    private val checkKeys = ScanAction.CheckExtendedKeys(ScannedPayload.ExtendedKeys(emptyList()), here, KeyMatch.NO_KEY_INFO)
    private val showTransaction = ScanAction.ShowTransaction(ScannedPayload.RawTransaction("00", "txid"))
    private val showKeyDetails =
        ScanAction.ShowKeyDetails(ScannedPayload.ExtendedKeys(emptyList()), KeyDetailsReason.NO_WALLET_HAS_FINGERPRINT)
    private val showText = ScanAction.ShowText(ScannedPayload.Text("hello"))
    private val silentPaymentAddress = ScannedPayload.SilentPaymentAddress("sp1example", ScanNetwork.MAINNET, "02aa", "03bb")

    private val noScreenYet = listOf(
        ScanAction.SilentPaymentAddressOwnership(silentPaymentAddress, activeWalletOwns = true, ownerWalletIds = emptyList()),
        ScanAction.ImportSeed(ScannedPayload.Seed(List(12) { "word$it" }, SeedFormat.WORDS), emptyList()),
        ScanAction.Unsupported(ScannedPayload.Text("hello"), "Not here."),
        ScanAction.Rejected(ScannedPayload.Invalid(InvalidKind.PSBT, "Damaged."))
    )

    @Test
    fun `a single-sig wallet opens every screen that takes a scan`() {
        assertEquals(Screen.ScanPSBT.route, signPsbt.screenIn(singleSig))
        for (action in listOf(signMessagePsbt, signTextRequest, verifySignedMessage, verifySignature)) {
            assertEquals("$action", Screen.SignMessage.createRoute(), action.screenIn(singleSig))
        }
        assertEquals(Screen.CheckAddress.route, checkAddress.screenIn(singleSig))
        assertEquals(Screen.ImportMultisig.route, importMultisig.screenIn(singleSig))
        assertEquals(Screen.ScanPSBT.route, signPsbt.screenIn(statelessSingleSig))
    }

    @Test
    fun `a scan reaches only screens the wallet offers`() {
        // Multisig wallets have no Sign/Verify Message
        assertNull(verifySignedMessage.screenIn(multisig))
        assertNull(verifySignature.screenIn(multisig))
        assertEquals(Screen.ScanPSBT.route, signPsbt.screenIn(multisig))
        assertEquals(Screen.CheckAddress.route, checkAddress.screenIn(multisig))
        // Silent payment wallets have no address list to check
        assertNull(checkAddress.screenIn(silentPayment))
        assertEquals(Screen.SignMessage.createRoute(), signMessagePsbt.screenIn(silentPayment))
    }

    @Test
    fun `importing a multisig setup doesn't depend on the open wallet`() {
        for (profile in profiles) assertEquals("$profile", Screen.ImportMultisig.route, importMultisig.screenIn(profile))
    }

    @Test
    fun `only a single-sig wallet checks a key, since the check derives from its seed`() {
        assertEquals(Screen.KeyCheck.createRoute(), checkKeys.screenIn(singleSig))
        assertEquals(Screen.KeyCheck.createRoute(), checkKeys.screenIn(statelessSingleSig))
        assertNull(checkKeys.screenIn(multisig))
        assertNull(checkKeys.screenIn(silentPayment))
    }

    @Test
    fun `key details and text need no wallet, so they open in any`() {
        for (profile in profiles) {
            assertEquals("$profile", Screen.KeyCheck.createRoute(showKeyDetails.reason), showKeyDetails.screenIn(profile))
            assertEquals("$profile", Screen.ScannedText.route, showText.screenIn(profile))
        }
    }

    @Test
    fun `key check routes carry why the keys go unchecked, and read it back`() {
        assertEquals("key_check", Screen.KeyCheck.createRoute())
        assertEquals(
            "key_check?details=no_wallet_has_fingerprint",
            Screen.KeyCheck.createRoute(KeyDetailsReason.NO_WALLET_HAS_FINGERPRINT)
        )
        for (reason in KeyDetailsReason.entries) {
            val argument = Screen.KeyCheck.createRoute(reason).substringAfter("details=")
            assertEquals(reason, Screen.KeyCheck.detailsOf(argument))
        }
        assertNull(Screen.KeyCheck.detailsOf(null))
        assertNull(Screen.KeyCheck.detailsOf("true"))
    }

    @Test
    fun `a transaction opens in any wallet, on that wallet's network`() {
        for (profile in profiles) {
            assertEquals("$profile", Screen.ViewTransaction.createRoute(), showTransaction.screenIn(profile))
        }
    }

    @Test
    fun `transaction routes carry the network only when one was picked`() {
        assertEquals("view_transaction", Screen.ViewTransaction.createRoute())
        assertEquals("view_transaction?network=testnet", Screen.ViewTransaction.createRoute(testnet = true))
        assertEquals("view_transaction?network=mainnet", Screen.ViewTransaction.createRoute(testnet = false))
        assertEquals(true, Screen.ViewTransaction.testnetOf("testnet"))
        assertEquals(false, Screen.ViewTransaction.testnetOf("mainnet"))
        assertNull(Screen.ViewTransaction.testnetOf(null))
    }

    @Test
    fun `actions without a screen yet open nothing`() {
        for (profile in profiles) {
            for (action in noScreenYet) assertNull("$action on $profile", action.screenIn(profile))
        }
    }

    // ==================== From Home ====================

    @Test
    fun `verifying, importing a multisig, key details and text open with no wallet`() {
        assertEquals(Screen.SignMessage.createRoute(verifyOnly = true), verifySignedMessage.screenWithoutWallet())
        assertEquals(Screen.SignMessage.createRoute(verifyOnly = true), verifySignature.screenWithoutWallet())
        assertEquals(Screen.ImportMultisig.route, importMultisig.screenWithoutWallet())
        assertEquals(Screen.KeyCheck.createRoute(showKeyDetails.reason), showKeyDetails.screenWithoutWallet())
        assertEquals(Screen.ScannedText.route, showText.screenWithoutWallet())
        // A key check needs a wallet; a transaction asks for its network first
        val needSomethingFirst = listOf(signPsbt, signMessagePsbt, signTextRequest, checkAddress, checkKeys, showTransaction)
        for (action in needSomethingFirst + noScreenYet) {
            assertNull("$action", action.screenWithoutWallet())
        }
    }

    @Test
    fun `the scan screen opens at once exactly what has a screen without a wallet`() {
        val home = WalletTarget.Resolved("w1")
        val actions = listOf(
            signPsbt.copy(target = home),
            signMessagePsbt.copy(target = home),
            signTextRequest.copy(target = home),
            checkAddress.copy(target = home),
            checkKeys.copy(target = home),
            verifySignedMessage,
            verifySignature,
            importMultisig,
            showTransaction,
            showKeyDetails,
            showText
        ) + noScreenYet
        for (action in actions) {
            assertEquals("$action", action.screenWithoutWallet() != null, action.homeStep() == HomeScanStep.OpenNow)
        }
    }

    @Test
    fun `sign message routes carry only the arguments given`() {
        assertEquals("sign_message", Screen.SignMessage.createRoute())
        assertEquals("sign_message?verifyOnly=true", Screen.SignMessage.createRoute(verifyOnly = true))
        assertEquals("sign_message?address=bc1qx", Screen.SignMessage.createRoute(address = "bc1qx"))
        assertEquals(
            "sign_message?address=bc1qx&verifyOnly=true",
            Screen.SignMessage.createRoute(address = "bc1qx", verifyOnly = true)
        )
    }

    @Test
    fun `an unopened scan says why, or what it holds`() {
        for (inWallet in listOf(true, false)) {
            val text = ScannedPayload.Text("x")
            assertEquals("Not here.", ScanAction.Unsupported(text, "Not here.").unopenedMessage(text, inWallet))
            val damaged = ScannedPayload.Invalid(InvalidKind.PSBT, "Damaged.")
            assertEquals("Damaged.", ScanAction.Rejected(damaged).unopenedMessage(damaged, inWallet))
            assertEquals(
                "This QR code holds a silent payment address, which the scanner can't open here yet.",
                noScreenYet.first().unopenedMessage(silentPaymentAddress, inWallet)
            )
        }
    }

    @Test
    fun `a seed scanned in a wallet is sent to Home, not promised for later`() {
        val seed = ScannedPayload.Seed(List(12) { "word$it" }, SeedFormat.WORDS)
        assertEquals(
            "This QR code holds a wallet seed. Scan it from Home to import it or open it stateless.",
            ScanAction.ImportSeed(seed, emptyList()).unopenedMessage(seed, inWallet = true)
        )
    }
}
