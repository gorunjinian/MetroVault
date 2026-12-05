package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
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
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Nothing of this wallet's to sign" as an explicit result. The silent-payment receive pre-stage
 * signs its inputs before `PsbtSigner` runs; for a pure silent-payment spend the signer then finds
 * nothing else, and that has to be a success. It used to be told apart only as an empty refusal
 * list, which is also what a parse failure or an exception gives, so those released the pre-stage's
 * signatures as a success too.
 */
class PsbtSignerNothingToSignTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val accountPath = KeyPath("m/84'/0'/0'")
    private val accountKey = master.derivePrivateKey(accountPath)
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val ourKey: PublicKey = master.derivePrivateKey(KeyPath("m/84'/0'/0'/0/0")).publicKey
    private val strangerKey: PublicKey = DeterministicWallet.generate(ByteArray(32) { 3 }).publicKey

    /** One P2WPKH input paying [key], declared as ours when [declared]. */
    private fun psbt(key: PublicKey, declared: Boolean, sighash: Int? = null): Psbt {
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffdL)),
            listOf(TxOut(Satoshi(49_000), Script.pay2wpkh(strangerKey))),
            0
        )
        val derivation = if (declared) mapOf(key to KeyPathWithMaster(fingerprint, KeyPath("m/84'/0'/0'/0/0"))) else emptyMap()
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            TxOut(Satoshi(50_000), Script.pay2wpkh(key)), null, sighash, emptyMap(), derivation,
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        return Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())))
    }

    private fun sign(psbt: Psbt, acceptNothingToSign: Boolean) = PsbtSigner.signParsedPsbt(
        psbt, master, accountKey, ScriptType.P2WPKH,
        isTestnet = false, accountPath = accountPath, acceptNothingToSign = acceptNothingToSign,
    )

    @Test
    fun nothingOfOursIsAnEmptyRefusalListByDefault() {
        assertEquals(Either.Left(emptyList<InputSigningRefusal>()), sign(psbt(strangerKey, declared = false), acceptNothingToSign = false))
    }

    @Test
    fun nothingOfOursIsAnUnchangedSuccessWhenTheCallerAcceptsIt() {
        val unsigned = psbt(strangerKey, declared = false)
        val result = sign(unsigned, acceptNothingToSign = true)

        assertTrue("expected a success: $result", result is Either.Right)
        val signed = (result as Either.Right).value
        assertEquals(unsigned, signed.psbt)
        assertTrue(signed.refusals.isEmpty())
    }

    @Test
    fun aRefusalIsStillARefusal() {
        // Our input, but with a sighash type MetroVault does not sign: refused, not "nothing to sign"
        val result = sign(psbt(ourKey, declared = true, sighash = SigHash.SIGHASH_NONE), acceptNothingToSign = true)

        assertTrue("expected a refusal: $result", result is Either.Left)
        assertTrue((result as Either.Left).value.single() is InputSigningRefusal.SighashNotAllowed)
    }

    @Test
    fun ourInputIsStillSigned() {
        val result = sign(psbt(ourKey, declared = true), acceptNothingToSign = true)

        assertTrue("expected a signature: $result", result is Either.Right)
        assertTrue((result as Either.Right).value.psbt.inputs[0].partialSigs.containsKey(ourKey))
    }

    @Test
    fun aPsbtThatCannotBeReadIsStillAFailure() {
        val result = PsbtSigner.signPsbt(
            "not a PSBT", master, accountKey, ScriptType.P2WPKH,
            isTestnet = false, accountPath = accountPath, acceptNothingToSign = true,
        )
        assertEquals(Either.Left(emptyList<InputSigningRefusal>()), result)
    }
}
