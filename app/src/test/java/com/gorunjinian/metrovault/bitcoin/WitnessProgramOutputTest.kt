package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputDestination
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionDecoder
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtOutputClassifier
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.feature.transaction.components.OutputWithType
import com.gorunjinian.metrovault.feature.transaction.components.sendingTotal
import com.gorunjinian.vaultovich.BlockHash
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
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.SingleSigAccount
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import com.gorunjinian.vaultovich.verifyOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A witness program is decided by its bytes, as BIP-141 defines it: `OP_0` or `OP_1`..`OP_16`,
 * then one direct push of 2 to 40 bytes, and nothing else. Each has its BIP-173/BIP-350 address,
 * including versions and lengths no soft fork defines yet, which BIP-350 has wallets accept as
 * recipients: those are shown with their address and signed, and are never the wallet's own. A
 * version 0 program that is not 20 or 32 bytes long has no address and can never be spent
 * (BIP-141), so it is refused. A script that is not exactly a witness program never gets one's
 * address. Addresses are BIP-350's test vectors where it has one.
 */
class WitnessProgramOutputTest {

    private val mainnet = BitcoinUtils.getChainHash(false)
    private val testnet = BitcoinUtils.getChainHash(true)

    private fun networkOf(address: String) = if (address.lowercase().startsWith("bc1")) mainnet else testnet
    private fun bytes(hex: String) = ByteVector(hex).toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun shown(script: ByteArray, chainHash: BlockHash = mainnet) =
        PsbtUtils.extractAddressFromOutput(TxOut(Satoshi(1), script), chainHash)

    /** BIP-350's valid segwit addresses and their scripts ("Test vectors for v0-v16 native segregated witness addresses"). */
    private val bip350Valid = listOf(
        "BC1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KV8F3T4" to "0014751e76e8199196d454941c45d1b3a323f1433bd6",
        "tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3q0sl5k7" to "00201863143c14c5166804bd19203356da136c985678cd4d27a1b8c6329604903262",
        "bc1pw508d6qejxtdg4y5r3zarvary0c5xw7kw508d6qejxtdg4y5r3zarvary0c5xw7kt5nd6y" to "5128751e76e8199196d454941c45d1b3a323f1433bd6751e76e8199196d454941c45d1b3a323f1433bd6",
        "BC1SW50QGDZ25J" to "6002751e",
        "bc1zw508d6qejxtdg4y5r3zarvaryvaxxpcs" to "5210751e76e8199196d454941c45d1b3a323",
        "tb1qqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesrxh6hy" to "0020000000c4a5cad46221b2a187905e5266362b99d5e91c6ce24d165dab93e86433",
        "tb1pqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesf3hn0c" to "5120000000c4a5cad46221b2a187905e5266362b99d5e91c6ce24d165dab93e86433",
        "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0" to "512079be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
    )

    /** BIP-350's invalid segwit addresses. */
    private val bip350Invalid = listOf(
        "tc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq5zuyut", // Invalid human-readable part
        "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqh2y7hd", // Invalid checksum (Bech32 instead of Bech32m)
        "tb1z0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqglt7rf", // Invalid checksum (Bech32 instead of Bech32m)
        "BC1S0XLXVLHEMJA6C4DQV22UAPCTQUPFHLXM9H8Z3K2E72Q4K9HCZ7VQ54WELL", // Invalid checksum (Bech32 instead of Bech32m)
        "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kemeawh", // Invalid checksum (Bech32m instead of Bech32)
        "tb1q0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq24jc47", // Invalid checksum (Bech32m instead of Bech32)
        "bc1p38j9r5y49hruaue7wxjce0updqjuyyx0kh56v8s25huc6995vvpql3jow4", // Invalid character in checksum
        "BC130XLXVLHEMJA6C4DQV22UAPCTQUPFHLXM9H8Z3K2E72Q4K9HCZ7VQ7ZWS8R", // Invalid witness version
        "bc1pw5dgrnzv", // Invalid program length (1 byte)
        "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7v8n0nx0muaewav253zgeav", // Invalid program length (41 bytes)
        "BC1QR508D6QEJXTDG4Y5R3ZARVARYV98GJ9P", // Invalid program length for witness version 0 (per BIP141)
        "tb1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq47Zagq", // Mixed case
        "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7v07qwwzcrf", // zero padding of more than 4 bits
        "tb1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vpggkg4j", // Non-zero padding in 8-to-5 conversion
        "bc1gmk9yu", // Empty data section
    )

    /**
     * Witness programs of versions and lengths no soft fork defines. The first two are BIP-350
     * vectors; the other two were computed with a BIP-350 encoder that reproduces all of them.
     */
    private val undefined = listOf(
        "bc1pw508d6qejxtdg4y5r3zarvary0c5xw7kw508d6qejxtdg4y5r3zarvary0c5xw7kt5nd6y" to
            "5128751e76e8199196d454941c45d1b3a323f1433bd6751e76e8199196d454941c45d1b3a323f1433bd6", // v1, 40 bytes
        "bc1sw50qgdz25j" to "6002751e", // v16, 2 bytes
        "bc1pw508d6qejxtdg4y5r3zarvary0c5xw7kj9wkru" to "5114751e76e8199196d454941c45d1b3a323f1433bd6", // v1, 20 bytes
        "bc1zpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyys9r6a40" to "5220" + "09".repeat(32), // v2, 32 bytes
    )
    private val v1Of40 = bytes(undefined[0].second)
    private val v16Of2 = bytes(undefined[1].second)

