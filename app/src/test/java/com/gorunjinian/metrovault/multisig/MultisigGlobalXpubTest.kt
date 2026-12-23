package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.ExtendedPublicKeyWithMaster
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
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The multisig gate's check of PSBT_GLOBAL_XPUB: an entry that names a registered cosigner's
 * fingerprint and account path must hold the key the registered descriptor lists for it.
 */
class MultisigGlobalXpubTest {

    private val validator = MultisigChangeValidator(MultisigAddressService())
    private val accountPath = KeyPath("m/48'/0'/0'/2'")

    private class Signer(words: String, accountPath: KeyPath) {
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

    private val a = Signer("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", accountPath)
    private val b = Signer("legal winner thank year wave sausage worth useful legal winner thank yellow", accountPath)
    private val attacker = Signer("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong", accountPath)

    private val config = MultisigConfig(
        m = 2,
        n = 2,
        cosigners = listOf(a.cosignerInfo(), b.cosignerInfo()),
        localKeyFingerprints = emptyList(),
        scriptType = MultisigScriptType.P2WSH,
        rawDescriptor = ""
    )

    /** [owner]'s account xpub announced under [fingerprint]. */
    private fun globalXpub(fingerprint: Long, owner: Signer, account: DeterministicWallet.ExtendedPublicKey = owner.account) =
        ExtendedPublicKeyWithMaster(DeterministicWallet.xpub.toLong(), fingerprint, account)

    private fun changeScript(signers: List<Signer>): List<ScriptElt> =
        Script.pay2wsh(Script.createMultiSigMofN(2, signers.map { it.key(1, 5) }.sortedBy { it.value.toHex() }))

    private val honestChange = changeScript(listOf(a, b)) to
        listOf(a, b).associate { it.key(1, 5) to KeyPathWithMaster(it.fingerprint, accountPath.append(listOf(1L, 5L))) }

    private val payment = Script.pay2wpkh(attacker.key(0, 0)) to emptyMap<PublicKey, KeyPathWithMaster>()

    /** The PSBT as the coordinator writes it. */
    private fun written(
        xpubs: List<ExtendedPublicKeyWithMaster>,
        outputs: List<Pair<List<ScriptElt>, Map<PublicKey, KeyPathWithMaster>>> = listOf(payment, honestChange),
    ): ByteArray {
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
            Global(0, tx, xpubs, emptyList()),
            listOf(input),
            outputs.map { (_, claims) -> Output.WitnessOutput(null, null, claims, null, emptyMap(), emptyList()) }
        )
        return Psbt.write(psbt).toByteArray()
    }

    /** The PSBT written and read back, as the app receives it. */
    private fun psbt(
        xpubs: List<ExtendedPublicKeyWithMaster>,
        outputs: List<Pair<List<ScriptElt>, Map<PublicKey, KeyPathWithMaster>>> = listOf(payment, honestChange),
    ): Psbt {
        val read = Psbt.read(written(xpubs, outputs))
        assertTrue("premise: the PSBT decodes: $read", read is Either.Right)
        return (read as Either.Right).value.also {
            assertEquals("premise: the xpubs survive decoding", xpubs.size, it.global.extendedPublicKeys.size)
        }
    }

