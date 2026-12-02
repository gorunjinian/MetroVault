package com.gorunjinian.metrovault.feature.scan

import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.domain.service.bitcoin.SignMessageRequest
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.metrovault.domain.service.scan.ChooseReason
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.KeyDetailsReason
import com.gorunjinian.metrovault.domain.service.scan.KeyMatch
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScanContext
import com.gorunjinian.metrovault.domain.service.scan.ScanNetwork
import com.gorunjinian.metrovault.domain.service.scan.ScanRouter
import com.gorunjinian.metrovault.domain.service.scan.ScannedExtendedKey
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.domain.service.scan.SeedFormat
import com.gorunjinian.metrovault.domain.service.scan.SignatureEncoding
import com.gorunjinian.metrovault.domain.service.scan.WalletTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a scan read on Home needs before a screen takes it, and what the choices say. */
class HomeScanStepTest {

    private val psbt = ScannedPayload.Psbt("cHNidP8=", OutputFormat.UR_MODERN, setOf("73c5da0a"))
    private val address = ScannedPayload.Address("bc1qexample", ScanNetwork.MAINNET)
    private val request = ScannedPayload.SignRequest(SignMessageRequest.parse("signmessage m/84h/0h/0h/0/5 ascii:hi")!!)
    private val seed = ScannedPayload.Seed(List(12) { "word$it" }, SeedFormat.WORDS)
    private val key = ScannedExtendedKey("xpub6example", "73c5da0a", "84'/0'/0'", ScanNetwork.MAINNET)

    private val resolved = WalletTarget.Resolved("w1")
    private val several = WalletTarget.Choose(listOf("w1", "w2"), ChooseReason.SEVERAL_MATCH)

    @Test
    fun `a wallet the scan names opens directly`() {
        assertEquals(HomeScanStep.OpenWallet("w1"), ScanAction.SignPsbt(psbt, resolved, KeyMatch.MATCHED).homeStep())
        val messagePsbt = ScannedPayload.MessagePsbt("cHNidP8=", OutputFormat.UR_LEGACY, setOf("73c5da0a"))
        assertEquals(HomeScanStep.OpenWallet("w1"), ScanAction.SignMessagePsbt(messagePsbt, resolved, KeyMatch.MATCHED).homeStep())
    }

    @Test
    fun `the user picks when the router can't`() {
        assertEquals(
            HomeScanStep.PickWallet(listOf("w1", "w2"), ChooseReason.SEVERAL_MATCH),
            ScanAction.SignPsbt(psbt, several, KeyMatch.MATCHED).homeStep()
        )
        val any = WalletTarget.Choose(listOf("w1"), ChooseReason.NOT_DETERMINABLE)
        assertEquals(HomeScanStep.PickWallet(listOf("w1"), ChooseReason.NOT_DETERMINABLE), ScanAction.CheckAddress(address, any).homeStep())
        assertEquals(HomeScanStep.PickWallet(listOf("w1"), ChooseReason.NOT_DETERMINABLE), ScanAction.SignTextRequest(request, any).homeStep())
    }

    @Test
    fun `verifying and importing a multisig need no wallet`() {
        assertEquals(HomeScanStep.OpenNow, ScanAction.VerifySignedMessage(ScannedPayload.SignedMessage("m", "a", "s")).homeStep())
        assertEquals(
            HomeScanStep.OpenNow,
            ScanAction.VerifySignature(ScannedPayload.Signature("sig", SignatureEncoding.BIP322_SIMPLE)).homeStep()
        )
        assertEquals(
            HomeScanStep.OpenNow,
            ScanAction.ImportMultisig(ScannedPayload.MultisigSetup("wsh(...)", MultisigSetupFormat.DESCRIPTOR)).homeStep()
        )
    }

    @Test
    fun `a seed asks how to import it, naming the wallets already made from it`() {
        assertEquals(HomeScanStep.ChooseSeedImport(listOf("w2")), ScanAction.ImportSeed(seed, listOf("w2")).homeStep())
        assertEquals(HomeScanStep.ChooseSeedImport(emptyList()), ScanAction.ImportSeed(seed, emptyList()).homeStep())
    }

    @Test
    fun `a key check opens the wallet its origin names, or the one picked`() {
        val keys = ScannedPayload.ExtendedKeys(listOf(key))
        assertEquals(HomeScanStep.OpenWallet("w1"), ScanAction.CheckExtendedKeys(keys, resolved, KeyMatch.MATCHED).homeStep())
        val none = WalletTarget.Choose(listOf("w1", "w2"), ChooseReason.NO_MATCH)
        assertEquals(
            HomeScanStep.PickWallet(listOf("w1", "w2"), ChooseReason.NO_MATCH),
            ScanAction.CheckExtendedKeys(keys, none, KeyMatch.NOT_MATCHED).homeStep()
        )
    }

    @Test
    fun `key details and text open at once`() {
        assertEquals(HomeScanStep.OpenNow, ScanAction.ShowKeyDetails(ScannedPayload.ExtendedKeys(listOf(key)), KeyDetailsReason.NO_WALLET_HAS_FINGERPRINT).homeStep())
        assertEquals(HomeScanStep.OpenNow, ScanAction.ShowText(ScannedPayload.Text("hello")).homeStep())
    }

