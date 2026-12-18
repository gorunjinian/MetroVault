package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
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
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptTree
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A multisig wallet signs only its own inputs.
 *
 * The signer derives whatever path an input declares under a key's fingerprint, and also matches
 * inputs by address, so a seed shared with other wallets used to sign their inputs from inside the
 * multisig: a single-sig input there needs no other cosigner, while the user reads their signature
 * as one of `m`. The gate refuses an input that names a key this phone signs with but doesn't
 * spend from the registered wallet; [MultisigChangeValidator.signedForeignInput] checks what
 * signing actually produced, for inputs that name no key.
 */
class MultisigForeignInputTest {

    private val validator = MultisigChangeValidator(MultisigAddressService())
    private val multisigAccount = KeyPath("m/48'/0'/0'/2'")

    private inner class Signer(words: String) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
        fun key(path: KeyPath): PublicKey = master.derivePrivateKey(path).publicKey
        fun cosignerInfo(isLocal: Boolean = false, isExternal: Boolean = false) = CosignerInfo(
            xpub = DeterministicWallet.encode(master.derivePrivateKey(multisigAccount).extendedPublicKey, DeterministicWallet.xpub),
            fingerprint = Descriptor.formatFingerprint(fingerprint),
            derivationPath = "48h/0h/0h/2h",
            isLocal = isLocal,
            isExternal = isExternal
        )
    }

    /** The key on this phone */
    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
    /** The other cosigner, held elsewhere */
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow")
    private val stranger = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")

    private fun config(cosigners: List<CosignerInfo> = listOf(a.cosignerInfo(isLocal = true), b.cosignerInfo())) =
        MultisigConfig(
            m = 2,
            n = 2,
            cosigners = cosigners,
            localKeyFingerprints = emptyList(),
            scriptType = MultisigScriptType.P2WSH,
            rawDescriptor = ""
        )

    // Each previous transaction pays a distinct script, so every input has its own outpoint
    private fun prevTx(script: List<ScriptElt>) = Transaction(
        2,
        listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
        listOf(TxOut(Satoshi(100_000), script)),
        0
    )

    private fun witnessInput(
        script: List<ScriptElt>,
        claims: Map<PublicKey, KeyPathWithMaster> = emptyMap(),
        witnessScript: List<ScriptElt>? = null,
        taprootClaims: Map<XonlyPublicKey, TaprootBip32DerivationPath> = emptyMap(),
        internalKey: XonlyPublicKey? = null,
        partialSigs: Map<PublicKey, ByteVector> = emptyMap(),
    ): Pair<Transaction, Input> {
        val prev = prevTx(script)
        return prev to Input.WitnessInput.PartiallySignedWitnessInput(
            prev.txOut[0], prev, null, partialSigs, claims, null, witnessScript,
            emptySet(), emptySet(), emptySet(), emptySet(), null, taprootClaims, internalKey, emptyList()
        )
    }

    /** An input of the registered 2-of-2, claimed for [signers] at `branch/index` under [account]. */
    private fun multisigInput(
        branch: Long,
        index: Long,
        account: KeyPath = multisigAccount,
        signers: List<Signer> = listOf(a, b),
        claimed: List<Signer> = listOf(a, b),
    ): Pair<Transaction, Input> {
        val path = account.append(listOf(branch, index))
        val keys = signers.map { it.key(path) }.sortedBy { it.value.toHex() }
        val witnessScript = Script.createMultiSigMofN(2, keys)
        val claims = claimed.associate { it.key(path) to KeyPathWithMaster(it.fingerprint, path) }
        return witnessInput(Script.pay2wsh(witnessScript), claims, witnessScript)
    }

    /** A P2WPKH input of [signer]'s key at [path], claimed truthfully unless [claimed] is false. */
    private fun singleSigInput(signer: Signer, path: String, claimed: Boolean = true): Pair<Transaction, Input> {
        val key = signer.key(KeyPath(path))
        val claims = if (claimed) mapOf(key to KeyPathWithMaster(signer.fingerprint, KeyPath(path))) else emptyMap()
        return witnessInput(Script.pay2wpkh(key), claims)
    }

    private fun taprootInput(signer: Signer, path: String): Pair<Transaction, Input> {
        val internal = XonlyPublicKey(signer.key(KeyPath(path)))
        return witnessInput(
            Script.pay2tr(internal, null as ScriptTree?),
            taprootClaims = mapOf(internal to TaprootBip32DerivationPath(emptyList(), signer.fingerprint, KeyPath(path))),
            internalKey = internal
        )
    }

    private fun psbt(vararg inputs: Pair<Transaction, Input>): Psbt {
        val total = inputs.sumOf { (prev, _) -> prev.txOut[0].amount.toLong() }
        val tx = Transaction(
            2,
            inputs.map { (prev, _) -> TxIn(OutPoint(prev, 0L), ByteVector.empty, 0xfffffffdL) },
            listOf(TxOut(Satoshi(total - 1_000), Script.pay2wpkh(stranger.key(KeyPath("m/84'/0'/0'/0/0"))))),
            0
        )
        return Psbt(
            Global(0, tx, emptyList(), emptyList()),
            inputs.map { it.second },
            listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()))
        )
    }

    private fun foreign(index: Int) = MultisigChangeValidator.Result.ForeignInput(index)

    @Test
    fun theWalletsOwnInputsPass() {
        val spend = psbt(multisigInput(0, 3), multisigInput(1, 7))
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend, config()))
    }

    @Test
    fun aSingleSigInputOfTheSameSeedIsRefused() {
        val spend = psbt(multisigInput(0, 3), singleSigInput(a, "m/84'/0'/0'/0/0"))
        assertEquals(foreign(1), validator.validate(spend, config()))
    }

    @Test
    fun aTaprootInputOfTheSameSeedIsRefused() {
        val spend = psbt(taprootInput(a, "m/86'/0'/0'/0/0"), multisigInput(0, 3))
        assertEquals(foreign(0), validator.validate(spend, config()))
    }

    @Test
    fun anotherMultisigOfTheSameSeedIsRefused() {
        // The same two seeds at another account: a valid 2-of-2, but not the registered one
        val spend = psbt(multisigInput(0, 3), multisigInput(0, 3, account = KeyPath("m/48'/0'/5'/2'")))
        assertEquals(foreign(1), validator.validate(spend, config()))
    }

    @Test
    fun aScriptWithAStrangersKeyAtOurPathIsRefused() {
        // Our key and path, but a 2-of-2 the stranger holds the other key of
        val spend = psbt(multisigInput(0, 3, signers = listOf(a, stranger), claimed = listOf(a)))
        assertEquals(foreign(0), validator.validate(spend, config()))
    }

    @Test
    fun cosignersClaimedAtDifferentIndicesAreRefused() {
        val path3 = multisigAccount.append(listOf(0L, 3L))
        val path4 = multisigAccount.append(listOf(0L, 4L))
        val witnessScript = Script.createMultiSigMofN(2, listOf(a.key(path3), b.key(path3)).sortedBy { it.value.toHex() })
        val claims = mapOf(
            a.key(path3) to KeyPathWithMaster(a.fingerprint, path3),
            b.key(path4) to KeyPathWithMaster(b.fingerprint, path4)
        )
        val spend = psbt(witnessInput(Script.pay2wsh(witnessScript), claims, witnessScript))
        assertEquals(foreign(0), validator.validate(spend, config()))
    }

    @Test
    fun inputsNamingNoKeyThisPhoneSignsWithAreLeftAlone() {
        // Another party's input in a joint transaction, and one of the remote cosigner's own
        // wallets: neither is ever signed here
        val spend = psbt(
            multisigInput(0, 3),
            singleSigInput(stranger, "m/84'/0'/0'/0/1"),
            singleSigInput(b, "m/84'/0'/0'/0/0")
        )
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend, config()))
    }

    @Test
    fun aCosignerSeedScannedToSignCountsAsOurs() {
        val external = config(listOf(a.cosignerInfo(isExternal = true), b.cosignerInfo()))
        val spend = psbt(multisigInput(0, 3), singleSigInput(a, "m/84'/0'/0'/0/0"))
        assertEquals(foreign(1), validator.validate(spend, external))
    }

    @Test
    fun anUnreadableDescriptorFailsClosedForInputsNamingOurKey() {
        val broken = config(listOf(a.cosignerInfo(isLocal = true), b.cosignerInfo().copy(xpub = "not-an-xpub")))
        assertEquals(foreign(0), validator.validate(psbt(multisigInput(0, 3)), broken))
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(psbt(singleSigInput(stranger, "m/84'/0'/0'/0/1")), broken))
    }

    /** Signs [psbt] with [a]'s seed, as a signing session on the account at [accountPath] does. */
    private fun signAs(accountPath: String, psbt: Psbt, scriptType: ScriptType): Psbt {
        val result = PsbtSigner.signParsedPsbt(
            psbt, a.master, a.master.derivePrivateKey(KeyPath(accountPath)), scriptType, false, KeyPath(accountPath)
        )
        assertTrue("expected signatures, got $result", result is Either.Right)
        return (result as Either.Right).value.psbt
    }

    @Test
    fun aSignatureOnAnInputThatNamesNoKeyIsCaughtAfterSigning() {
        // Our key signs at its cosigner path, and its address lookup there covers single-key
        // addresses. It finds a P2WPKH input paid to one of them even with the input's derivation
        // entry stripped, so the gate can't see it
        val spend = psbt(multisigInput(0, 3), singleSigInput(a, "m/48'/0'/0'/2'/0/2", claimed = false))
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend, config()))

        val signed = signAs("m/48'/0'/0'/2'", spend, ScriptType.P2WPKH)
        assertEquals(1, signed.inputs[1].partialSigs.size)
        assertEquals(1, validator.signedForeignInput(spend, signed, config()))
    }

    @Test
    fun signaturesOnlyOnTheWalletsInputsAreKept() {
        // The remote cosigner already signed; that signature is not ours and is not new
        val (prev, input) = multisigInput(0, 3)
        val path = multisigAccount.append(listOf(0L, 3L))
        val alreadySigned = prev to (input as Input.WitnessInput.PartiallySignedWitnessInput)
            .copy(partialSigs = mapOf(b.key(path) to ByteVector("3044")))
        val spend = psbt(alreadySigned, singleSigInput(stranger, "m/84'/0'/0'/0/1"))

        val signed = signAs("m/48'/0'/0'/2'", spend, ScriptType.P2WPKH)
        assertEquals(2, signed.inputs[0].partialSigs.size)
        assertNull(validator.signedForeignInput(spend, signed, config()))
    }
}