    /** [script] with the direct push of its program written with OP_PUSHDATA1. */
    private fun widened(script: ByteArray) = byteArrayOf(script[0], 0x4c) + script.copyOfRange(1, script.size)

    @Test
    fun everyBip350AddressIsShownForItsScript() {
        for ((address, script) in bip350Valid) {
            assertEquals(script, address.lowercase(), shown(bytes(script), networkOf(address)))
        }
    }

    @Test
    fun everyBip350AddressReadsBackToItsScriptOnItsNetworkOnly() {
        for ((address, script) in bip350Valid) {
            assertEquals(address, ByteVector(script), OutputScripts.scriptOf(address, networkOf(address)))
            assertNull(address, OutputScripts.scriptOf(address, if (networkOf(address) == mainnet) testnet else mainnet))
        }
        for (address in bip350Invalid) {
            assertNull(address, OutputScripts.scriptOf(address, mainnet))
            assertNull(address, OutputScripts.scriptOf(address, testnet))
        }
    }

    @Test
    fun undefinedWitnessProgramsAreShownWithTheirAddress() {
        for ((address, script) in undefined) {
            assertEquals(script, address, shown(bytes(script)))
            assertEquals(script, address, OutputScripts.addressOf(ByteVector(script), mainnet))
        }
    }

    @Test
    fun undefinedWitnessProgramsAreSigned() {
        for ((address, script) in undefined) {
            val result = sign(signingPsbt(payee, change, bytes(script)))
            assertTrue("$address: $result", result is Either.Right)
            assertTrue(address, (result as Either.Right).value.psbt.inputs[0].partialSigs.isNotEmpty())
        }
    }

    @Test
    fun aVersion0ProgramThatIsNot20Or32BytesIsRefused() {
        for (length in listOf(2, 16, 25, 40)) {
            val script = byteArrayOf(0x00, length.toByte()) + ByteArray(length) { 5 }
            assertEquals("$length bytes", "Non-standard script: ${script.hex()}", shown(script))
            assertEquals(
                "$length bytes",
                "output #1 pays a version 0 witness program of the wrong length, which no one can ever spend",
                (refusals(signingPsbt(payee, script)).single() as InputSigningRefusal.Other).reason
            )
        }
    }

    @Test
    fun aWitnessProgramWithAWiderPushIsStillRefused() {
        for ((label, script) in listOf("v1, 40 bytes" to widened(v1Of40), "v16, 2 bytes" to widened(v16Of2))) {
            assertEquals(label, "Non-standard script: ${script.hex()}", shown(script))
            assertEquals(
                label,
                "output #1 pays a script that looks like an address but is not one",
                (refusals(signingPsbt(payee, script)).single() as InputSigningRefusal.Other).reason
            )
        }
    }

    @Test
    fun aScriptThatIsNotExactlyAWitnessProgramHasNoAddress() {
        val p2tr = bytes(bip350Valid.last().second)
        for ((label, script) in listOf(
            "v1, 40 bytes, OP_PUSHDATA1" to widened(v1Of40),
            "v16, 2 bytes, OP_PUSHDATA1" to widened(v16Of2),
            "v1, 40 bytes, and a trailing byte" to v1Of40 + byteArrayOf(0x00),
            "v16, 2 bytes, and a trailing byte" to v16Of2 + byteArrayOf(0x51),
            "P2TR and a trailing byte" to p2tr + byteArrayOf(0x51),
            "OP_1NEGATE version, 2 bytes" to byteArrayOf(0x4f) + v16Of2.copyOfRange(1, v16Of2.size),
            "OP_1NEGATE version, 32 bytes" to byteArrayOf(0x4f) + p2tr.copyOfRange(1, p2tr.size),
        )) {
            val asShown = shown(script)
            assertTrue(
                "$label: shown as '$asShown'",
                asShown == "Unknown" || asShown == "Non-standard script: ${script.hex()}"
            )
            assertNull(label, OutputScripts.addressOf(ByteVector(script), mainnet))
        }
    }

    // ========== Never the wallet's own ==========

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val accountPath = KeyPath("m/84'/0'/0'")
    private val accountKey = master.derivePrivateKey(accountPath)
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private val account = SingleSigAccount(fingerprint, accountPath, accountKey.extendedPublicKey, ScriptType.P2WPKH)
    private val addressService = AddressService()
    private val payee = Script.write(Script.pay2wpkh(DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey))

    private fun key(branch: Long, index: Long) = master.derivePrivateKey(accountPath.append(listOf(branch, index)))
    private val change = Script.write(Script.pay2wpkh(key(1, 0).publicKey))
    private val changeHash = change.copyOfRange(2, 22)