    @Test
    fun theRegisteredCosignersOwnXpubsPass() {
        val xpubs = listOf(globalXpub(a.fingerprint, a), globalXpub(b.fingerprint, b))
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(psbt(xpubs), config))
    }

    @Test
    fun anotherKeyUnderACosignersFingerprintAndPathIsRefused() {
        // Honest outputs: only the announced key for cosigner B is wrong
        val xpubs = listOf(globalXpub(a.fingerprint, a), globalXpub(b.fingerprint, attacker))
        assertEquals(
            MultisigChangeValidator.Result.GlobalXpubMismatch(Descriptor.formatFingerprint(b.fingerprint)),
            validator.validate(psbt(xpubs), config)
        )
    }

    @Test
    fun aDeceptiveChangeOutputIsStillReportedFirst() {
        val swapped = changeScript(listOf(a, attacker)) to mapOf(
            a.key(1, 5) to KeyPathWithMaster(a.fingerprint, accountPath.append(listOf(1L, 5L))),
            attacker.key(1, 5) to KeyPathWithMaster(b.fingerprint, accountPath.append(listOf(1L, 5L))),
        )
        val xpubs = listOf(globalXpub(a.fingerprint, a), globalXpub(b.fingerprint, attacker))
        assertEquals(MultisigChangeValidator.Result.Mismatch(1), validator.validate(psbt(xpubs, listOf(payment, swapped)), config))
    }

    @Test
    fun keysAtOtherPathsOrOfOtherFingerprintsAreNotCompared() {
        // Another account of cosigner B's seed, as a PSBT that also spends from another wallet
        // B is part of would list it, and a key of a master that is no cosigner
        val otherAccountPath = KeyPath("m/48'/0'/1'/2'")
        val bOtherAccount = b.master.derivePrivateKey(otherAccountPath).extendedPublicKey
        val xpubs = listOf(
            globalXpub(a.fingerprint, a),
            globalXpub(b.fingerprint, b),
            globalXpub(b.fingerprint, b, bOtherAccount),
            globalXpub(attacker.fingerprint, attacker),
        )
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(psbt(xpubs), config))
    }

    @Test
    fun aKeyThatDiffersOnlyInItsChainCodeIsRefused() {
        val otherChainCode = b.account.copy(chaincode = attacker.account.chaincode)
        assertEquals(
            MultisigChangeValidator.Result.GlobalXpubMismatch(Descriptor.formatFingerprint(b.fingerprint)),
            validator.validate(psbt(listOf(globalXpub(b.fingerprint, b, otherChainCode))), config)
        )
    }

    @Test
    fun theRegisteredKeyPassesWhateverItsVersionAndParentBytes() {
        // Coordinators fill these in on their own; they don't change what the key derives
        val sameKey = b.account.copy(parent = 0L)
        val xpubs = listOf(ExtendedPublicKeyWithMaster(DeterministicWallet.Zpub.toLong(), b.fingerprint, sameKey))
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(psbt(xpubs), config))
    }

    @Test
    fun aKeyOfUnknownOriginAsElectrumWritesItPasses() {
        // Under the key's own fingerprint at path m, with depth, parent and child number zeroed. It
        // decodes, so the registered cosigners' entries beside it are still compared
        val atPathM = DeterministicWallet.ExtendedPublicKey(
            b.account.publickeybytes, b.account.chaincode, 0, KeyPath(emptyList<Long>()), 0L
        )
        val unknownOrigin = globalXpub(BitcoinUtils.computeFingerprintLong(b.account.publicKey), b, atPathM)
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(psbt(listOf(globalXpub(a.fingerprint, a), unknownOrigin)), config))
        assertEquals(
            MultisigChangeValidator.Result.GlobalXpubMismatch(Descriptor.formatFingerprint(a.fingerprint)),
            validator.validate(psbt(listOf(unknownOrigin, globalXpub(a.fingerprint, attacker))), config)
        )
    }

    /** [bytes] with the depth byte of the announced key whose chain code is [chaincode] off by one. */
    private fun withDepthOffByOne(bytes: ByteArray, chaincode: ByteVector32): ByteArray {
        val chaincodeAt = (0..bytes.size - 32).first { bytes.copyOfRange(it, it + 32).contentEquals(chaincode.toByteArray()) }
        // Depth, parent fingerprint (4) and child number (4) come before the chain code
        return bytes.copyOf().also { it[chaincodeAt - 9] = (it[chaincodeAt - 9] + 1).toByte() }
    }

    @Test
    fun aPsbtWithAMalformedEntryIsReadWithoutItsGlobalXpubsAndPasses() {
        // Honest coordinators write such entries, so they can't be refused, and nothing is left to
        // compare. That gives an attacker nothing: the entry could simply have been left out
        val bytes = withDepthOffByOne(
            written(listOf(globalXpub(a.fingerprint, a), globalXpub(b.fingerprint, attacker))),
            attacker.account.chaincode
        )
        assertTrue("premise: vaultovich rejects the PSBT", Psbt.read(bytes) is Either.Left)
        val read = PsbtUtils.readPsbt(bytes)!!
        assertTrue(read.global.extendedPublicKeys.isEmpty())
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(read, config))
    }
}
