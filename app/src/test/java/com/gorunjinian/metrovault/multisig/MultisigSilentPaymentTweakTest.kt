package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_1
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptTree
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `PSBT_IN_SP_TWEAK` marks a spend of a received silent payment, which only a silent-payment wallet
 * signs, with its own spend key. A single-sig wallet of another kind refuses a PSBT that carries it.
 * A multisig wallet must too: vaultovich signs such an input with whatever key the PSBT's derivation
 * entry resolves to, plus the tweak, so the coordinator would choose the key that signs. With the
 * tweak of a script tree, that is the key path of an output the wallet otherwise refuses to sign.
 */
class MultisigSilentPaymentTweakTest {

    private val validator = MultisigChangeValidator(MultisigAddressService())
    private val accountPath = KeyPath("m/48'/0'/0'/2'")

    private inner class Signer(words: String) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
        val account = master.derivePrivateKey(accountPath).extendedPublicKey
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

    /** Cosigner a's key at 0/[index] of its multisig account. */
    private fun keyAt(index: Long): Pair<KeyPath, PrivateKey> {
        val path = accountPath.append(listOf(0L, index))
        return path to a.master.derivePrivateKey(path).privateKey
    }

    /** One taproot input paying [outputKey], declared as [internal] at [path], with [tweak] if any. */
    private fun psbt(internal: XonlyPublicKey, path: KeyPath, outputKey: XonlyPublicKey, tweak: ByteVector?): Psbt {
        val spent = TxOut(Satoshi(80_000), Script.pay2tr(outputKey))
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            spent, null, null, emptyMap(), emptyMap(), null, null, emptySet(), emptySet(), emptySet(), emptySet(), null,
            mapOf(internal to TaprootBip32DerivationPath(emptyList(), a.fingerprint, path)), internal,
            listOfNotNull(tweak?.let { DataEntry(ByteVector("20"), it) })
        )
        val payee = TxOut(Satoshi(70_000), Script.pay2tr(coordinator.account.derivePublicKey(listOf(0L, 0L)).publicKey.xOnly()))
        val tx = Transaction(2, listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffdL)), listOf(payee), 0)
        return Psbt(
            Global(2, tx, emptyList(), emptyList(), fallbackLocktime = 0L),
            listOf(input),
            listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()))
        )
    }

    private fun assertRefusedAsSilentPaymentTweak(label: String, psbt: Psbt) =
        assertEquals(label, MultisigChangeValidator.Result.SilentPaymentTweak(0), validator.validate(psbt, config))

    @Test
    fun anInputCarryingACoordinatorsTweakIsRefused() {
        // Output key (k + t)·G, derivation entry for k, PSBT_IN_SP_TWEAK = t
        val (path, k) = keyAt(0)
        val t = ByteVector32("07".repeat(32))
        val outputKey = (k + PrivateKey(t)).xOnlyPublicKey()
        assertRefusedAsSilentPaymentTweak("k + t", psbt(k.xOnlyPublicKey(), path, outputKey, t))
    }

    @Test
    fun theTweakOfAScriptTreeIsRefused() {
        // t = TapTweak(P || root) for an even-Y internal key P: the key path of a script-tree output
        val (path, k) = (0L..40L).map { keyAt(it) }.first { it.second.publicKey().isEven() }
        val tree = ScriptTree.Leaf(listOf(OP_1))
        val internal = k.xOnlyPublicKey()
        val t = internal.tweak(Crypto.TaprootTweak.ScriptTweak(tree))
        val outputKey = Script.pay2trOutputKey(Script.pay2tr(internal, tree))!!
        assertRefusedAsSilentPaymentTweak("script tree", psbt(internal, path, outputKey, t))
    }

    @Test
    fun aTweakFieldThatDoesNotParseIsRefusedToo() {
        val (path, k) = keyAt(0)
        assertRefusedAsSilentPaymentTweak("31 bytes", psbt(k.xOnlyPublicKey(), path, k.xOnlyPublicKey(), ByteVector(ByteArray(31) { 7 })))
    }

    @Test
    fun withoutTheTweakFieldTheGateLeavesTheInputToTheSigner() {
        // The signer then refuses the script tree on its own; the gate is only about the field
        val (path, k) = keyAt(0)
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(psbt(k.xOnlyPublicKey(), path, k.xOnlyPublicKey(), null), config))
    }
}
