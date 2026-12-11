package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletMessageSigner
import com.gorunjinian.metrovault.domain.service.psbt.MessageSigningShape
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.OP_1
import com.gorunjinian.vaultovich.OP_RETURN
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.SigVersion
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sign PSBT's refusal of a BIP-322 `to_sign`, by its shape rather than by the PSBT's message field,
 * which a coordinator can leave out. `Wallet.signPsbt` refuses whatever [MessageSigningShape]
 * matches unless Sign Message, which has checked the request against the address and message it
 * shows, calls it with `messageSigning = true`; below that, the signer signs either. The shape is
 * version 0, outputs that pay no one, or an input worth 0 sat. BIP-322's full format (another
 * version, more inputs) avoids the first, and a proof of funds that has the wallet sign only its
 * additional input can avoid the last, but none avoids the outputs.
 *
 * The tests use [MessageSigningShape] and [PsbtSigner] directly: `Wallet.signPsbt`, which joins
 * them, needs `android.util.Base64` and the app's storage, which the JVM tests don't have.
 */
class MessageSigningShapeTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            ""
        )
    )
    private val accountPath = KeyPath("m/84'/0'/0'")
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
    private fun ours(branch: Long, index: Long): Pair<PublicKey, KeyPathWithMaster> {
        val path = accountPath.append(listOf(branch, index))
        return master.derivePrivateKey(path).publicKey to KeyPathWithMaster(fingerprint, path)
    }
    private val receiveKey = ours(0, 0)
    private val stranger: PublicKey = DeterministicWallet.generate(ByteArray(32) { 5 }).publicKey

    private val chain = Block.LivenetGenesisBlock.hash
    private val address = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
    private val message = "I authorize the transfer of my account to the bearer of this signature."

    /**
     * An input spending [utxo]: ours when it names [key] or [taprootKey], and carrying [previousTx]
     * when given.
     */
    private fun witnessInput(
        utxo: TxOut,
        key: Pair<PublicKey, KeyPathWithMaster>?,
        previousTx: Transaction? = null,
        taprootKey: Pair<XonlyPublicKey, TaprootBip32DerivationPath>? = null,
    ) = Input.WitnessInput.PartiallySignedWitnessInput(
        utxo, previousTx, null, emptyMap(), listOfNotNull(key).toMap(),
        null, null, emptySet(), emptySet(), emptySet(), emptySet(), null, listOfNotNull(taprootKey).toMap(), null, emptyList()
    )

    /** A previous transaction whose output 0 is [output]; [tag] keeps their txids apart. */
    private fun previous(output: TxOut, tag: Long) = Transaction(
        2, listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), tag), ByteVector.empty, 0xfffffffdL)), listOf(output), 0
    )

    private fun spending(previous: Transaction) = TxIn(OutPoint(previous, 0), ByteVector.empty, 0xfffffffdL)

    /** The PSBT written and read back, as the app receives it. */
    private fun psbt(tx: Transaction, inputs: List<Input>, unknown: List<DataEntry> = emptyList()): Psbt {
        val written = Psbt(
            Global(0, tx, emptyList(), unknown),
            inputs,
            tx.txOut.map { Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()) }
        )
        val read = Psbt.read(Psbt.write(written).toByteArray())
        assertTrue("premise: the PSBT decodes: $read", read is Either.Right)
        return (read as Either.Right).value
    }

    /** The message field for [text]. */
    private fun label(text: String = message) =
        DataEntry(ByteVector(byteArrayOf(Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE)), ByteVector(text.encodeToByteArray()))

    /** A message-signing PSBT for [text] to [address], as Sparrow writes it, with its message field or without. */
    private fun messageRequest(labeled: Boolean, version: Long = 0, text: String = message): Psbt {
        val toSpend = toSpend(text)
        val toSign = Bip322.toSign(toSpend).copy(version = version)
        return psbt(toSign, listOf(witnessInput(toSpend.txOut[0], receiveKey)), if (labeled) listOf(label(text)) else emptyList())
    }

    /** BIP-322's virtual funding transaction for [text] to [address]. */
    private fun toSpend(text: String = message) = Bip322.toSpend(ByteVector(Script.write(Script.pay2wpkh(receiveKey.first))), text)

    /** A coin of ours worth 100,000 sat, with its previous transaction. */
    private val ourCoin = previous(TxOut(Satoshi(100_000), Script.pay2wpkh(receiveKey.first)), 7)

    /**
     * A proof of funds the other way round: input 0 spends [challenge], a `to_spend` for [message]
     * that pays someone else's script, declared as [challengeInput]; input 1 is [ourCoin], the only
     * input the wallet signs. Version 2, and BIP-322's one output unless [outputs] are given.
     */
    private fun proofOfOurCoin(challenge: Transaction, challengeInput: Input, outputs: List<TxOut>? = null): Psbt {
        val toSign = Bip322.toSign(challenge).let {
            it.copy(version = 2, txIn = it.txIn + spending(ourCoin), txOut = outputs ?: it.txOut)
        }
        return psbt(toSign, listOf(challengeInput, witnessInput(ourCoin.txOut[0], receiveKey, ourCoin)))
    }

    /** A `to_spend` for [message] that pays the coordinator's own P2WPKH address. */
    private val strangersChallenge = Bip322.toSpend(ByteVector(Script.write(Script.pay2wpkh(stranger))), message)

    /** Outputs a spend would have instead: 90,000 sat to someone. */
    private val paysSomeone = listOf(TxOut(Satoshi(90_000), Script.pay2wpkh(stranger)))

    private fun sign(
        psbt: Psbt,
        trustWitnessUtxo: Boolean = false,
        account: KeyPath = accountPath,
        scriptType: ScriptType = ScriptType.P2WPKH,
    ) = PsbtSigner.signParsedPsbt(
        psbt, master, master.derivePrivateKey(account), scriptType, isTestnet = false, accountPath = account,
        trustWitnessUtxo = trustWitnessUtxo,
    )

    /** Whether [signature] (DER plus its sighash byte) is [key]'s SIGHASH_ALL BIP-143 signature for input [index] of [tx], worth [amount]. */
    private fun signsSegwitInput(tx: Transaction, index: Int, key: PublicKey, amount: Satoshi, signature: ByteVector): Boolean {
        if ((signature[signature.size() - 1].toInt() and 0xff) != SigHash.SIGHASH_ALL) return false
        val sighash = tx.hashForSigning(index, Script.pay2pkh(key), SigHash.SIGHASH_ALL, amount, SigVersion.SIGVERSION_WITNESS_V0)
        return Crypto.verifySignature(sighash, Crypto.der2compact(signature.take(signature.size() - 1).toByteArray()), key)
    }

    /** Spends a coin of ours with [version], paying [outputs]. */
    private fun spend(version: Long, vararg outputs: TxOut): Psbt {
        val funding = TxIn(OutPoint(TxId(ByteVector32.Zeroes), 1L), ByteVector.empty, 0xfffffffdL)
        val coin = TxOut(Satoshi(50_000), Script.pay2wpkh(receiveKey.first))
        return psbt(Transaction(version, listOf(funding), outputs.toList(), 0), listOf(witnessInput(coin, receiveKey)))
    }

    private val change = TxOut(Satoshi(19_800), Script.pay2wpkh(ours(1, 0).first))
    private val note: List<ScriptElt> = listOf(OP_RETURN, OP_PUSHDATA("hello".encodeToByteArray()))

    @Test
    fun anUnlabeledMessageRequestIsRefusedBySignPsbt() {
        val request = messageRequest(labeled = false)
        assertNull("premise: without its label it reads as a transaction", Bip322.parseMessagePsbt(request, chain))
        // The signer itself would sign it, and the signature is a BIP-322 signature for the message
        val signed = sign(request)
        assertTrue("premise: the signer signs it: $signed", signed is Either.Right)
        val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)
        assertNotNull(signature)
        assertTrue(Bip322.verifySimple(address, message, signature!!, chain))

        assertTrue(MessageSigningShape.matches(request))
    }

    @Test
    fun aLabeledRequestOrOneWithAnotherVersionIsRefusedToo() {
        assertTrue(MessageSigningShape.matches(messageRequest(labeled = true)))
        // BIP-322's full format allows another version: it still spends and pays nothing
        assertTrue(MessageSigningShape.matches(messageRequest(labeled = false, version = 2)))
    }

    @Test
    fun aProofOfFundsRequestIsRefusedToo() {
        // The full format may add inputs holding coins, as proof of funds; here a stranger's, with
        // its previous transaction. The to_spend input still declares 0 sat: the signature commits
        // to its amount, and a verifier takes that from to_spend
        val toSpend = toSpend()
        val coin = TxOut(Satoshi(10_000), Script.pay2wpkh(stranger))
        val coinTx = Transaction(2, listOf(TxIn(OutPoint(TxId(ByteVector32.One), 0L), ByteVector.empty, 0L)), listOf(coin), 0)
        val base = Bip322.toSign(toSpend)
        val toSign = base.copy(version = 2, txIn = base.txIn + TxIn(OutPoint(coinTx.txid, 0L), ByteVector.empty, 0L))
        val request = psbt(toSign, listOf(witnessInput(toSpend.txOut[0], receiveKey, toSpend), witnessInput(coin, null, coinTx)))

        // Every input carries its previous transaction, so the signer signs ours without "Sign Anyway"
        val signed = sign(request)
        assertTrue("premise: the signer signs it: $signed", signed is Either.Right)
        assertEquals(1, (signed as Either.Right).value.psbt.inputs[0].partialSigs.size)

        assertTrue(MessageSigningShape.matches(request))
    }

    @Test
    fun aProofOfFundsWhoseChallengeIsAnAnchorIsRefusedByItsOutputs() {
        // The coordinator's to_spend pays a pay-to-anchor script, and our coin is the additional input
        val challenge = Bip322.toSpend(ByteVector(Script.write(Script.pay2anchor)), message)
        val request = proofOfOurCoin(challenge, witnessInput(challenge.txOut[0], null, challenge))
        assertTrue("premise: vaultovich reads the anchor as finalized", request.inputs[0] is Input.WitnessInput.FinalizedWitnessInput)

        // Strict mode, no Sign Anyway: the anchor proves its amount and the signer signs our coin.
        // That signature commits to input 0's outpoint, and so to the message.
        val signed = sign(request)
        assertTrue("premise: the signer signs it without Sign Anyway: $signed", signed is Either.Right)
        val inputs = (signed as Either.Right).value.psbt.inputs
        assertTrue(inputs[0].partialSigs.isEmpty())
        assertEquals(setOf(receiveKey.first), inputs[1].partialSigs.keys)

        // The input rule does not count an anchor, so the outputs are what refuses it
        assertTrue(MessageSigningShape.matches(request))
        assertFalse(MessageSigningShape.matches(proofOfOurCoin(challenge, witnessInput(challenge.txOut[0], null, challenge), paysSomeone)))
    }

    @Test
    fun aProofOfFundsWhoseChallengeIsSomeoneElsesAddressIsRefusedByItsOutputsEvenWithSignAnyway() {
        // The coordinator's to_spend pays its own P2WPKH address, and input 0 doesn't declare 0 sat:
        // it carries no UTXO data, or a witness UTXO worth 1 sat
        val noUtxo = Input.PartiallySignedInputWithoutUtxo(
            null, emptyMap(), emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val oneSat = witnessInput(strangersChallenge.txOut[0].copy(amount = Satoshi(1)), null)
        for (challengeInput in listOf(noUtxo, oneSat)) {
            val request = proofOfOurCoin(strangersChallenge, challengeInput)
            val what = "input 0 ${request.inputs[0]::class.simpleName}, ${request.inputs[0].witnessUtxo?.amount}"

            // Strict mode wants input 0's previous transaction; Sign Anyway signs our coin
            val strict = sign(request)
            assertTrue(
                "premise [$what]: strict mode asks for Sign Anyway: $strict",
                strict is Either.Left && strict.value.any { it is InputSigningRefusal.MissingPreviousTransaction && it.inputIndex == 0 },
            )
            val anyway = sign(request, trustWitnessUtxo = true)
            assertTrue("premise [$what]: Sign Anyway signs it: $anyway", anyway is Either.Right)
            val signature = (anyway as Either.Right).value.psbt.inputs[1].partialSigs[receiveKey.first]
            assertNotNull("premise [$what]: our coin is signed", signature)
            // A BIP-143 signature commits to its own input's amount only, so whatever input 0
            // declares, it holds for the real to_sign
            assertTrue(what, signsSegwitInput(request.global.tx, 1, receiveKey.first, ourCoin.txOut[0].amount, signature!!))

            assertTrue(what, MessageSigningShape.matches(request))
            assertFalse(what, MessageSigningShape.matches(proofOfOurCoin(strangersChallenge, challengeInput, paysSomeone)))
        }
    }

    @Test
    fun aToSpendInputOfOursThatDeclaresAnythingButZeroGivesAUselessSignature() {
        // P2WPKH: the BIP-143 signature commits to the amount declared
        val toSpend = toSpend()
        for (declared in listOf(0L, 1L)) {
            val request = psbt(Bip322.toSign(toSpend), listOf(witnessInput(toSpend.txOut[0].copy(amount = Satoshi(declared)), receiveKey)))
            val signed = sign(request)
            assertTrue("premise: the signer signs it: $signed", signed is Either.Right)
            val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)!!
            assertEquals("P2WPKH, declared $declared sat", declared == 0L, Bip322.verifySimple(address, message, signature, chain))
        }

        // Taproot: the BIP-341 signature commits to every input's amount
        val bip86 = KeyPath("m/86'/0'/0'")
        val path = bip86.append(listOf(0L, 0L))
        val internalKey = XonlyPublicKey(master.derivePrivateKey(path).publicKey)
        val taprootToSpend = Bip322.toSpend(
            ByteVector(Script.write(Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first))), message
        )
        val taprootAddress = internalKey.p2trAddress(chain)
        for (declared in listOf(0L, 1L)) {
            val input = witnessInput(
                taprootToSpend.txOut[0].copy(amount = Satoshi(declared)), null,
                taprootKey = internalKey to TaprootBip32DerivationPath(emptyList(), fingerprint, path),
            )
            val signed = sign(psbt(Bip322.toSign(taprootToSpend), listOf(input)), account = bip86, scriptType = ScriptType.P2TR)
            assertTrue("premise: the signer signs it: $signed", signed is Either.Right)
            val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)!!
            assertEquals("P2TR, declared $declared sat", declared == 0L, Bip322.verifySimple(taprootAddress, message, signature, chain))
        }
    }

    @Test
    fun aToSpendInputWorth0SatIsCaughtInEveryFormEvenWhenTheOutputsPaySomeone() {
        // A to_sign a lax verifier might accept: version 2, and the coordinator's coin funding an
        // output to the coordinator, so only the to_spend input's 0 sat gives it away
        val theirs = previous(TxOut(Satoshi(100_000), Script.pay2wpkh(stranger)), 8)
        fun lax(challenge: Transaction, input: Input) = psbt(
            Transaction(2, listOf(spending(challenge), spending(theirs)), paysSomeone, 0),
            listOf(input, witnessInput(theirs.txOut[0], null, theirs)),
        )

        // A witness UTXO with its previous transaction
        val toSpend = toSpend()
        assertTrue(MessageSigningShape.matches(lax(toSpend, witnessInput(toSpend.txOut[0], receiveKey, toSpend))))
        // A taproot to_spend
        val internalKey = XonlyPublicKey(master.derivePrivateKey(KeyPath("m/86'/0'/0'/0/0")).publicKey)
        val taprootToSpend = Bip322.toSpend(
            ByteVector(Script.write(Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first))), message
        )
        assertTrue(MessageSigningShape.matches(lax(taprootToSpend, witnessInput(taprootToSpend.txOut[0], null))))
        // A legacy to_spend given only as its previous transaction: the amount is that output's
        val legacyToSpend = Bip322.toSpend(ByteVector(Script.write(Script.pay2pkh(receiveKey.first))), message)
        val legacy = lax(
            legacyToSpend,
            Input.NonWitnessInput.PartiallySignedNonWitnessInput(
                legacyToSpend, 0, null, emptyMap(), mapOf(receiveKey), null, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
            ),
        )
        assertTrue("premise: a non-witness input", legacy.inputs[0] is Input.NonWitnessInput.PartiallySignedNonWitnessInput)
        assertTrue(MessageSigningShape.matches(legacy))

        // The same with a coin of ours worth something in place of the to_spend input is a spend
        assertFalse(MessageSigningShape.matches(lax(ourCoin, witnessInput(ourCoin.txOut[0], receiveKey, ourCoin))))
    }

    @Test
    fun aTransactionThatPaysNoOneIsRefusedWhateverItsInputsAndVersion() {
        // Coins given up entirely to the fee: Sign PSBT never needs to sign that
        for (version in listOf(1L, 2L)) {
            assertTrue(MessageSigningShape.matches(spend(version, TxOut(Satoshi(0), listOf(OP_RETURN)))))
            assertTrue(MessageSigningShape.matches(spend(version, TxOut(Satoshi(0), note), TxOut(Satoshi(0), listOf(OP_RETURN)))))
        }
        // An ordinary transaction with version 0 is refused too
        assertTrue(MessageSigningShape.matches(spend(0, TxOut(Satoshi(30_000), Script.pay2wpkh(stranger)), change)))
    }

    @Test
    fun signMessageSaysWhatAnUnlabeledRequestLacks() {
        // Sign PSBT refuses it, so sending the user there would send them straight back
        val unlabeled = WalletMessageSigner.messagePsbtRequest(messageRequest(labeled = false), chain)
        assertEquals(MessageSigningShape.NO_MESSAGE, unlabeled.exceptionOrNull()?.message)

        val funding = TxIn(OutPoint(TxId(ByteVector32.Zeroes), 1L), ByteVector.empty, 0xfffffffdL)
        val payment = Transaction(2, listOf(funding), listOf(TxOut(Satoshi(30_000), Script.pay2wpkh(stranger))), 0)
        val transaction = WalletMessageSigner.messagePsbtRequest(
            psbt(payment, listOf(witnessInput(TxOut(Satoshi(50_000), Script.pay2wpkh(receiveKey.first)), receiveKey))), chain
        )
        assertEquals(
            "The scanned PSBT is a transaction, not a message-signing request — use Sign PSBT instead.",
            transaction.exceptionOrNull()?.message
        )

        assertEquals(
            Bip322.MessagePsbtRequest(address, message),
            WalletMessageSigner.messagePsbtRequest(messageRequest(labeled = true), chain).getOrNull()
        )
    }

    @Test
    fun signMessageDoesNotSendWhatSignPsbtRefusesThere() {
        // What only the outputs or a 0-sat input give away: Sign PSBT refuses each, so Sign Message
        // says what is missing instead of sending the user there
        val dust = previous(TxOut(Satoshi(0), Script.pay2wpkh(receiveKey.first)), 4)
        val refused = mapOf(
            "a proof of our coin" to proofOfOurCoin(strangersChallenge, witnessInput(strangersChallenge.txOut[0].copy(amount = Satoshi(1)), null)),
            "coins given up to the fee" to spend(2, TxOut(Satoshi(0), listOf(OP_RETURN))),
            "a spend that picked up a coin of ours worth 0 sat" to psbt(
                Transaction(2, listOf(spending(ourCoin), spending(dust)), listOf(TxOut(Satoshi(80_000), Script.pay2wpkh(stranger)), change), 0),
                listOf(witnessInput(ourCoin.txOut[0], receiveKey, ourCoin), witnessInput(dust.txOut[0], receiveKey, dust)),
            ),
        )
        for ((what, request) in refused) {
            assertTrue(what, MessageSigningShape.matches(request))
            assertEquals(what, MessageSigningShape.NO_MESSAGE, WalletMessageSigner.messagePsbtRequest(request, chain).exceptionOrNull()?.message)
        }
    }

    @Test
    fun signMessageTakesNoProofOfFunds() {
        // A proof of funds with its message field is not a request Sign Message takes: one input
        // and one output only
        val toSpend = toSpend()
        val coin = previous(TxOut(Satoshi(100_000), Script.pay2wpkh(stranger)), 2)
        val toSign = Bip322.toSign(toSpend).let { it.copy(version = 2, txIn = it.txIn + spending(coin)) }
        val labeled = psbt(toSign, listOf(witnessInput(toSpend.txOut[0], receiveKey, toSpend), witnessInput(coin.txOut[0], null, coin)), listOf(label()))
        assertTrue(WalletMessageSigner.messagePsbtRequest(labeled, chain).isFailure)
    }

    @Test
    fun signMessageRefusesARequestWhoseMessageHoldsASecret() {
        // The scanner never looks inside a PSBT, so this is the only check its message gets (#36).
        // Staging and signing both read the request through messagePsbtRequest.
        val seed = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val text = "Proof of backup: $seed"
        val request = messageRequest(labeled = true, text = text)
        assertEquals("premise: a valid request", Bip322.MessagePsbtRequest(address, text), Bip322.parseMessagePsbt(request, chain))

        val refused = WalletMessageSigner.messagePsbtRequest(request, chain).exceptionOrNull()?.message
        assertTrue("expected the seed-words refusal, got $refused", refused?.startsWith("This message holds what look like seed words") == true)
    }

    @Test
    fun signMessageStillSignsTheSameRequest() {
        val request = messageRequest(labeled = true)
        val shown = Bip322.parseMessagePsbt(request, chain)
        assertEquals(Bip322.MessagePsbtRequest(address, message), shown)

        val signed = sign(request)
        assertTrue("signing failed: $signed", signed is Either.Right)
        val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)!!
        assertTrue(Bip322.verifySimple(shown!!.address, shown.message, signature, chain))
    }

    @Test
    fun ordinarySpendsAreNotMessageRequests() {
        // A BIP-84 payment with change, as Sparrow builds it
        assertFalse(MessageSigningShape.matches(spend(2, TxOut(Satoshi(30_000), Script.pay2wpkh(stranger)), change)))
        assertFalse(MessageSigningShape.matches(spend(1, TxOut(Satoshi(30_000), Script.pay2wpkh(stranger)), change)))
        // An OP_RETURN note next to change
        assertFalse(MessageSigningShape.matches(spend(2, TxOut(Satoshi(0), note), change)))

        // Two coins of ours with their previous transactions
        val coinA = previous(TxOut(Satoshi(30_000), Script.pay2wpkh(receiveKey.first)), 3)
        val coinB = previous(TxOut(Satoshi(40_000), Script.pay2wpkh(ours(0, 1).first)), 4)
        val twoCoins = psbt(
            Transaction(2, listOf(spending(coinA), spending(coinB)), listOf(TxOut(Satoshi(60_000), Script.pay2wpkh(stranger)), change.copy(amount = Satoshi(9_000))), 0),
            listOf(witnessInput(coinA.txOut[0], receiveKey, coinA), witnessInput(coinB.txOut[0], ours(0, 1), coinB)),
        )
        assertFalse(MessageSigningShape.matches(twoCoins))
    }

    @Test
    fun aCpfpOfAZeroSatAnchorIsNotARequestAndTheAnchorIsNeverSigned() {
        // A parent's 0-sat pay-to-anchor output, spent next to a coin of ours that pays the fee
        val parent = previous(TxOut(Satoshi(0), listOf(OP_1, OP_PUSHDATA(byteArrayOf(0x4e, 0x73)))), 5)
        val coin = previous(TxOut(Satoshi(50_000), Script.pay2wpkh(receiveKey.first)), 6)
        val change = TxOut(Satoshi(49_000), Script.pay2wpkh(ours(1, 0).first))
        val tx = Transaction(2, listOf(spending(parent), spending(coin)), listOf(change), 0)

        // The second time the PSBT names one of our keys for the anchor too
        for (anchorKey in listOf(null, receiveKey)) {
            val cpfp = psbt(tx, listOf(witnessInput(parent.txOut[0], anchorKey, parent), witnessInput(coin.txOut[0], receiveKey, coin)))
            // vaultovich reads it as finalized, which is why the signer skips it
            assertTrue(cpfp.inputs[0] is Input.WitnessInput.FinalizedWitnessInput)
            assertFalse(MessageSigningShape.matches(cpfp))

            val signed = sign(cpfp)
            assertTrue("signing failed: $signed", signed is Either.Right)
            val inputs = (signed as Either.Right).value.psbt.inputs
            assertTrue("the anchor was signed", inputs[0].partialSigs.isEmpty() && inputs[0].taprootKeySignature == null)
            assertEquals(setOf(receiveKey.first), inputs[1].partialSigs.keys)
        }
    }
}
