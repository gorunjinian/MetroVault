package com.gorunjinian.metrovault.bitcoin.silentpayments

import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.metrovault.data.model.SilentPaymentError
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletSigningService
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentDisplayContext
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentSender
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.silentpayments.SilentPaymentAddress
import com.gorunjinian.vaultovich.silentpayments.SilentPayments
import com.gorunjinian.vaultovich.silentpayments.SilentPayments.EligibleInputKey
import com.gorunjinian.vaultovich.silentpayments.SilentPayments.RecipientKeys
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the PsbtAnalyzer display glue (Option A) directly on a parsed Psbt — the public
 * `getPsbtDetails(base64, …)` entrypoint can't run on the JVM because it decodes via
 * android.util.Base64, which isn't available in unit tests.
 */
class SilentPaymentAnalyzerDisplayTest {
    private val standardAddress =
        "sp1qqgste7k9hx0qftg6qmwlkqtwuy6cycyavzmzj85c6qdfhjdpdjtdgqjuexzk6murw56suy3e0rd2cgqvycxttddwsvgxe2usfpxumr70xc9pkqwv"

    private val seed = MnemonicCode.toSeed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), ""
    )
    private val master = DeterministicWallet.generate(seed)
    private val accountKey = master.derivePrivateKey(KeyPath("m/84'/1'/0'"))
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val recipient = SilentPaymentAddress.decode(standardAddress)
    private val chainHash = BitcoinUtils.getChainHash(isTestnet = true)

    private fun walletInput(index: Int): Input = p2wpkhInput("m/84'/1'/0'/0/$index")

    /**
     * A P2WPKH input of this seed at [path], declared there, with its previous transaction: a silent
     * payment over two inputs needs it.
     */
    private fun p2wpkhInput(path: String): Input {
        val pub = master.derivePrivateKey(KeyPath(path)).publicKey
        val spent = TxOut(Satoshi(50_000), Script.write(Script.pay2wpkh(pub)).byteVector())
        val prevTx = Transaction(2, listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xffffffffL)), listOf(spent), 0)
        return Input.WitnessInput.PartiallySignedWitnessInput(
            spent, prevTx, null, emptyMap(),
            mapOf(pub to KeyPathWithMaster(fingerprint, KeyPath(path))),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
    }

    /** The outpoint [input] spends: output 0 of its previous transaction. */
    private fun outPointOf(input: Input) = OutPoint(checkNotNull(input.nonWitnessUtxo), 0L)

    private fun spPsbt(inputs: List<Input> = listOf(walletInput(0), walletInput(1))): Psbt {
        val spInfo = ByteVector(recipient.scanPubKey.value.toByteArray() + recipient.spendPubKey.value.toByteArray())
        val tx = Transaction(
            2,
            inputs.map { TxIn(outPointOf(it), ByteVector.empty, 0xffffffffL) },
            listOf(TxOut(Satoshi(90_000), Script.pay2tr(recipient.spendPubKey.xOnly()))),
            0
        )
        val output = Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), listOf(DataEntry(ByteVector("09"), spInfo)))
        return Psbt(Global(0, tx, emptyList(), emptyList()), inputs, listOf(output))
    }

    private fun expectedDerivedAddress(): String {
        val eligible = listOf(
            EligibleInputKey(master.derivePrivateKey(KeyPath("m/84'/1'/0'/0/0")).privateKey, false),
            EligibleInputKey(master.derivePrivateKey(KeyPath("m/84'/1'/0'/0/1")).privateKey, false)
        )
        val derived = SilentPayments.deriveOutputs(
            eligible, listOf(outPointOf(walletInput(0)), outPointOf(walletInput(1))),
            listOf(RecipientKeys(recipient.scanPubKey, recipient.spendPubKey))
        )
        val script = Script.parse(Script.write(Script.pay2tr(derived.first().outputKey)))
        return (Bitcoin.addressFromPublicKeyScript(chainHash, script) as com.gorunjinian.vaultovich.utils.Either.Right).value
    }

    @Test
    fun withContextResolvesNominalAndDerivedAddresses() {
        val context = SilentPaymentDisplayContext(master, accountKey, ScriptType.P2WPKH)
        val result = PsbtAnalyzer.resolveSilentPaymentsForDisplay(spPsbt(), isTestnet = true, chainHash, context)

        // Nominal sp1q… (re-encoded for testnet → tsp1q…) is surfaced per output index.
        assertEquals(recipient.encode(isTestnet = true), result.nominalByIndex[0])

        // One resolution, mapping the nominal address to the derived taproot address.
        assertEquals(1, result.resolutions.size)
        val resolution = result.resolutions.first()
        assertEquals(0, resolution.outputIndex)
        assertEquals(recipient.encode(isTestnet = true), resolution.recipient.address)
        assertEquals(expectedDerivedAddress(), resolution.derivedOutputAddress)

        // The effective tx output script was rewritten to the derived P2TR.
        val derivedAddress = com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
            .extractAddressFromOutput(result.effectiveTx.txOut[0], chainHash)
        assertEquals(expectedDerivedAddress(), derivedAddress)
    }

    @Test
    fun withoutContextShowsNoSilentPaymentAddress() {
        // A multisig wallet derives nothing, so an sp1q… label would vouch for the PSBT's own script
        val result = PsbtAnalyzer.resolveSilentPaymentsForDisplay(spPsbt(), isTestnet = true, chainHash, context = null)
        assertTrue(result.nominalByIndex.isEmpty())
        assertTrue(result.resolutions.isEmpty())
        // Without keys we cannot derive the real output; the placeholder script is left in place.
        assertEquals(spPsbt().global.tx.txOut[0].publicKeyScript, result.effectiveTx.txOut[0].publicKeyScript)
    }

    @Test
    fun theReviewDerivesOutputsOnlyFromKeysTheSignerUses() {
        // The context Wallet builds carries the scope Sign PSBT signs within
        val scope = WalletSigningService.singleSigScope("m/84'/1'/0'", messageSigning = false)
        val context = SilentPaymentDisplayContext(master, accountKey, ScriptType.P2WPKH, scope = scope)

        // The wallet's own inputs still resolve
        val own = PsbtAnalyzer.resolveSilentPaymentsForDisplay(spPsbt(), isTestnet = true, chainHash, context)
        assertEquals(expectedDerivedAddress(), own.resolutions.single().derivedOutputAddress)

        // An input of account 1 is not summed: the nominal address only, as signing will refuse it
        val mixed = spPsbt(listOf(walletInput(0), p2wpkhInput("m/84'/1'/1'/0/0")))
        // The refusal is the scope's, not a missing previous transaction's
        val signer = SilentPaymentSender.resolve(mixed, master, accountKey, ScriptType.P2WPKH, isTestnet = true, scope = scope)
        assertTrue("expected InputsOutsideWallet, got $signer", (signer as? Either.Left)?.value is SilentPaymentError.InputsOutsideWallet)
        val result = PsbtAnalyzer.resolveSilentPaymentsForDisplay(mixed, isTestnet = true, chainHash, context)
        assertEquals(recipient.encode(isTestnet = true), result.nominalByIndex[0])
        assertTrue(result.resolutions.isEmpty())
        assertEquals(mixed.global.tx.txOut[0].publicKeyScript, result.effectiveTx.txOut[0].publicKeyScript)
    }
}
