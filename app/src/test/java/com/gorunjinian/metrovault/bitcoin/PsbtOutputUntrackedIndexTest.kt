package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.PsbtOutput
import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.metrovault.domain.service.psbt.PsbtOutputClassifier
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.feature.transaction.components.OutputWithType
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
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
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.SingleSigAccount
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.verifyOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An output that provably pays the wallet, but at an address index no wallet scans (1,000,000 and
 * up): shown as a payment flagged UNTRACKED, with wording that says it is the wallet's. "NOT YOURS"
 * and "does not pay this wallet" would be wrong for a real derivation.
 */
class PsbtOutputUntrackedIndexTest {

    private val notFound = AddressCheckResult(false, null, null, null)

    private fun classifyOne(verdict: OutputOwnership): PsbtOutputOwnership =
        PsbtOutputClassifier.classify(listOf("addr"), { verdict }, { notFound }).single()

    @Test
    fun oursAtOrPastTheIndexLimitIsUntrackedNotChange() {
        assertEquals(PsbtOutputOwnership.UntrackedIndex, classifyOne(OutputOwnership.Ours(branch = 1, index = 1_000_000)))
        assertEquals(PsbtOutputOwnership.UntrackedIndex, classifyOne(OutputOwnership.Ours(branch = 0, index = 1_000_000)))
        assertEquals(PsbtOutputOwnership.Ours(isChange = true), classifyOne(OutputOwnership.Ours(branch = 1, index = 999_999)))
        // A script that does not derive from the wallet is still NOT YOURS
        assertEquals(PsbtOutputOwnership.ClaimMismatch, classifyOne(OutputOwnership.Mismatch("test")))
    }

    @Test
    fun changeAtTheLastUnhardenedIndexIsUntracked() {
        val master = DeterministicWallet.generate(
            MnemonicCode.toSeed(
                "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
                ""
            )
        )
        val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
        val accountPath = KeyPath("m/84'/0'/0'")
        val accountKey = master.derivePrivateKey(accountPath).extendedPublicKey
        val account = SingleSigAccount(fingerprint, accountPath, accountKey, ScriptType.P2WPKH)
        val far = DeterministicWallet.maxChildIndex
        val farKey: PublicKey = accountKey.derivePublicKey(listOf(1L, far)).publicKey
        val stranger: PublicKey = DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey

        // Correct change, truthfully declared, at m/84'/0'/0'/1/2147483647
        val outputs = listOf(
            Script.pay2wpkh(stranger) to emptyMap<PublicKey, KeyPathWithMaster>(),
            Script.pay2wpkh(farKey) to mapOf(farKey to KeyPathWithMaster(fingerprint, accountPath.append(listOf(1L, far)))),
        )
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffeL)),
            outputs.map { (script, _) -> TxOut(Satoshi(10_000), script) },
            0
        )
        val input = Input.PartiallySignedInputWithoutUtxo(
            null, emptyMap(), emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val psbt = Psbt(
            Global(0, tx, emptyList(), emptyList()),
            listOf(input),
            outputs.map { (_, claims) -> Output.WitnessOutput(null, null, claims, null, emptyMap(), emptyList()) }
        )

        val result = PsbtOutputClassifier.classify(
            listOf("payment", "far change"),
            { index -> psbt.verifyOutput(index, account) },
            { notFound }
        )

        assertEquals(listOf(PsbtOutputOwnership.External, PsbtOutputOwnership.UntrackedIndex), result)
    }

    @Test
    fun theReviewCountsItAsSentAndFlagsItAsUntracked() {
        val shown = OutputWithType.of(PsbtOutput("bc1q…", 900_000), PsbtOutputOwnership.UntrackedIndex)

        assertFalse("left out of Sending", shown.isOurAddress)
        assertEquals(false, shown.isChangeAddress)
        assertTrue(shown.untrackedIndex)
        assertFalse("not the NOT YOURS flag", shown.claimMismatch)
    }
}
