package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.byteVector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BIP-352 never counts a multisig wallet's CHECKMULTISIG inputs toward a silent payment's shared
 * secret, and the app doesn't verify the shares other signers add (BIP-375), so it can't check the
 * script a coordinator puts beside a `PSBT_OUT_SP_V0_INFO`. Its signing gate refuses such a PSBT,
 * and the review does not show the `sp1q…` address as the payee of a script nothing on the device
 * derived.
 */
class MultisigSilentPaymentTest {

    private val validator = MultisigChangeValidator(MultisigAddressService())
    private val accountPath = KeyPath("m/48'/0'/0'/2'")

    private inner class Signer(words: String) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
        val account = master.derivePrivateKey(accountPath).extendedPublicKey
        fun key(branch: Long, index: Long): PublicKey = account.derivePublicKey(listOf(branch, index)).publicKey
        fun cosignerInfo() = CosignerInfo(
            xpub = DeterministicWallet.encode(account, DeterministicWallet.xpub),
            fingerprint = Descriptor.formatFingerprint(fingerprint),
            derivationPath = "48h/0h/0h/2h",
            isLocal = false
        )
    }

    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val coordinator = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

    private val config = MultisigConfig(
        m = 2, n = 2, cosigners = listOf(a.cosignerInfo(), b.cosignerInfo()),
        localKeyFingerprints = emptyList(), scriptType = MultisigScriptType.P2WSH, rawDescriptor = ""
    )

    /** The wallet's 2-of-2 P2WSH script at `branch/index`, and its derivation entries. */
    private fun ourScript(branch: Long, index: Long) =
        Script.pay2wsh(Script.createMultiSigMofN(2, listOf(a, b).map { it.key(branch, index) }.sortedBy { it.value.toHex() }))
    private fun ourClaims(branch: Long, index: Long) =
        listOf(a, b).associate { it.key(branch, index) to KeyPathWithMaster(it.fingerprint, accountPath.append(listOf(branch, index))) }

    /** `PSBT_OUT_SP_V0_INFO` for the recipient the user means to pay. */
    private val spInfo = DataEntry(ByteVector("09"), ByteVector(b.key(0, 7).value.toByteArray() + b.key(0, 8).value.toByteArray()))

    /** Output 0 pays [script] and carries [unknown]; spends one coin of the wallet. */
    private fun psbt(script: ByteVector, claims: Map<PublicKey, KeyPathWithMaster> = emptyMap(), unknown: List<DataEntry> = listOf(spInfo)): Psbt {
        val tx = Transaction(2, listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffdL)), listOf(TxOut(Satoshi(90_000), script)), 0)
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            TxOut(Satoshi(100_000), ourScript(0, 0)), null, null, emptyMap(), ourClaims(0, 0), null, null,
            emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        return Psbt(
            Global(2, tx, emptyList(), emptyList(), fallbackLocktime = 0L),
            listOf(input),
            listOf(Output.WitnessOutput(null, null, claims, null, emptyMap(), unknown))
        )
    }

    private fun assertRefusedAsSilentPayment(label: String, psbt: Psbt) =
        assertEquals(label, MultisigChangeValidator.Result.SilentPaymentOutput(0), validator.validate(psbt, config))

    @Test
    fun theCoordinatorsScriptUnderASilentPaymentAddressIsRefused() {
        val coordinatorScript = Script.write(Script.pay2tr(coordinator.key(0, 0).xOnly())).byteVector()
        assertRefusedAsSilentPayment("coordinator's script", psbt(coordinatorScript))
    }

    @Test
    fun aSilentPaymentOutputIsRefusedWhateverElseItCarries() {
        assertRefusedAsSilentPayment("no script yet", psbt(ByteVector.empty))
        // The wallet's own change script and derivations: what vaultovich proves is not what a
        // silent-payment output would pay
        assertRefusedAsSilentPayment("our change", psbt(Script.write(ourScript(1, 0)).byteVector(), ourClaims(1, 0)))
        // A value that does not parse as scan and spend keys is still the field
        assertRefusedAsSilentPayment("malformed", psbt(ByteVector.empty, unknown = listOf(DataEntry(ByteVector("09"), ByteVector("00")))))
    }

    @Test
    fun withoutSilentPaymentFieldsTheSamePsbtPasses() {
        val change = psbt(Script.write(ourScript(1, 0)).byteVector(), ourClaims(1, 0), unknown = emptyList())
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(change, config))
    }

    @Test
    fun theReviewDoesNotLabelAScriptThisWalletCannotDeriveWithTheSilentPaymentAddress() {
        val coordinatorScript = Script.write(Script.pay2tr(coordinator.key(0, 0).xOnly())).byteVector()
        // A multisig wallet gives the review no keys to derive with (no SilentPaymentDisplayContext)
        val shown = PsbtAnalyzer.resolveSilentPaymentsForDisplay(psbt(coordinatorScript), false, BitcoinUtils.getChainHash(false), null)
        assertTrue("sp1q… shown for the coordinator's script: ${shown.nominalByIndex}", shown.nominalByIndex.isEmpty())
        assertTrue(shown.resolutions.isEmpty())
    }

    @Test
    fun theReviewOfAMalformedSilentPaymentFieldStillOpens() {
        // The signing gate refuses it and says why; the review must open to show that
        val malformed = psbt(ByteVector.empty, unknown = listOf(DataEntry(ByteVector("09"), ByteVector("00"))))
        assertNotNull("the review did not open", PsbtAnalyzer.getPsbtDetails(malformed, false, null))
    }
}
