package com.gorunjinian.metrovault.bitcoin.silentpayments

import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.SpSpendingError
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletSigningService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentReceiveSigner
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentWalletService
import com.gorunjinian.metrovault.storage.RamContext
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentPaymentReceiveSignerTest {
    private val seed = MnemonicCode.toSeed(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), ""
    )
    private val master = DeterministicWallet.generate(seed)
    private val keys = SilentPaymentWalletService.deriveKeys(master, account = 0, isTestnet = true)
    private val op0 = OutPoint(TxId(ByteVector32("0101010101010101010101010101010101010101010101010101010101010101")), 0L)
    private val tweak = ByteVector32("0303030303030303030303030303030303030303030303030303030303030303")

    /** Build a PSBT spending an SP output: P_k = (b_spend + tweak)·G, scriptPubKey = P2TR(P_k). */
    private fun spSpendingPsbt(
        inputTweak: ByteVector32?,
        outputKeyTweak: ByteVector32 = tweak,
        taprootInput: Boolean = true,
        sighashType: Int? = null,
    ): Psbt {
        val d = keys.spendPrivateKey + PrivateKey(outputKeyTweak)
        val scriptPubKey = if (taprootInput) {
            Script.write(Script.pay2tr(d.xOnlyPublicKey())).byteVector()
        } else {
            Script.write(Script.pay2wpkh(keys.spendPublicKey)).byteVector()
        }
        val unknown = inputTweak?.let { listOf(DataEntry(ByteVector("20"), it)) } ?: emptyList()
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            TxOut(Satoshi(50_000), scriptPubKey), null, sighashType, emptyMap(), emptyMap(), null, null,
            emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, unknown
        )
        val recipientOut = TxOut(Satoshi(40_000), Script.pay2wpkh(keys.spendPublicKey))
        val tx = Transaction(2, listOf(TxIn(op0, ByteVector.empty, 0xfffffffeL)), listOf(recipientOut), 0)
        val output = Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())
        return Psbt(Global(2, tx, emptyList(), emptyList(), fallbackLocktime = 0L), listOf(input), listOf(output))
    }

    @Test
    fun signsReceivedSilentPaymentInputWithValidSchnorrSig() {
        val psbt = spSpendingPsbt(inputTweak = tweak)
        val result = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)
        assertTrue("expected Right, got $result", result is Either.Right)
        val signed = (result as Either.Right).value

        val sig = signed.inputs[0].taprootKeySignature
        assertNotNull("input must be signed", sig)
        assertEquals(64, sig!!.size())

        // The signature must verify against the output key P_k = (b_spend + tweak)·G.
        val pk = (keys.spendPrivateKey + PrivateKey(tweak)).xOnlyPublicKey()
        val sighash = signed.global.tx.hashForSigningTaprootKeyPath(
            0, listOf(signed.inputs[0].witnessUtxo!!), SigHash.SIGHASH_DEFAULT
        )
        assertTrue("Schnorr signature must verify against P_k", Crypto.verifySignatureSchnorr(sighash, sig, pk))
    }

    @Test
    fun rejectsWrongTweak() {
        // The PSBT declares a tweak that does NOT derive the input's output key.
        val wrongTweak = ByteVector32("0404040404040404040404040404040404040404040404040404040404040404")
        val psbt = spSpendingPsbt(inputTweak = wrongTweak, outputKeyTweak = tweak)
        val result = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)
        assertTrue(result is Either.Left)
        assertTrue((result as Either.Left).value is SpSpendingError.SpendKeyMismatch)
    }

    /**
     * PSBT_IN_SIGHASH_TYPE is parsed as a signed Int, so a declared 0xFFFFFFFF arrives as -1. It
     * slips past `hashForSigningSchnorr`'s `sighashType <= 0x03` guard and would be masked into
     * SIGHASH_SINGLE | SIGHASH_ANYONECANPAY — a real signature over semantics never shown to the user.
     */
    @Test
    fun rejectsNegativeSighashTypeOnReceiveSpend() {
        val psbt = spSpendingPsbt(inputTweak = tweak, sighashType = -1)
        val result = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)
        assertTrue("a negative sighash type must be refused, not masked: $result", result is Either.Left)
        assertEquals(SpSpendingError.Refused(InputSigningRefusal.UnsupportedSighash(0, -1)), (result as Either.Left).value)
    }

    /** 0x41 makes `hashForSigningSchnorr` throw, escaping the Either contract entirely. */
    @Test
    fun rejectsOutOfRangeSighashTypeOnReceiveSpend() {
        val psbt = spSpendingPsbt(inputTweak = tweak, sighashType = 0x41)
        val result = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)
        assertTrue("0x41 must be refused without throwing: $result", result is Either.Left)
        assertEquals(SpSpendingError.Refused(InputSigningRefusal.UnsupportedSighash(0, 0x41)), (result as Either.Left).value)
    }

    /**
     * SIGHASH_NONE, SINGLE and the ANYONECANPAY variants are valid BIP-341 types, but a signature
     * with one of them leaves the outputs or the other inputs uncommitted: after it leaves the
     * device the coordinator can replace the outputs and take the coin. PsbtSigner allows only
     * DEFAULT and ALL, and the review screen doesn't show the sighash type.
     */
    @Test
    fun refusesSighashTypesThatLeaveOutputsOrInputsUncommitted() {
        val uncommitting = mapOf(
            "NONE" to SigHash.SIGHASH_NONE,
            "SINGLE" to SigHash.SIGHASH_SINGLE,
            "ALL|ANYONECANPAY" to (SigHash.SIGHASH_ALL or SigHash.SIGHASH_ANYONECANPAY),
            "NONE|ANYONECANPAY" to (SigHash.SIGHASH_NONE or SigHash.SIGHASH_ANYONECANPAY),
            "SINGLE|ANYONECANPAY" to (SigHash.SIGHASH_SINGLE or SigHash.SIGHASH_ANYONECANPAY),
        )
        for ((name, type) in uncommitting) {
            val result = SilentPaymentReceiveSigner.signTweakedInputs(spSpendingPsbt(tweak, sighashType = type), keys.spendPrivateKey)
            assertTrue("SIGHASH_$name must be refused: $result", result is Either.Left)
            assertEquals(SpSpendingError.Refused(InputSigningRefusal.SighashNotAllowed(0, type)), (result as Either.Left).value)
        }
    }

    /** SIGHASH_ALL, the one non-default type the policy allows, must still sign, with the byte appended. */
    @Test
    fun signsReceiveSpendWithSighashAll() {
        val psbt = spSpendingPsbt(inputTweak = tweak, sighashType = SigHash.SIGHASH_ALL)
        val result = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)
        assertTrue("expected Right, got $result", result is Either.Right)
        val sig = (result as Either.Right).value.inputs[0].taprootKeySignature!!
        assertEquals(65, sig.size())
        assertEquals(SigHash.SIGHASH_ALL.toByte(), sig[64])
    }

    @Test
    fun rejectsNonTaprootInput() {
        val psbt = spSpendingPsbt(inputTweak = tweak, taprootInput = false)
        val result = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)
        assertTrue(result is Either.Left)
        assertTrue((result as Either.Left).value is SpSpendingError.InputNotTaproot)
    }

    @Test
    fun reportsNoTweakInputs() {
        val psbt = spSpendingPsbt(inputTweak = null)
        val result = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)
        assertTrue(result is Either.Left)
        assertEquals(SpSpendingError.NoTweakInputs, (result as Either.Left).value)
    }

    @Test
    fun signedPsbtRoundTripsAsV2() {
        val signed = (SilentPaymentReceiveSigner.signTweakedInputs(spSpendingPsbt(tweak), keys.spendPrivateKey) as Either.Right).value
        val reread = (Psbt.read(Psbt.write(signed).toByteArray()) as Either.Right).value
        assertEquals(2L, reread.global.version)
        assertNotNull(reread.inputs[0].taprootKeySignature)
    }

    private fun sign(psbt: Psbt) = SilentPaymentReceiveSigner.signTweakedInputs(psbt, keys.spendPrivateKey)

    private fun error(psbt: Psbt): SpSpendingError? = (sign(psbt) as? Either.Left)?.value

    /** [spSpendingPsbt] with its input also carrying [entry]. */
    private fun withEntry(entry: DataEntry): Psbt {
        val psbt = spSpendingPsbt(tweak)
        val input = psbt.inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput
        return psbt.copy(inputs = listOf(input.copy(unknown = input.unknown + entry)))
    }

    /** PSBT_IN_SP_SPEND_BIP32_DERIVATION naming [spendKey], with [value] as its fingerprint and path. */
    private fun declares(spendKey: PublicKey, value: String = "73c5da0a") = DataEntry(ByteVector("1f").concat(spendKey.value), ByteVector(value))

    @Test
    fun aSignatureEndsWhatTheTransactionAllowedToChange() {
        // BIP-370: "a signer must update the PSBT_GLOBAL_TX_MODIFIABLE field after signing inputs so that
        // it accurately reflects the state of the PSBT". The signature commits to every input and output.
        val psbt = spSpendingPsbt(tweak)
        for (flags in 0..3) {
            val signed = (sign(psbt.copy(global = psbt.global.copy(txModifiable = flags.toByte()))) as Either.Right).value
            assertEquals("flags $flags", 0.toByte(), signed.global.txModifiable)
        }
        assertNull("an absent field stays absent", (sign(psbt) as Either.Right).value.global.txModifiable)
    }

    @Test
    fun onlyThisWalletsSpendKeyMayBeDeclared() {
        assertTrue(sign(withEntry(declares(keys.spendPublicKey))) is Either.Right)
        // BIP-376: an updater that won't reveal the path sets "a 4-byte zero fingerprint with no derivation paths"
        assertTrue(sign(withEntry(declares(keys.spendPublicKey, "00000000"))) is Either.Right)
        assertEquals(SpSpendingError.SpendKeyMismatch(0), error(withEntry(declares(keys.scanPublicKey))))
    }

    @Test
    fun aTweakThatCannotBeUsedIsRefusedWithoutThrowing() {
        val psbt = spSpendingPsbt(tweak)
        val input = psbt.inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput
        // Not 32 bytes (the reader refuses it, but a PSBT can be built in memory), zero, and minus the
        // spend key, whose sum with it is zero
        for (bad in listOf("03", "00".repeat(32), (-keys.spendPrivateKey).value.toHex())) {
            val result = error(psbt.copy(inputs = listOf(input.copy(unknown = listOf(DataEntry(ByteVector("20"), ByteVector(bad)))))))
            assertEquals(bad, SpSpendingError.SpendKeyMismatch(0), result)
        }
    }

    /** [psbt] with its input carrying only its previous transaction. */
    private fun previousTransactionOnly(psbt: Psbt): Psbt {
        val input = psbt.inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput
        val prevTx = Transaction(2, listOf(TxIn(op0, ByteVector.empty, 0xffffffffL)), listOf(input.txOut), 0)
        return psbt.copy(
            global = psbt.global.copy(tx = psbt.global.tx.copy(txIn = listOf(TxIn(OutPoint(prevTx, 0L), ByteVector.empty, 0xfffffffeL)))),
            inputs = listOf(
                Input.NonWitnessInput.PartiallySignedNonWitnessInput(
                    prevTx, 0, null, emptyMap(), emptyMap(), null, emptySet(), emptySet(), emptySet(), emptySet(), input.unknown
                )
            )
        )
    }

    @Test
    fun aCoinWithOnlyItsPreviousTransactionIsSigned() {
        val signed = (sign(previousTransactionOnly(spSpendingPsbt(tweak))) as Either.Right).value
        assertEquals(1, PsbtAnalyzer.analyzeInputSignatures(signed, 0).currentSignatures)
        assertTrue(PsbtAnalyzer.canFinalize(signed))
    }

    @Test
    fun everyErrorNamesItsInputAndNoClass() {
        // vaultovich's own reasons name PSBT fields, and its failures print as their class
        val errors = listOf(
            error(spSpendingPsbt(ByteVector32("04".repeat(32)))),
            error(withEntry(declares(keys.scanPublicKey))),
            error(spSpendingPsbt(tweak, taprootInput = false)),
            error(spSpendingPsbt(tweak, sighashType = SigHash.SIGHASH_NONE)),
        )
        for (error in errors) {
            assertTrue("${error?.message}", error!!.message.startsWith("Input #0"))
            assertFalse(error.message, listOf("PSBT_IN", "Failure", "(index=", "SpSpendingError").any { it in error.message })
        }
    }

    // ---- Through signSingleSig ----

    private fun signSingleSig(psbt: Psbt, accountPath: String) =
        WalletSigningService(SecureStorage(RamContext()), BitcoinService(), MultisigChangeValidator(MultisigAddressService()))
            .signSingleSig(psbt, SeedAccount(master, accountPath))

    @Test
    fun aFinalizedInputThatKeptItsTweakDoesNotBlockTheOthers() {
        // BIP-376 has the finalizer remove the tweak; one that left it made the whole PSBT fail as
        // "not a taproot output", even in a wallet that has nothing to do with that input
        val received = spSpendingPsbt(tweak).inputs[0] as Input.WitnessInput.PartiallySignedWitnessInput
        val final = Input.WitnessInput.FinalizedWitnessInput(
            received.txOut, null, ScriptWitness(listOf(ByteVector(ByteArray(64) { 1 }))), null,
            emptySet(), emptySet(), emptySet(), emptySet(), received.unknown
        )
        val internalKey = XonlyPublicKey(master.derivePrivateKey(KeyPath("m/86'/1'/0'/0/0")).publicKey)
        val own = received.copy(
            txOut = TxOut(Satoshi(50_000), Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first)), unknown = emptyList()
        )
        fun psbt(vararg inputs: Input): Psbt = spSpendingPsbt(tweak).let { base ->
            val txIn = inputs.indices.map { TxIn(OutPoint(op0.txid, it.toLong()), ByteVector.empty, 0xfffffffeL) }
            base.copy(global = base.global.copy(tx = base.global.tx.copy(txIn = txIn)), inputs = inputs.toList())
        }

        val beside = signSingleSig(psbt(final, own), "m/86'/1'/0'")
        assertTrue("$beside", beside is SigningResult.Success)
        assertNotNull((beside as SigningResult.Success).psbt.inputs[1].taprootKeySignature)

        val twoReceived = signSingleSig(psbt(final, received), "m/352'/1'/0'")
        assertTrue("$twoReceived", twoReceived is SigningResult.Success)
        assertNotNull((twoReceived as SigningResult.Success).psbt.inputs[1].taprootKeySignature)

        // Nothing left to sign is no success
        assertTrue(signSingleSig(psbt(final), "m/352'/1'/0'") is SigningResult.Failure)
        // One still to be signed fails the whole attempt in a wallet that can't sign it
        assertTrue(signSingleSig(psbt(received, own), "m/86'/1'/0'") is SigningResult.Failure)
    }
}
