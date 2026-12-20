package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DataEntry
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
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey

/** PSBTs that spend coins of one seed at any path, on either network, for the network checks. */
internal object NetworkSpends {
    val master = DeterministicWallet.generate(
        MnemonicCode.toSeed("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), "")
    )
    val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)

    /** Someone else's seed. */
    val stranger = DeterministicWallet.generate(
        MnemonicCode.toSeed("legal winner thank year wave sausage worth useful legal winner thank yellow".split(" "), "")
    )

    fun key(path: String, seed: DeterministicWallet.ExtendedPrivateKey = master): PublicKey =
        seed.derivePrivateKey(KeyPath(path)).publicKey

    fun script(key: PublicKey, type: ScriptType): ByteVector = AddressService().createScriptPubKey(key, type)!!

    /** The transaction that funds input [index] with 100,000 sat to [output]. */
    fun funding(output: ByteVector, index: Int) = Transaction(
        2,
        listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), index.toLong()), ByteVector.empty, 0xffffffffL)),
        listOf(TxOut(Satoshi(100_000), output)),
        0
    )

    /** One input: the coin at [output], with what the PSBT says about its keys. */
    class Coin(
        val output: ByteVector,
        val claims: Map<PublicKey, KeyPathWithMaster> = emptyMap(),
        val taprootClaims: Map<XonlyPublicKey, TaprootBip32DerivationPath> = emptyMap(),
        val redeemScript: List<ScriptElt>? = null,
        val witnessScript: List<ScriptElt>? = null,
        val unknown: List<DataEntry> = emptyList(),
        val finalized: Boolean = false,
    )

    /**
     * The coin at [path] in a [type] address, declared at [declaredPath] for [declaredKey], or not at
     * all when [declaredPath] is null.
     */
    fun coin(
        path: String,
        type: ScriptType = ScriptType.P2WPKH,
        declaredPath: String? = path,
        declaredKey: PublicKey = key(path),
        output: ByteVector = script(key(path), type),
        finalized: Boolean = false,
    ): Coin = when {
        declaredPath == null -> Coin(output, finalized = finalized)
        type == ScriptType.P2TR -> Coin(
            output, finalized = finalized,
            taprootClaims = mapOf(XonlyPublicKey(declaredKey) to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath(declaredPath)))
        )
        else -> Coin(output, mapOf(declaredKey to KeyPathWithMaster(fingerprint, KeyPath(declaredPath))), finalized = finalized)
    }

    /** A PSBT that spends [coins], paying a stranger. */
    fun spend(vararg coins: Coin): Psbt {
        val fundings = coins.mapIndexed { index, coin -> funding(coin.output, index) }
        val tx = Transaction(
            2,
            fundings.map { TxIn(OutPoint(it, 0L), ByteVector.empty, 0xfffffffdL) },
            listOf(TxOut(Satoshi(90_000L * coins.size), script(key("m/84'/0'/0'/0/0", stranger), ScriptType.P2WPKH))),
            0
        )
        val inputs = coins.mapIndexed { index, coin ->
            if (coin.finalized) {
                Input.WitnessInput.FinalizedWitnessInput(
                    fundings[index].txOut[0], fundings[index], ScriptWitness(listOf(ByteVector("01"))), null,
                    emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
                )
            } else {
                Input.WitnessInput.PartiallySignedWitnessInput(
                    fundings[index].txOut[0], fundings[index], null, emptyMap(), coin.claims, coin.redeemScript, coin.witnessScript,
                    emptySet(), emptySet(), emptySet(), emptySet(), null, coin.taprootClaims, null, coin.unknown
                )
            }
        }
        return Psbt(Global(0, tx, emptyList(), emptyList()), inputs, listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())))
    }
}
