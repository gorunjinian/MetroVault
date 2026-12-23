package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.psbt.PsbtKeyResolver
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A wallet signs only with keys of its own network.
 *
 * A transaction carries no network tag, so a signature made by a testnet wallet for the same
 * seed's `m/84'/0'/…` key is valid on mainnet, while the review screen renders every address as
 * `tb1…`. Stage 1 used to derive whatever path the PSBT declared under the wallet's fingerprint;
 * the alternative-path sweep and the address lookup already kept to the wallet's coin type.
 */
class PsbtCrossNetworkSigningTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)

    private fun prevTx(script: List<ScriptElt>) = Transaction(
        2,
        listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
        listOf(TxOut(Satoshi(100_000), script)),
        0
    )

    private fun psbtSpending(prevTx: Transaction, input: Input): Psbt {
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(prevTx, 0L), ByteVector.empty, 0xfffffffdL)),
            listOf(TxOut(Satoshi(90_000), prevTx.txOut[0].publicKeyScript)),
            0
        )
        val output = Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())
        return Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), listOf(output))
    }

    /** A one-input P2WPKH spend of the key at [keyPath], declared with [declaredPath]. */
    private fun p2wpkhSpend(keyPath: String, declaredPath: String = keyPath): Psbt {
        val key = master.derivePrivateKey(KeyPath(keyPath)).publicKey
        val prevTx = prevTx(Script.pay2wpkh(key))
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], prevTx, null, emptyMap(),
            mapOf(key to KeyPathWithMaster(fingerprint, KeyPath(declaredPath))),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        return psbtSpending(prevTx, input)
    }

    /** A one-input BIP-86 key-path spend of the key at [keyPath], declared truthfully. */
    private fun p2trSpend(keyPath: String): Psbt {
        val internalKey = XonlyPublicKey(master.derivePrivateKey(KeyPath(keyPath)).publicKey)
        val outputKey = internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first
        val prevTx = prevTx(Script.pay2tr(outputKey))
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], prevTx, null, emptyMap(), emptyMap(),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null,
            mapOf(internalKey to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath(keyPath))),
            internalKey, emptyList()
        )
        return psbtSpending(prevTx, input)
    }

    private fun signatureCount(psbt: Psbt, accountPath: String, scriptType: ScriptType, isTestnet: Boolean): Int {
        val account = SeedAccount(master, accountPath)
        assertEquals("premise: the path's address type", scriptType, account.scriptType)
        assertEquals("premise: the path's network", isTestnet, account.isTestnet)
        return when (val result = PsbtSigner.signPsbt(psbt, account)) {
            is Either.Left -> 0
            is Either.Right -> result.value.psbt.inputs.sumOf { input ->
                input.partialSigs.size + (if (input.taprootKeySignature != null) 1 else 0)
            }
        }
    }

    @Test
    fun testnetWalletDoesNotSignForTheSameSeedsMainnetKey() {
        // The input is a real mainnet coin; the testnet review screen shows its address as tb1…
        val psbt = p2wpkhSpend("m/84'/0'/0'/0/0")
        assertEquals(0, signatureCount(psbt, "m/84'/1'/0'", ScriptType.P2WPKH, isTestnet = true))
    }

    @Test
    fun mainnetWalletDoesNotSignForTheSameSeedsTestnetKey() {
        val psbt = p2wpkhSpend("m/84'/1'/0'/0/0")
        assertEquals(0, signatureCount(psbt, "m/84'/0'/0'", ScriptType.P2WPKH, isTestnet = false))
    }

    @Test
    fun testnetTaprootWalletDoesNotSignForTheSameSeedsMainnetKey() {
        val psbt = p2trSpend("m/86'/0'/0'/0/0")
        assertEquals(0, signatureCount(psbt, "m/86'/1'/0'", ScriptType.P2TR, isTestnet = true))
    }

    @Test
    fun eachWalletStillSignsForItsOwnNetwork() {
        assertEquals(1, signatureCount(p2wpkhSpend("m/84'/0'/0'/0/0"), "m/84'/0'/0'", ScriptType.P2WPKH, isTestnet = false))
        assertEquals(1, signatureCount(p2wpkhSpend("m/84'/1'/0'/0/0"), "m/84'/1'/0'", ScriptType.P2WPKH, isTestnet = true))
        assertEquals(1, signatureCount(p2trSpend("m/86'/1'/0'/0/0"), "m/86'/1'/0'", ScriptType.P2TR, isTestnet = true))
    }

    @Test
    fun ourKeyDeclaredUnderTheOtherCoinTypeIsStillFoundOnTheWalletsNetwork() {
        // The coordinator rewrote the coin type of one of our mainnet keys: the declared path does
        // not derive the declared key, and the sweep over the wallet's own coin type finds it.
        val psbt = p2wpkhSpend(keyPath = "m/84'/0'/0'/0/3", declaredPath = "m/84'/1'/0'/0/3")
        assertEquals(1, signatureCount(psbt, "m/84'/0'/0'", ScriptType.P2WPKH, isTestnet = false))
    }

    @Test
    fun unmatchedOtherNetworkClaimDoesNotBlockFollowingValidClaim() {
        val goodPath = KeyPath("m/84'/0'/0'/0/0")
        val goodKey = master.derivePrivateKey(goodPath).publicKey
        val otherNetworkPath = KeyPath("m/84'/1'/0'/0/0")
        val otherNetworkKey = master.derivePrivateKey(otherNetworkPath).publicKey
        val prevTx = prevTx(Script.pay2wpkh(goodKey))
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], prevTx, null, emptyMap(),
            linkedMapOf(
                otherNetworkKey to KeyPathWithMaster(fingerprint, otherNetworkPath),
                goodKey to KeyPathWithMaster(fingerprint, goodPath),
            ),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val psbt = psbtSpending(prevTx, input)
        val resolved = PsbtKeyResolver(psbt, SeedAccount(master, "m/84'/0'/0'")).declared(input)
        assertNotNull(resolved)
        assertEquals(goodPath, resolved?.path)
    }

    @Test
    fun seedAccountFormatIsNullForMultisigBip48Paths() {
        assertNull(SeedAccount(master, "m/48'/0'/0'/2'").format)
        assertNull(SeedAccount(master, "m/48'/1'/0'/1'").format)
        assertEquals(AddressFormat.NATIVE_SEGWIT, SeedAccount(master, "m/84'/0'/0'").format)
    }
}
