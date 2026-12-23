package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.metrovault.domain.service.psbt.PsbtOutputClassifier
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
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
import com.gorunjinian.vaultovich.OutputOwnership
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.SingleSigAccount
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.verifyOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How the review screen decides which outputs are the wallet's: vaultovich's `Psbt.verifyOutput`
 * first, the PSBT-blind address scan for anything it does not prove ours.
 */
class PsbtOutputClassifierTest {

    private val notFound = AddressCheckResult(false, null, null, null)
    private fun found(isChange: Boolean) = AddressCheckResult(true, "m/84'/0'/0'/${if (isChange) 1 else 0}/3", 3, isChange)

    private fun classifyOne(verdict: OutputOwnership?, scanResult: AddressCheckResult?): PsbtOutputOwnership =
        PsbtOutputClassifier.classify(listOf("addr"), emptySet(), verdict?.let { v -> { _: Int -> v } }) { addresses ->
            scanResult?.let { found -> addresses.associateWith { found } }.orEmpty()
        }.single()

    // ========== Decision table ==========

    @Test
    fun provenOursSkipsTheScan() {
        var scanned = false
        val result = PsbtOutputClassifier.classify(
            listOf("addr"),
            emptySet(),
            { OutputOwnership.Ours(branch = 1, index = 7) },
            { scanned = true; emptyMap() }
        )
        assertEquals(listOf(PsbtOutputOwnership.Ours(isChange = true)), result)
        assertTrue("an Ours verdict is proof; the scan must not run", !scanned)
    }

    @Test
    fun onlyTheOutputsNotProvenAreScannedAndOnlyOnce() {
        // For a multisig wallet each address scanned is a thousand scripts of its own
        val verdicts = listOf(
            OutputOwnership.Ours(branch = 1, index = 7),
            OutputOwnership.External,
            OutputOwnership.Mismatch("test"),
            OutputOwnership.Ours(branch = 1, index = 1_000_000),
            OutputOwnership.External,
        )
        val scans = mutableListOf<Set<String>>()
        val result = PsbtOutputClassifier.classify(listOf("change", "payment", "claimed", "far", "unnamed"), emptySet(), { verdicts[it] }) {
            scans += it
            mapOf("unnamed" to found(true))
        }
        assertEquals(listOf(setOf("payment", "claimed", "unnamed")), scans)
        assertEquals(
            listOf(
                PsbtOutputOwnership.Ours(isChange = true),
                PsbtOutputOwnership.External,
                PsbtOutputOwnership.ClaimMismatch,
                PsbtOutputOwnership.UntrackedIndex,
                PsbtOutputOwnership.Ours(isChange = true),
            ),
            result
        )
    }

    @Test
    fun twoOutputsToOneAddressAreEachJudged() {
        // The declared one is proven, and the other is found by the scan
        val result = PsbtOutputClassifier.classify(
            listOf("addr", "addr"),
            emptySet(),
            { if (it == 0) OutputOwnership.Ours(branch = 0, index = 3) else OutputOwnership.External },
            { addresses -> addresses.associateWith { found(false) } }
        )
        assertEquals(List(2) { PsbtOutputOwnership.Ours(isChange = false) }, result)
    }

    @Test
    fun externalFallsBackToTheScan() {
        // Coordinators leave derivation entries off outputs they don't recognize as the wallet's
        assertEquals(PsbtOutputOwnership.Ours(isChange = false), classifyOne(OutputOwnership.External, found(false)))
        assertEquals(PsbtOutputOwnership.External, classifyOne(OutputOwnership.External, notFound))
    }

    @Test
    fun mismatchTheScanCannotPlaceIsFlagged() {
        assertEquals(PsbtOutputOwnership.ClaimMismatch, classifyOne(OutputOwnership.Mismatch("test"), notFound))
    }

    @Test
    fun mismatchThatTheScanFindsIsStillOurs() {
        // The declared path was wrong, but the script provably pays this wallet
        assertEquals(PsbtOutputOwnership.Ours(isChange = true), classifyOne(OutputOwnership.Mismatch("test"), found(true)))
    }

    @Test
    fun withoutAnAccountOnlyTheScanDecides() {
        assertEquals(PsbtOutputOwnership.Ours(isChange = true), classifyOne(null, found(true)))
        assertEquals(PsbtOutputOwnership.External, classifyOne(null, null))
    }

    @Test
    fun oursAtAnIndexNoWalletScansIsNotChange() {
        // Coins sent that deep would get the CHANGE badge, stay out of "Sending", and never be
        // found by the coordinator again
        assertEquals(PsbtOutputOwnership.UntrackedIndex, classifyOne(OutputOwnership.Ours(branch = 1, index = 1_000_000), notFound))
        assertEquals(PsbtOutputOwnership.Ours(isChange = true), classifyOne(OutputOwnership.Ours(branch = 1, index = 999_999), notFound))
    }

    @Test
    fun aThrowingVerifierFallsBackToTheScan() {
        val result = PsbtOutputClassifier.classify(listOf("addr"), emptySet(), { error("boom") }, { mapOf("addr" to found(false)) })
        assertEquals(listOf(PsbtOutputOwnership.Ours(isChange = false)), result)
    }

