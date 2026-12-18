package com.gorunjinian.metrovault.file

import com.gorunjinian.metrovault.core.file.PickedDocument
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bip322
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
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.byteVector
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

internal const val STORAGE = "com.android.externalstorage.documents"

/** A document held in memory, counting how often it is opened and deleted. */
internal class FakeDocument(
    var content: ByteArray? = ByteArray(0),
    override val scheme: String? = "content",
    override val authority: String? = STORAGE,
    /** What [name] gives: a name, null for none, or a thrown exception. */
    private val nameGiven: () -> String? = { null },
    /** Stands in for [overwrite] to fail in some way; the default writes everything. */
    private val onWrite: FakeDocument.(ByteArray) -> Unit = { this.content = it.copyOf() }
) : PickedDocument {
    var opened = 0
    var written = 0
    var deleted = false
    var named = 0

    override fun open(): InputStream {
        opened++
        return ByteArrayInputStream(content ?: throw FileNotFoundException())
    }

    override fun overwrite(bytes: ByteArray) {
        written++
        onWrite(bytes)
    }

    override fun delete() {
        deleted = true
        content = null
    }

    override fun name(): String? {
        named++
        return nameGiven()
    }
}

/** A stream that never ends. [read] counts what was taken from it. */
internal class EndlessStream : InputStream() {
    var read = 0L
    override fun read(): Int = 0.also { read++ }
    override fun read(b: ByteArray, off: Int, len: Int): Int = len.also { read += it }
}

internal fun failing(message: String = "EIO"): Nothing = throw IOException(message)

internal object PsbtFixtures {
    const val WORDS = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val master = DeterministicWallet.generate(MnemonicCode.toSeed(WORDS.split(" "), ""))
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private fun key(path: String) = master.derivePrivateKey(KeyPath(path))

    private val output = Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())

    /** The spend of [spend], with no signatures. */
    val transaction: Transaction
    val spend: ByteArray
    val message: ByteArray

    init {
        val inputKey = key("m/84'/1'/0'/0/0")
        val coin = TxOut(Satoshi(50_000), Script.pay2wpkh(inputKey.publicKey))
        val previous = Transaction(
            2, listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)), listOf(coin), 0
        )
        transaction = Transaction(
            2,
            listOf(TxIn(OutPoint(previous, 0L), ByteVector.empty, 0xfffffffeL)),
            listOf(TxOut(Satoshi(49_000), Script.pay2wpkh(key("m/84'/1'/0'/1/0").publicKey))),
            0
        )
        spend = write(transaction, emptyList(), input(coin, previous, inputKey.publicKey, "m/84'/1'/0'/0/0"))

        val signer = key("m/84'/0'/0'/0/0").publicKey
        val toSpend = Bip322.toSpend(Script.write(Script.pay2wpkh(signer)).byteVector(), "Hello World")
        val entry = DataEntry(
            ByteVector(byteArrayOf(Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE)), ByteVector("Hello World".encodeToByteArray())
        )
        message = write(Bip322.toSign(toSpend), listOf(entry), input(toSpend.txOut[0], null, signer, "m/84'/0'/0'/0/0"))
    }

    private fun input(coin: TxOut, previous: Transaction?, key: com.gorunjinian.vaultovich.PublicKey, path: String) =
        Input.WitnessInput.PartiallySignedWitnessInput(
            coin, previous, if (previous == null) SigHash.SIGHASH_ALL else null, emptyMap(),
            mapOf(key to KeyPathWithMaster(fingerprint, KeyPath(path))),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )

    private fun write(tx: Transaction, unknown: List<DataEntry>, input: Input) =
        Psbt.write(Psbt(Global(0, tx, emptyList(), unknown), listOf(input), listOf(output))).toByteArray()
}
