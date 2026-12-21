package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptFlags
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.SigVersion
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.byteVector

/**
 * Whether the signatures a PSBT input carries sign its transaction, as vaultovich's script
 * interpreter checks them under the standard flags (the same check the extractor runs). BIP-174
 * asks that a PSBT_IN_PARTIAL_SIG "should be a valid ECDSA signature corresponding to the pubkey
 * that would return true when verified", but a PSBT can carry anything there. Counting by key
 * alone showed junk bytes under a cosigner's key as that cosigner's signature.
 *
 * Everything is checked against the PSBT's own data: its unsigned transaction and the outputs its
 * inputs spend. A previous transaction is checked against the outpoint when the PSBT is read, but
 * a witness UTXO alone can't be checked on the phone. A coordinator that misstates one can make a
 * signature verify here that the network would refuse, and the same goes for the finalizer.
 */
internal object PsbtSignatureVerifier {

    /**
     * How an input's ECDSA signatures are hashed.
     *
     * @property program the serialized script that holds the input's keys: the spent output
     *   script, behind P2SH the redeem script, and behind P2WSH the witness script
     * @property scriptCode what the signature hash commits to: the program, or for P2WPKH the
     *   P2PKH script of its key hash (BIP-143)
     * @property sigVersion SIGVERSION_WITNESS_V0 when the input spends a segwit v0 program,
     *   natively or behind P2SH, else SIGVERSION_BASE
     */
    class SigningScript(val program: ByteArray, val scriptCode: ByteArray, val sigVersion: Int)

    /**
     * [input]'s [SigningScript]. Null when the spent output is unknown, or when the PSBT supplies a
     * redeem or witness script that the layer below doesn't hash. BIP-174 asks the same of a
     * signer: "If a redeemScript is provided, the scriptPubKey must be for that redeemScript", and
     * "If a witnessScript is provided, the scriptPubKey or the redeemScript must be for that
     * witnessScript". Null too for a witness program that ECDSA doesn't sign: P2WSH without its
     * witness script, taproot, or a later version.
     *
     * The signature hash follows the script, not how vaultovich read the input: a segwit input
     * that carries only its previous transaction is read as a non-witness input, but its
     * signatures are still BIP-143 ones.
     */
    fun signingScript(input: Input): SigningScript? {
        val spent = PsbtUtils.spentOutput(input)?.publicKeyScript?.toByteArray() ?: return null
        val redeemScript = input.redeemScript
        val layer = when {
            redeemScript == null -> spent
            Script.write(Script.pay2sh(redeemScript)).contentEquals(spent) -> Script.write(redeemScript)
            else -> return null
        }
        val witnessScript = input.witnessScript
        val witnessProgram = OutputScripts.witnessProgram(layer.byteVector())
        return when {
            witnessScript != null -> {
                if (!Script.write(Script.pay2wsh(witnessScript)).contentEquals(layer)) return null
                val program = Script.write(witnessScript)
                SigningScript(program, program, SigVersion.SIGVERSION_WITNESS_V0)
            }
            // P2WPKH: the script code is the P2PKH script of the key hash
            witnessProgram != null && witnessProgram.first == 0 && witnessProgram.second.size == 20 ->
                SigningScript(layer, Script.write(Script.pay2pkh(witnessProgram.second)), SigVersion.SIGVERSION_WITNESS_V0)
            witnessProgram != null -> null
            else -> SigningScript(layer, layer, SigVersion.SIGVERSION_BASE)
        }
    }

    /**
     * The valid partial signature of input [index] by the key it is locked to, with that key: the
     * key a P2WPKH or P2PKH script pays to, natively, behind P2SH or as the witness script
     * ([signingScript]). Null when no partial signature by that key verifies. Any other script,
     * even one that pushes the key (P2PK, `<A> OP_CHECKSIGVERIFY <B> OP_CHECKSIG`, a bare multisig
     * output), has no single key whose signature completes it.
     */
    fun singleKeySignature(psbt: Psbt, index: Int): Pair<PublicKey, ByteVector>? {
        val input = psbt.inputs.getOrNull(index) ?: return null
        val script = signingScript(input) ?: return null
        return input.partialSigs.entries.firstOrNull { (key, sig) ->
            paysTo(script.program, key) && verifiesPartialSignature(psbt, index, script, key, sig)
        }?.toPair()
    }

    /**
     * The valid partial signatures of input [index] by the keys of its m-of-n multisig script, the
     * one [signingScript] finds the spent output committing to, by key. Empty when that script is
     * unknown or not a multisig.
     */
    fun multisigSignatures(psbt: Psbt, index: Int): Map<ByteVector, ByteVector> {
        val input = psbt.inputs.getOrNull(index) ?: return emptyMap()
        val script = signingScript(input) ?: return emptyMap()
        val multisig = runCatching { Script.parse(script.program) }.getOrNull()?.let(MultisigScript::of) ?: return emptyMap()
        return input.partialSigs.filter { (key, sig) ->
            key.value in multisig.keys && verifiesPartialSignature(psbt, index, script, key, sig)
        }.mapKeys { it.key.value }
    }

