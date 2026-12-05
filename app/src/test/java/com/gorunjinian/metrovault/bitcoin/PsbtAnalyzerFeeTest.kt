package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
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
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fee the review screen shows, and whether it can be shown as fact.
 *
 * A segwit v0 or legacy signature commits to its own input's amount at most, so in a transaction
 * with several inputs the fee worked out from the declared amounts holds only if every input
 * proves its amount with its previous transaction. Otherwise the review shows the declared fee
 * marked unverified, because it is still the number that exposes an absurd fee before "Sign Anyway".
 */
class PsbtAnalyzerFeeTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private fun key(path: String) = master.derivePrivateKey(KeyPath(path)).publicKey

    private class Coin(val prevTx: Transaction) {
        val txOut: TxOut get() = prevTx.txOut[0]
        val outPoint: OutPoint get() = OutPoint(prevTx, 0L)
    }

    private fun coin(script: List<ScriptElt>, amount: Long) = Coin(
        Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
            listOf(TxOut(Satoshi(amount), script)),
            0
        )
    )

    private fun p2wpkhCoin(index: Int, amount: Long) = coin(Script.pay2wpkh(key("m/84'/0'/0'/0/$index")), amount)

    private fun p2wpkhInput(coin: Coin, index: Int, withPrevTx: Boolean) = Input.WitnessInput.PartiallySignedWitnessInput(
        coin.txOut, if (withPrevTx) coin.prevTx else null, null, emptyMap(),
        mapOf(key("m/84'/0'/0'/0/$index") to KeyPathWithMaster(fingerprint, KeyPath("m/84'/0'/0'/0/$index"))),
        null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
    )

    private fun details(coins: List<Coin>, inputs: List<Input>, outputAmounts: List<Long>): PsbtDetails {
        val tx = Transaction(
            2,
            coins.map { TxIn(it.outPoint, ByteVector.empty, 0xfffffffdL) },
            outputAmounts.map { TxOut(Satoshi(it), Script.pay2wpkh(key("m/84'/0'/0'/1/0"))) },
            0
        )
        val outputs = tx.txOut.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        val psbt = Psbt(Global(0, tx, emptyList(), emptyList()), inputs, outputs)
        val details = PsbtAnalyzer.getPsbtDetails(psbt, isTestnet = false)
        assertNotNull("the analyzer returned no details", details)
        return details!!
    }

    @Test
    fun feeProvenByEveryPreviousTransactionIsVerified() {
        val (a, b) = listOf(p2wpkhCoin(0, 100_000_000), p2wpkhCoin(1, 100_000_000))
        val details = details(listOf(a, b), listOf(p2wpkhInput(a, 0, true), p2wpkhInput(b, 1, true)), listOf(10_000_000, 40_000_000))

        assertEquals(150_000_000L, details.fee)
        assertTrue(details.feeVerified)
    }

    @Test
    fun singleInputFeeIsVerifiedWithoutThePreviousTransaction() {
        // The one BIP-143 signature commits to the only amount there is
        val a = p2wpkhCoin(0, 100_000)
        val details = details(listOf(a), listOf(p2wpkhInput(a, 0, false)), listOf(99_000))

        assertEquals(1_000L, details.fee)
        assertTrue(details.feeVerified)
    }

    /**
     * Two inputs of ours with witness UTXOs only, as several coordinators send multi-input segwit
     * PSBTs over QR: 1 + 1 BTC in, 0.1 BTC out plus 0.4 BTC change, so 1.5 BTC of fee. Signing is
     * refused with "Sign Anyway" offered. If the user signs both inputs in this one round, the
     * declared fee is the real one, so it must still be reported, and marked unverified.
     */
    @Test
    fun multiInputFeeWithoutPreviousTransactionsIsReportedButNotVerified() {
        val (a, b) = listOf(p2wpkhCoin(0, 100_000_000), p2wpkhCoin(1, 100_000_000))
        val details = details(listOf(a, b), listOf(p2wpkhInput(a, 0, false), p2wpkhInput(b, 1, false)), listOf(10_000_000, 40_000_000))

        assertEquals("the declared fee is still reported", 150_000_000L, details.fee)
        assertFalse("but no previous transaction proves it", details.feeVerified)
    }

    /**
     * Input 1 carries no UTXO data, so it declares no amount and used to count as 0: the screen
     * showed a fee of 5,000 sat where signing that coin as well would pay 1,005,000 sat.
     */
    @Test
    fun inputThatDeclaresNoAmountGivesNoFeeRatherThanAnUnderstatedOne() {
        val (a, b) = listOf(p2wpkhCoin(0, 1_000_000), p2wpkhCoin(1, 1_000_000))
        val withoutUtxo = Input.PartiallySignedInputWithoutUtxo(
            null, emptyMap(), emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val details = details(listOf(a, b), listOf(p2wpkhInput(a, 0, true), withoutUtxo), listOf(600_000, 395_000))

        assertNull(details.fee)
        assertFalse(details.feeVerified)
    }

    @Test
    fun taprootOnlyFeeIsVerifiedWithoutPreviousTransactions() {
        // A BIP-341 signature commits to every input's amount and script
        val coins = (0..1).map { index ->
            val internalKey = XonlyPublicKey(key("m/86'/0'/0'/0/$index"))
            coin(Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first), 100_000)
        }
        val inputs = coins.map { coin ->
            Input.WitnessInput.PartiallySignedWitnessInput(
                coin.txOut, null, null, emptyMap(), emptyMap(),
                null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
            )
        }
        val details = details(coins, inputs, listOf(199_000))

        assertEquals(1_000L, details.fee)
        assertTrue(details.feeVerified)
    }
}