    @Test
    fun `with no wallet yet, no scan asks for one, and each says what it holds`() {
        val router = ScanRouter { null }
        val empty = ScanContext(emptyList())
        val expected: List<Pair<ScannedPayload, HomeScanStep?>> = listOf(
            // Read without a wallet
            ScannedPayload.ExtendedKeys(listOf(key)) to HomeScanStep.OpenNow,
            ScannedPayload.Text("hello") to HomeScanStep.OpenNow,
            ScannedPayload.SignedMessage("m", "a", "s") to HomeScanStep.OpenNow,
            ScannedPayload.Signature("sig", SignatureEncoding.BIP322_SIMPLE) to HomeScanStep.OpenNow,
            ScannedPayload.MultisigSetup("wsh(...)", MultisigSetupFormat.DESCRIPTOR) to HomeScanStep.OpenNow,
            ScannedPayload.RawTransaction("00", "txid") to HomeScanStep.ChooseNetwork,
            seed to HomeScanStep.ChooseSeedImport(emptyList()),
            // Need a wallet: explained under the camera
            psbt to null,
            ScannedPayload.MessagePsbt("cHNidP8=", OutputFormat.UR_LEGACY, setOf("73c5da0a")) to null,
            request to null,
            address to null,
            ScannedPayload.SilentPaymentAddress("sp1example", ScanNetwork.MAINNET, "02aa", "03bb") to null,
            ScannedPayload.Invalid(InvalidKind.PSBT, "Damaged.") to null
        )
        for ((payload, step) in expected) {
            val action = router.route(payload, empty)
            assertEquals("$payload", step, action.homeStep())
            if (step == null) {
                val message = action.unopenedMessage(payload, inWallet = false)
                assertTrue("$payload: $message", message.isNotBlank() && "None of your" !in message)
            }
        }
    }

    @Test
    fun `a raw transaction asks which network it's on`() {
        assertEquals(
            HomeScanStep.ChooseNetwork,
            ScanAction.ShowTransaction(ScannedPayload.RawTransaction("00", "txid")).homeStep()
        )
    }

    @Test
    fun `actions with no view yet, refusals and the open wallet target open nothing`() {
        val nothing = listOf(
            ScanAction.SilentPaymentAddressOwnership(
                ScannedPayload.SilentPaymentAddress("sp1example", ScanNetwork.MAINNET, "02aa", "03bb"),
                activeWalletOwns = null,
                ownerWalletIds = listOf("w1")
            ),
            ScanAction.Unsupported(ScannedPayload.Text("hello"), "Not here."),
            ScanAction.Rejected(ScannedPayload.Invalid(InvalidKind.PSBT, "Damaged.")),
            // Never produced on Home
            ScanAction.SignPsbt(psbt, WalletTarget.ActiveWallet, KeyMatch.MATCHED)
        )
        for (action in nothing) assertNull("$action", action.homeStep())
    }

    @Test
    fun `the picker says why the user is choosing`() {
        val sign = ScanAction.SignPsbt(psbt, several, KeyMatch.MATCHED)
        assertEquals(
            "Several of your wallets hold a key in this transaction. Which one should sign it?",
            pickerMessage(sign, ChooseReason.SEVERAL_MATCH)
        )
        assertEquals(
            "None of your wallets' keys appear in this transaction. You can still pick one to try.",
            pickerMessage(sign, ChooseReason.NO_MATCH)
        )
        val check = ScanAction.CheckAddress(address, several)
        assertEquals(
            "This address doesn't say which wallet it's for. Which one should check it?",
            pickerMessage(check, ChooseReason.NOT_DETERMINABLE)
        )
        val signRequest = ScanAction.SignTextRequest(request, several)
        assertEquals(
            "This message-signing request doesn't say which wallet it's for. Which one should sign it?",
            pickerMessage(signRequest, ChooseReason.NOT_DETERMINABLE)
        )
    }

    @Test
    fun `the picker for a key speaks of its fingerprint, and of several keys in the plural`() {
        val one = ScanAction.CheckExtendedKeys(ScannedPayload.ExtendedKeys(listOf(key)), several, KeyMatch.MATCHED)
        assertEquals(
            "Several of your wallets have the fingerprint this key names. Which one should check it?",
            pickerMessage(one, ChooseReason.SEVERAL_MATCH)
        )
        assertEquals(
            "None of your wallets have the fingerprint this key names. You can still pick one to check it.",
            pickerMessage(one, ChooseReason.NO_MATCH)
        )
        assertEquals(
            "This key doesn't say which wallet it's for. Which one should check it?",
            pickerMessage(one, ChooseReason.NOT_DETERMINABLE)
        )
        val two = one.copy(keys = ScannedPayload.ExtendedKeys(listOf(key, key)))
        assertEquals(
            "None of your wallets have the fingerprint these keys name. You can still pick one to check them.",
            pickerMessage(two, ChooseReason.NO_MATCH)
        )
        assertEquals(
            "These keys don't say which wallet they're for. Which one should check them?",
            pickerMessage(two, ChooseReason.NOT_DETERMINABLE)
        )
    }

    @Test
    fun `a duplicate seed names every wallet it already is`() {
        assertEquals("This seed is already saved as \"Savings\".", seedDuplicateMessage(listOf("Savings")))
        assertEquals(
            "This seed is already saved as \"Savings\" and \"Spending\".",
            seedDuplicateMessage(listOf("Savings", "Spending"))
        )
        assertEquals(
            "This seed is already saved as \"A\", \"B\" and \"C\".",
            seedDuplicateMessage(listOf("A", "B", "C"))
        )
    }
}
