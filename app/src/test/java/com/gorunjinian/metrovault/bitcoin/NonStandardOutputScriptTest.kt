package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputDestination
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionDecoder
import com.gorunjinian.metrovault.domain.service.psbt.PsbtAnalyzer
import com.gorunjinian.metrovault.domain.service.psbt.PsbtOutputClassifier
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.feature.transaction.components.OutputWithType
import com.gorunjinian.metrovault.feature.transaction.components.sendingTotal
import com.gorunjinian.vaultovich.Bitcoin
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
import com.gorunjinian.vaultovich.SingleSigAccount
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.utils.Either
import com.gorunjinian.vaultovich.verifyOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An output script written with a longer push than its template uses, such as
 * `OP_0 OP_PUSHDATA1 0x14 <20 bytes>`, has the shape of a standard script but other bytes. It is
 * not a witness program (BIP-141 takes only a direct push), so anyone can spend it. The review must
 * not give it the standard script's address, and must show its bytes. Recognizing one is up to
 * [OutputScripts]: vaultovich names no address for it, so its answer can't tell it from any other.
 */
class NonStandardOutputScriptTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val mainnet = BitcoinUtils.getChainHash(false)
    private val addressService = AddressService()

    private fun accountKey(path: String) = master.derivePrivateKey(KeyPath(path)).extendedPublicKey
    private fun key(path: String, branch: Long, index: Long): PublicKey =
        accountKey(path).derivePublicKey(listOf(branch, index)).publicKey

    /** The wallet's own output script at `branch/index` of the account at [path]. */
    private fun walletScript(path: String, scriptType: ScriptType, branch: Long = 1, index: Long = 0): ByteArray =
        addressService.createScriptPubKey(key(path, branch, index), scriptType)!!.toByteArray()

    /**
     * [script] with its direct push at [at] (a length byte below 0x4c) rewritten with [opcode]:
     * OP_PUSHDATA1 (`4c n`), OP_PUSHDATA2 (`4d n 00`) or OP_PUSHDATA4 (`4e n 00 00 00`).
     */
    private fun widenPush(script: ByteArray, at: Int, opcode: Int = 0x4c): ByteArray {
        val length = script[at]
        val prefix = when (opcode) {
            0x4c -> byteArrayOf(0x4c, length)
            0x4d -> byteArrayOf(0x4d, length, 0)
            0x4e -> byteArrayOf(0x4e, length, 0, 0, 0)
            else -> error("not a pushdata opcode")
        }
        return script.copyOfRange(0, at) + prefix + script.copyOfRange(at + 1, script.size)
    }

    private fun shown(script: ByteArray) = PsbtUtils.extractAddressFromOutput(TxOut(Satoshi(1), script), mainnet)

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    /** Each case: the standard script, and the same script with a wider push. */
    private val cases: List<Triple<String, ByteArray, ByteArray>> by lazy {
        val p2wpkh = walletScript("m/84'/0'/0'", ScriptType.P2WPKH)
        val p2wsh = Script.write(Script.pay2wsh(ByteArray(10) { 7 }))
        val p2tr = walletScript("m/86'/0'/0'", ScriptType.P2TR)
        val p2pkh = walletScript("m/44'/0'/0'", ScriptType.P2PKH)
        val p2sh = walletScript("m/49'/0'/0'", ScriptType.P2SH_P2WPKH)
        listOf(
            Triple("P2WPKH, OP_PUSHDATA1", p2wpkh, widenPush(p2wpkh, 1)),
            Triple("P2WPKH, OP_PUSHDATA2", p2wpkh, widenPush(p2wpkh, 1, 0x4d)),
            Triple("P2WPKH, OP_PUSHDATA4", p2wpkh, widenPush(p2wpkh, 1, 0x4e)),
            Triple("P2WSH", p2wsh, widenPush(p2wsh, 1)),
            Triple("P2TR", p2tr, widenPush(p2tr, 1)),
            Triple("P2PKH", p2pkh, widenPush(p2pkh, 2)),
            Triple("P2SH", p2sh, widenPush(p2sh, 1)),
        )
    }

    @Test
    fun standardScriptsAreShownWithTheirAddress() {
        for ((path, scriptType) in listOf(
            "m/84'/0'/0'" to ScriptType.P2WPKH,
            "m/86'/0'/0'" to ScriptType.P2TR,
            "m/44'/0'/0'" to ScriptType.P2PKH,
            "m/49'/0'/0'" to ScriptType.P2SH_P2WPKH,
        )) {
            val expected = addressService.generateAddress(accountKey(path), 0, true, scriptType)!!.address
            assertEquals(path, expected, shown(walletScript(path, scriptType)))
        }
    }

    @Test
    fun aPayToAnchorOutputIsShownAsItsAddress() {
        // A 2-byte witness program of version 1, shown as its address like any other
        val anchor = byteArrayOf(0x51, 0x02, 0x4e, 0x73)
        assertEquals("bc1pfeessrawgf", shown(anchor))
        assertEquals("tb1pfees9rn5nz", PsbtUtils.extractAddressFromOutput(TxOut(Satoshi(1), anchor), BitcoinUtils.getChainHash(true)))
        // The same program with a wider push is not pay-to-anchor
        assertEquals("Non-standard script: 514c024e73", shown(widenPush(anchor, 1)))
    }

    @Test
    fun aVersion2WitnessProgramOf32BytesIsShownAsItsAddress() {
        // The shape of BIP-360's P2MR output
        val v2 = byteArrayOf(0x52, 0x20) + ByteArray(32) { 9 }
        assertEquals("bc1zpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyys9r6a40", shown(v2))
    }

    @Test
    fun aScriptThatOnlyLooksLikeAStandardOneIsNotShownAsItsAddress() {
        for ((label, standard, widened) in cases) {
            val asShown = shown(widened)
            assertNotEquals("$label: shown as the standard script's address", shown(standard), asShown)
            assertTrue(
                "$label: '$asShown' reads as an address",
                Bitcoin.addressToPublicKeyScript(mainnet, asShown) is Either.Left
            )
            assertTrue("$label: '$asShown' does not show the script's bytes", asShown.contains(widened.hex()))
        }
    }

    @Test
    fun everyWidenedTemplateIsALookalikeAndNothingElseIs() {
        for ((label, standard, widened) in cases) {
            assertTrue(label, OutputScripts.isLookalike(ByteVector(widened)))
            assertFalse("$label: the standard script", OutputScripts.isLookalike(ByteVector(standard)))
        }
        val p2wpkh = cases[0].second
        val pubkey = key("m/84'/0'/0'", 0, 0).value.toByteArray()
        for ((label, script) in listOf(
            "empty" to ByteArray(0),
            "OP_RETURN with a widened push" to byteArrayOf(0x6a, 0x4c, 4, 1, 2, 3, 4),
            "P2PK with a widened push" to byteArrayOf(0x4c, 33) + pubkey + byteArrayOf(0xac.toByte()),
            "a widened push, then more" to widenPush(p2wpkh, 1) + byteArrayOf(0x51),
            "a truncated push" to p2wpkh.copyOf(12),
            "a truncated widened push" to widenPush(p2wpkh, 1).copyOf(12),
            "a push longer than the script" to byteArrayOf(0x00, 0x4e, -1, -1, -1, 0x7f),
        )) {
            assertFalse(label, OutputScripts.isLookalike(ByteVector(script)))
            assertEquals(label, "Unknown", shown(script))
        }
    }

    // ========== The review, as ScanPSBTViewModel builds it ==========

    private val accountPath = KeyPath("m/84'/0'/0'")
    private val account = SingleSigAccount(
        BitcoinUtils.computeFingerprintLong(master.publicKey), accountPath, accountKey("m/84'/0'/0'"), ScriptType.P2WPKH
    )
    private val changeKey = key("m/84'/0'/0'", 1, 0)
    private val changeClaim = mapOf(changeKey to KeyPathWithMaster(account.masterFingerprint, accountPath.append(listOf(1L, 0L))))
    private val payment = Script.write(Script.pay2wpkh(DeterministicWallet.generate(ByteArray(32) { 7 }).publicKey))

    /** Output 0: 89,000 sat to [changeScript]. Output 1: a 10,000 sat payment. */
    private fun psbt(changeScript: ByteArray, claim: Boolean, input: Input = noUtxoInput): Psbt {
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0L), ByteVector.empty, 0xfffffffdL)),
            listOf(TxOut(Satoshi(89_000), changeScript), TxOut(Satoshi(10_000), payment)),
            0
        )
        val change = Output.WitnessOutput(null, null, if (claim) changeClaim else emptyMap(), null, emptyMap(), emptyList())
        val other = Output.WitnessOutput(null, null, emptyMap(), null, emptyMap(), emptyList())
        return Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), listOf(change, other))
    }

    private val noUtxoInput = Input.PartiallySignedInputWithoutUtxo(
        null, emptyMap(), emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
    )

    /** The review's rows and "Sending", as `Wallet.classifyPsbtOutputs` and the view model work them out. */
    private fun review(psbt: Psbt): Pair<List<PsbtOutputOwnership>, Long?> {
        val details = PsbtAnalyzer.getPsbtDetails(psbt, isTestnet = false)!!
        val ownership = PsbtOutputClassifier.classify(
            details.outputs.map { it.address },
            emptySet(),
            { index -> psbt.verifyOutput(index, account) },
            { addresses -> addressService.findAddresses(addresses, account.accountKey, ScriptType.P2WPKH, scanRange = 20) }
        )
        val rows = details.outputs.zip(ownership) { output, owner -> OutputWithType.of(output, owner) }
        return ownership to sendingTotal(details, rows)
    }

    @Test
    fun theWalletsRealChangeIsChange() {
        val (ownership, sending) = review(psbt(walletScript("m/84'/0'/0'", ScriptType.P2WPKH), claim = false))
        assertEquals(listOf(PsbtOutputOwnership.Ours(isChange = true), PsbtOutputOwnership.External), ownership)
        assertEquals(10_000L, sending)
    }

    @Test
    fun aWidenedCopyOfTheChangeScriptIsNotChangeAndCountsAsSent() {
        val widened = widenPush(walletScript("m/84'/0'/0'", ScriptType.P2WPKH), 1)

        val (unclaimed, unclaimedSending) = review(psbt(widened, claim = false))
        assertEquals(listOf(PsbtOutputOwnership.External, PsbtOutputOwnership.External), unclaimed)
        assertEquals(99_000L, unclaimedSending)

        // The change derivation entry does not derive this script: vaultovich says Mismatch, and
        // the scan must not overrule it with the standard script's address
        val (claimed, claimedSending) = review(psbt(widened, claim = true))
        assertEquals(listOf(PsbtOutputOwnership.ClaimMismatch, PsbtOutputOwnership.External), claimed)
        assertEquals(99_000L, claimedSending)
    }

    @Test
    fun anInputSpendingAWidenedScriptIsNotShownWithTheWalletsAddress() {
        val standard = walletScript("m/84'/0'/0'", ScriptType.P2WPKH, branch = 0)
        val spent = Input.WitnessInput.PartiallySignedWitnessInput(
            TxOut(Satoshi(100_000), widenPush(standard, 1)), null, null, emptyMap(), emptyMap(), null, null,
            emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val details = PsbtAnalyzer.getPsbtDetails(psbt(standard, claim = false, input = spent), isTestnet = false)!!

        assertNotEquals(shown(standard), details.inputs.single().address)
    }

    // ========== A scanned transaction ==========

    @Test
    fun aScannedTransactionShowsTheWidenedOutputAsAScriptNotTheWallets() {
        val walletOwned: (Set<String>) -> Map<String, AddressCheckResult> = {
            addressService.findAddresses(it, account.accountKey, ScriptType.P2WPKH, scanRange = 20)
        }
        val standard = walletScript("m/84'/0'/0'", ScriptType.P2WPKH)
        val widened = widenPush(standard, 1)
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.One), 0L), ByteVector.empty, 0xfffffffdL)),
            listOf(TxOut(Satoshi(89_000), widened), TxOut(Satoshi(10_000), standard)),
            0
        )
        val hex = Transaction.write(tx).hex()

        val outputs = TransactionDecoder.decode(hex, mainnet, walletOwned)!!.outputs

        assertEquals(OutputDestination.Script(widened.hex()), outputs[0].destination)
        assertNull(outputs[0].walletAddress)
        // Control: the standard script in the same transaction is the wallet's change
        assertEquals(OutputDestination.Address(shown(standard)), outputs[1].destination)
        assertEquals(true, outputs[1].walletAddress?.isChange)
    }
}
