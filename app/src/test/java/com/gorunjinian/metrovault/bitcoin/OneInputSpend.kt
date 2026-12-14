package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.SigVersion
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxHash
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either

/**
 * A PSBT with one input, which spends output 0 of a funding transaction that pays [amount] to
 * [outputScript], and whose signatures are real ones over that transaction. The signature count and
 * the finalizer verify signatures, so tests can't use placeholder bytes for the ones that should count.
 */
internal class OneInputSpend(outputScript: ByteVector, val amount: Satoshi = Satoshi(100_000)) {

    constructor(output: List<ScriptElt>, amount: Satoshi = Satoshi(100_000)) : this(ByteVector(Script.write(output)), amount)

    val prevTx = Transaction(
        version = 2,
        txIn = listOf(TxIn(OutPoint(TxHash("bb".repeat(32)), 0), ByteVector.empty, TxIn.SEQUENCE_FINAL)),
        txOut = listOf(TxOut(amount, outputScript)),
        lockTime = 0,
    )

    val tx = Transaction(
        version = 2,
        txIn = listOf(TxIn(OutPoint(prevTx.txid, 0), ByteVector.empty, TxIn.SEQUENCE_FINAL)),
        txOut = listOf(TxOut(Satoshi(90_000), Script.pay2wpkh(PAYEE))),
        lockTime = 0,
    )

    /** [key]'s signature of the input, hashing [scriptCode] as [sigVersion] says. */
    fun signature(
        key: PrivateKey,
        scriptCode: List<ScriptElt>,
        sigVersion: Int,
        sighashType: Int = SigHash.SIGHASH_ALL,
    ): ByteVector = ByteVector(Transaction.signInput(tx, 0, scriptCode, sighashType, amount, sigVersion, key))

    /** Each of [keys]' [signature], under its public key. */
    fun signaturesBy(keys: List<PrivateKey>, scriptCode: List<ScriptElt>, sigVersion: Int): Map<PublicKey, ByteVector> =
        keys.associate { it.publicKey() to signature(it, scriptCode, sigVersion) }

    /** A segwit v0 signature by [key] of a single-key input: the script code is [key]'s P2PKH script (BIP-143). */
    fun keyHashSignature(key: PrivateKey, sighashType: Int = SigHash.SIGHASH_ALL): ByteVector =
        signature(key, Script.pay2pkh(key.publicKey()), SigVersion.SIGVERSION_WITNESS_V0, sighashType)

    fun psbt(input: Input): Psbt = Psbt(
        Global(version = 0, tx = tx, extendedPublicKeys = emptyList(), unknown = emptyList()),
        listOf(input),
        listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())),
    )

    /** The PSBT with the input read as a witness input: it carries the witness UTXO, and the previous transaction too. */
    fun witness(
        partialSigs: Map<PublicKey, ByteVector> = emptyMap(),
        redeemScript: List<ScriptElt>? = null,
        witnessScript: List<ScriptElt>? = null,
        sighashType: Int? = null,
        taprootKeySignature: ByteVector? = null,
        taprootInternalKey: XonlyPublicKey? = null,
    ): Psbt = psbt(
        Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], prevTx, sighashType, partialSigs, emptyMap(), redeemScript, witnessScript,
            emptySet(), emptySet(), emptySet(), emptySet(), taprootKeySignature, emptyMap(), taprootInternalKey, emptyList()
        )
    )

    /** The PSBT with the input read as a non-witness input: it carries only the previous transaction. */
    fun legacy(
        partialSigs: Map<PublicKey, ByteVector> = emptyMap(),
        redeemScript: List<ScriptElt>? = null,
        sighashType: Int? = null,
    ): Psbt = psbt(
        Input.NonWitnessInput.PartiallySignedNonWitnessInput(
            prevTx, 0, sighashType, partialSigs, emptyMap(), redeemScript, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
    )

    /** The PSBT with the input finalized with [witness] and [scriptSig], keeping its witness UTXO. */
    fun finalizedWitness(witness: ScriptWitness, scriptSig: List<ScriptElt>? = null): Psbt = psbt(
        Input.WitnessInput.FinalizedWitnessInput(
            prevTx.txOut[0], null, witness, scriptSig, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
    )

    /** The PSBT with the input finalized with [scriptSig], keeping its previous transaction. */
    fun finalizedLegacy(scriptSig: List<ScriptElt>): Psbt = psbt(
        Input.NonWitnessInput.FinalizedNonWitnessInput(
            prevTx, 0, scriptSig, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )
    )

    companion object {
        private val PAYEE: PublicKey = DeterministicWallet.generate(ByteArray(32) { 9 }).publicKey

        /** A DER signature with SIGHASH_ALL that no key's verification accepts. */
        val JUNK_SIGNATURE = ByteVector("300602010102010101")

        /** The PSBT signed by [keys] in turn, as vaultovich's signer signs. */
        fun Psbt.signedBy(vararg keys: PrivateKey): Psbt = keys.fold(this) { psbt, key ->
            when (val result = psbt.sign(key, 0)) {
                is Either.Right -> result.value.psbt
                is Either.Left -> throw AssertionError("signing failed: ${result.value}")
            }
        }
    }
}