    // ========== End to end with a real PSBT ==========

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val accountPath = KeyPath("m/84'/0'/0'")
    private val accountKey = master.derivePrivateKey(accountPath).extendedPublicKey
    private val account = SingleSigAccount(fingerprint, accountPath, accountKey, ScriptType.P2WPKH)
    private fun ourKey(branch: Long, index: Long): PublicKey = accountKey.derivePublicKey(listOf(branch, index)).publicKey
    private val attackerKey = DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey

    private fun psbt(vararg outputs: Pair<List<ScriptElt>, Map<PublicKey, KeyPathWithMaster>>): Psbt {
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffeL)),
            outputs.map { (script, _) -> TxOut(Satoshi(10_000), script) },
            0
        )
        val input = Input.PartiallySignedInputWithoutUtxo(
            null, emptyMap(), emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        return Psbt(
            Global(0, tx, emptyList(), emptyList()),
            listOf(input),
            outputs.map { (_, claims) -> Output.WitnessOutput(null, null, claims, null, emptyMap(), emptyList()) }
        )
    }

    @Test
    fun attackerAddressLabelledAsChangeIsFlaggedAndRealChangeIsFolded() {
        val changeClaim = mapOf(ourKey(1, 4) to KeyPathWithMaster(fingerprint, accountPath.append(listOf(1L, 4L))))
        val parsed = psbt(
            Script.pay2wpkh(attackerKey) to emptyMap(),     // the payment
            Script.pay2wpkh(attackerKey) to changeClaim,    // attacker's script, labelled as our change
            Script.pay2wpkh(ourKey(1, 4)) to changeClaim,   // our real change
        )

        val result = PsbtOutputClassifier.classify(
            listOf("payment", "fake change", "change"),
            emptySet(),
            { index -> parsed.verifyOutput(index, account) },
            { emptyMap() }
        )

        assertEquals(
            listOf(
                PsbtOutputOwnership.External,
                PsbtOutputOwnership.ClaimMismatch,
                PsbtOutputOwnership.Ours(isChange = true),
            ),
            result
        )
    }

    @Test
    fun changeAtTheLastUnhardenedIndexIsShownAsAPayment() {
        // Correct change, truthfully declared, at m/84'/0'/0'/1/2147483647
        val far = DeterministicWallet.maxChildIndex
        val farClaim = mapOf(ourKey(1, far) to KeyPathWithMaster(fingerprint, accountPath.append(listOf(1L, far))))
        val parsed = psbt(
            Script.pay2wpkh(attackerKey) to emptyMap(),
            Script.pay2wpkh(ourKey(1, far)) to farClaim,
        )

        val result = PsbtOutputClassifier.classify(
            listOf("payment", "far change"),
            emptySet(),
            { index -> parsed.verifyOutput(index, account) },
            { emptyMap() }
        )

        assertEquals(listOf(PsbtOutputOwnership.External, PsbtOutputOwnership.UntrackedIndex), result)
    }

    // ========== Silent-payment outputs ==========

    @Test
    fun aSilentPaymentOutputIsAPaymentWhateverItsScriptAndDerivationsSay() {
        // Signing writes its script from the recipient's keys, so neither a proven claim on the
        // script the PSBT gives it nor a scan of the address shown for it makes it the wallet's
        val result = PsbtOutputClassifier.classify(
            listOf("payment", "silent payment"),
            setOf(1),
            { index -> if (index == 1) OutputOwnership.Ours(branch = 1, index = 0) else OutputOwnership.External },
            { addresses -> addresses.associateWith { if (it == "silent payment") found(true) else notFound } },
        )
        assertEquals(listOf(PsbtOutputOwnership.External, PsbtOutputOwnership.External), result)
    }

    @Test
    fun theWalletsChangeScriptAndDerivationOnASilentPaymentOutputIsNotChange() {
        val changeClaim = mapOf(ourKey(1, 0) to KeyPathWithMaster(fingerprint, accountPath.append(listOf(1L, 0L))))
        val spInfo = DataEntry(ByteVector("09"), ByteVector(attackerKey.value.toByteArray() + ourKey(0, 0).value.toByteArray()))
        val base = psbt(Script.pay2wpkh(attackerKey) to emptyMap(), Script.pay2wpkh(ourKey(1, 0)) to changeClaim)
        val parsed = base.copy(outputs = listOf(base.outputs[0], (base.outputs[1] as Output.WitnessOutput).copy(unknown = listOf(spInfo))))
        // What vaultovich proves from the PSBT as given, before signing replaces the script
        assertEquals(OutputOwnership.Ours(branch = 1, index = 0), parsed.verifyOutput(1, account))
        assertEquals(setOf(1), PsbtOutputClassifier.silentPaymentOutputs(parsed))

        val result = PsbtOutputClassifier.classify(
            listOf("payment", "change"),
            PsbtOutputClassifier.silentPaymentOutputs(parsed),
            { index -> parsed.verifyOutput(index, account) },
            { emptyMap() },
        )

        assertEquals(listOf(PsbtOutputOwnership.External, PsbtOutputOwnership.External), result)
    }
}