    /** Whether [program], a serialized script, is exactly the P2WPKH or the P2PKH script of [key]. */
    private fun paysTo(program: ByteArray, key: PublicKey): Boolean =
        Script.write(Script.pay2wpkh(key)).contentEquals(program) ||
            Script.write(Script.pay2pkh(key)).contentEquals(program)

    /**
     * Whether [signature], listed under [key], is a valid signature by [key] for input [index] of
     * [psbt], hashed as [script] says. Whether the script is locked to [key] is the caller's to
     * check: a stranger's key signs just as validly.
     */
    fun verifiesPartialSignature(
        psbt: Psbt,
        index: Int,
        script: SigningScript,
        key: PublicKey,
        signature: ByteVector,
    ): Boolean {
        val input = psbt.inputs.getOrNull(index) ?: return false
        val amount = PsbtUtils.spentOutput(input)?.amount ?: return false
        // The legacy and BIP-143 hashes use the input's own amount and no other spent output
        val context = Script.Context(psbt.global.tx, index, amount, emptyList())
        return runCatching {
            Script.Runner(context, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
                .checkSignatureEcdsa(key.value.toByteArray(), signature.toByteArray(), script.scriptCode, script.sigVersion)
        }.getOrDefault(false)
    }

    /**
     * Whether input [index] of [psbt] spends a P2TR output and carries a valid key-path signature
     * for it (BIP-341). vaultovich reads PSBT_IN_TAP_KEY_SIG from any witness input and checks only
     * its length; BIP-371 defines it "for key path spending a Taproot output". The signature hash
     * commits to every spent output, so all of them must be known.
     */
    fun verifiesKeyPathSignature(psbt: Psbt, index: Int): Boolean {
        val input = psbt.inputs.getOrNull(index) ?: return false
        val signature = input.taprootKeySignature ?: return false
        val spent = PsbtUtils.spentOutput(input) ?: return false
        if (!runCatching { Script.isPay2tr(spent.publicKeyScript) }.getOrDefault(false)) return false
        val spentOutputs = spentOutputs(psbt) ?: return false
        return spends(psbt, index, spent, spentOutputs, ByteArray(0), ScriptWitness(listOf(signature)))
    }

    /**
     * Whether finalized input [index] of [psbt] carries a final scriptSig and witness that spend
     * its output. A PSBT can mark an input final with an empty or made-up one, which the finalized
     * transaction could not spend. An output that needs neither, such as pay-to-anchor, passes.
     * Without the spent output there is nothing to check against, and the extractor refuses the
     * input too.
     */
    fun verifiesFinalScripts(psbt: Psbt, index: Int): Boolean {
        val input = psbt.inputs.getOrNull(index) ?: return false
        val spent = PsbtUtils.spentOutput(input) ?: return false
        val scriptSig = input.scriptSig?.let { Script.write(it) } ?: ByteArray(0)
        // Only a taproot spend hashes the other spent outputs, and it fails without them
        val spentOutputs = spentOutputs(psbt).orEmpty()
        return spends(psbt, index, spent, spentOutputs, scriptSig, input.scriptWitness ?: ScriptWitness.empty)
    }

    /**
     * Whether [input] declares PSBT_IN_SIGHASH_TYPE and carries a signature that uses another
     * type. BIP-174 says of that field: "Signatures for this input must use the sighash type,
     * finalizers must fail to finalize inputs which have signatures that do not match the
     * specified sighash type". So none of its signatures count, and the finalizer refuses it.
     * An ECDSA signature names its type in its last byte, and a key-path signature in its 65th
     * (64 bytes mean SIGHASH_DEFAULT).
     */
    fun hasSignatureOfAnotherSighashType(input: Input): Boolean {
        val declared = input.sighashType ?: return false
        val partial = input.partialSigs.values.any { sig ->
            sig.isEmpty() || (sig[sig.size() - 1].toInt() and 0xff) != declared
        }
        val keyPath = input.taprootKeySignature?.let { sig ->
            runCatching { Script.sigHashType(sig) }.getOrNull() != declared
        } ?: false
        return partial || keyPath
    }

    /**
     * Whether [scriptSig] and [witness] spend [spent] as input [index] of [psbt]'s transaction.
     * The hashes never cover any input's scriptSig or witness, so the unsigned transaction serves.
     */
    private fun spends(
        psbt: Psbt,
        index: Int,
        spent: TxOut,
        spentOutputs: List<TxOut>,
        scriptSig: ByteArray,
        witness: ScriptWitness,
    ): Boolean = runCatching {
        Script.Runner(Script.Context(psbt.global.tx, index, spent.amount, spentOutputs), ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)
            .verifyScripts(scriptSig, spent.publicKeyScript.toByteArray(), witness)
    }.getOrDefault(false)

    /** The outputs every input of [psbt] spends, in order; null when any is unknown. */
    private fun spentOutputs(psbt: Psbt): List<TxOut>? = psbt.inputs.map { PsbtUtils.spentOutput(it) ?: return null }
}