    /** Scripts made from the wallet's change key hash, and the undefined programs: none is the wallet's. */
    private val notTheWallets = listOf(
        "v1, 40 bytes" to v1Of40,
        "v16, 2 bytes" to v16Of2,
        "v1 with the change key's hash" to byteArrayOf(0x51, 0x14) + changeHash,
        "v16 with the change key's hash" to byteArrayOf(0x60, 0x14) + changeHash,
        "v0 with the change key's hash and a byte (21 bytes)" to byteArrayOf(0x00, 0x15) + changeHash + byteArrayOf(0x00),
        "the change script and a trailing byte" to change + byteArrayOf(0x00),
        "the change key's hash under OP_1NEGATE" to byteArrayOf(0x4f, 0x14) + changeHash,
    )

    private val prevTx = Transaction(
        2,
        listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
        listOf(TxOut(Satoshi(100_000), Script.pay2wpkh(key(0, 0).publicKey))),
        0
    )

    /** One input of the wallet's, 100,000 sat; the first output gets 10,000 sat and each other 1,000. */
    private fun signingPsbt(vararg scripts: ByteArray): Psbt {
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], prevTx, null, emptyMap(),
            mapOf(key(0, 0).publicKey to KeyPathWithMaster(fingerprint, accountPath.append(listOf(0L, 0L)))),
            null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val txOuts = scripts.mapIndexed { i, script -> TxOut(Satoshi(if (i == 0) 10_000L else 1_000L), script) }
        val tx = Transaction(2, listOf(TxIn(OutPoint(prevTx, 0L), ByteVector.empty, 0xfffffffdL)), txOuts, 0)
        val outputs = txOuts.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        return Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), outputs)
    }

    private fun sign(psbt: Psbt) = PsbtSigner.signParsedPsbt(
        psbt, master, accountKey, ScriptType.P2WPKH,
        isTestnet = false, accountPath = accountPath, trustWitnessUtxo = false,
    )

    private fun refusals(psbt: Psbt): List<InputSigningRefusal> {
        val result = sign(psbt)
        assertTrue("a signature was released: $result", result is Either.Left)
        return (result as Either.Left).value
    }

    /** The review's rows and "Sending" for [psbt], as `Wallet.classifyPsbtOutputs` and the view model work them out. */
    private fun review(psbt: Psbt): Pair<List<PsbtOutputOwnership>, Long?> {
        val details = PsbtAnalyzer.getPsbtDetails(psbt, isTestnet = false)!!
        val ownership = PsbtOutputClassifier.classify(
            details.outputs.map { it.address },
            { index -> psbt.verifyOutput(index, account) },
            { address -> addressService.checkAddressBelongsToWallet(address, account.accountKey, ScriptType.P2WPKH, scanRange = 20) }
        )
        val rows = details.outputs.zip(ownership) { output, owner -> OutputWithType.of(output, owner) }
        return ownership to sendingTotal(details, rows)
    }

    @Test
    fun noneIsTheWalletsChangeAndEachCountsAsSent() {
        // Control: the wallet's real change is change, and only the payment counts as sent
        val (ours, oursSending) = review(signingPsbt(payee, change))
        assertEquals(listOf(PsbtOutputOwnership.External, PsbtOutputOwnership.Ours(isChange = true)), ours)
        assertEquals(10_000L, oursSending)

        for ((label, script) in notTheWallets) {
            val (ownership, sending) = review(signingPsbt(payee, script))
            assertEquals(label, listOf(PsbtOutputOwnership.External, PsbtOutputOwnership.External), ownership)
            assertEquals(label, 11_000L, sending)
            val address = OutputScripts.addressOf(ByteVector(script), mainnet) ?: continue
            assertNotEquals(label, true, addressService.checkAddressBelongsToWallet(address, account.accountKey, ScriptType.P2WPKH, scanRange = 20)?.belongs)
        }
    }

    @Test
    fun aScannedTransactionShowsUndefinedWitnessProgramsAsTheirAddressAndNotTheWallets() {
        val walletOwned: (Set<String>) -> Map<String, AddressCheckResult> = {
            addressService.findAddresses(it, account.accountKey, ScriptType.P2WPKH, scanRange = 20)
        }
        val v0Of25 = byteArrayOf(0x00, 25) + ByteArray(25) { 5 }
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.One), 0L), ByteVector.empty, 0xfffffffdL)),
            listOf(TxOut(Satoshi(1_000), v1Of40), TxOut(Satoshi(1_000), v16Of2), TxOut(Satoshi(1_000), v0Of25), TxOut(Satoshi(1_000), change)),
            0
        )

        val outputs = TransactionDecoder.decode(Transaction.write(tx).hex(), mainnet, walletOwned)!!.outputs

        assertEquals(OutputDestination.Address(undefined[0].first), outputs[0].destination)
        assertEquals(OutputDestination.Address(undefined[1].first), outputs[1].destination)
        assertEquals(OutputDestination.Script(v0Of25.hex()), outputs[2].destination)
        assertEquals(listOf(null, null, null), outputs.take(3).map { it.walletAddress })
        // Control: the wallet's change in the same transaction is the wallet's
        assertEquals(true, outputs[3].walletAddress?.isChange)
    }
}
