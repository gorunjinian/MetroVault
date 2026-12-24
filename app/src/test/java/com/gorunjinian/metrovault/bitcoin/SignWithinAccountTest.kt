package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletSigningService
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentReceiveSigner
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
import com.gorunjinian.vaultovich.OP_CHECKSIG
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.OutPoint
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptTree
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A single-sig wallet signs only its own coins: keys on its own receive and change branches, in
 * the script its address type makes for them.
 *
 * One seed can hold many wallets (accounts, address types, multisig setups), and a PSBT that
 * declares a path under the seed's fingerprint used to be signed with whatever key that path gave:
 * another account, a BIP-86 or BIP-44 key from a BIP-84 wallet, the master key, or a multisig
 * cosigner key, with none of the multisig checks. Each is now refused with the key's path, and the
 * wallet's own inputs in the same PSBT are still signed.
 *
 * Every case signs within the scope `WalletSigningService.signSingleSig` passes to the signer
 * ([SeedAccount.scope]).
 */
class SignWithinAccountTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), "")
    )
    private val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)

    private fun key(path: String): PublicKey = master.derivePrivateKey(KeyPath(path)).publicKey
    private fun claim(path: String, pub: PublicKey = key(path)) = mapOf(pub to KeyPathWithMaster(fingerprint, KeyPath(path)))

    private fun prevTx(script: List<ScriptElt>, salt: Long = 0) = Transaction(
        2,
        listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), salt), ByteVector.empty, 0xffffffffL)),
        listOf(TxOut(Satoshi(100_000), script)),
        0
    )

    private fun witnessInput(
        prevTx: Transaction,
        claims: Map<PublicKey, KeyPathWithMaster>,
        redeemScript: List<ScriptElt>? = null,
        witnessScript: List<ScriptElt>? = null,
        taprootClaim: Pair<XonlyPublicKey, TaprootBip32DerivationPath>? = null,
        unknown: List<DataEntry> = emptyList(),
    ) = Input.WitnessInput.PartiallySignedWitnessInput(
        prevTx.txOut[0], prevTx, null, emptyMap(), claims, redeemScript, witnessScript,
        emptySet(), emptySet(), emptySet(), emptySet(), null,
        taprootClaim?.let { mapOf(it) } ?: emptyMap(), taprootClaim?.first, unknown
    )

    private fun legacyInput(prevTx: Transaction, claims: Map<PublicKey, KeyPathWithMaster>) =
        Input.NonWitnessInput.PartiallySignedNonWitnessInput(
            prevTx, 0, null, emptyMap(), claims, null, emptySet(), emptySet(), emptySet(), emptySet(), emptyList()
        )

    private fun psbt(vararg spends: Pair<Transaction, Input>): Psbt {
        val tx = Transaction(
            2,
            spends.map { (prevTx, _) -> TxIn(OutPoint(prevTx, 0L), ByteVector.empty, 0xfffffffdL) },
            listOf(TxOut(Satoshi(90_000L * spends.size), Script.pay2wpkh(payee))),
            0
        )
        return Psbt(
            Global(0, tx, emptyList(), emptyList()),
            spends.map { it.second },
            listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()))
        )
    }

    private val payee = DeterministicWallet.generate(
        MnemonicCode.toSeed("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong".split(" "), "")
    ).derivePrivateKey(KeyPath("m/84'/0'/0'/0/9")).publicKey

    /** A P2WPKH spend of the key at [path], declared as [declared] (or not at all). */
    private fun p2wpkhSpend(path: String, declared: String? = path, salt: Long = 0): Pair<Transaction, Input> {
        val prevTx = prevTx(Script.pay2wpkh(key(path)), salt)
        return prevTx to witnessInput(prevTx, declared?.let { claim(it, key(path)) } ?: emptyMap())
    }

    private fun p2trSpend(path: String): Pair<Transaction, Input> {
        val internalKey = XonlyPublicKey(key(path))
        val prevTx = prevTx(Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first))
        return prevTx to witnessInput(prevTx, emptyMap(), taprootClaim = internalKey to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath(path)))
    }

    private fun p2pkhSpend(path: String): Pair<Transaction, Input> {
        val prevTx = prevTx(Script.pay2pkh(key(path)))
        return prevTx to legacyInput(prevTx, claim(path))
    }

    /**
     * Signs as `WalletSigningService.signSingleSig` does for the wallet at [accountPath], within the
     * scope it passes: the wallet's own, or none for a message request Sign Message has checked.
     */
    private fun sign(psbt: Psbt, accountPath: String = "m/84'/0'/0'", messageSigning: Boolean = false, acceptNothingToSign: Boolean = false) =
        SeedAccount(master, accountPath).let { account ->
            PsbtSigner.signPsbt(psbt, account, acceptNothingToSign = acceptNothingToSign, scope = account.scope.takeUnless { messageSigning })
        }

    private fun signedInputs(result: Either<List<InputSigningRefusal>, SigningResult.Success>): List<Int> =
        (result as? Either.Right)?.value?.psbt?.inputs?.withIndex()
            ?.filter { (_, input) -> input.partialSigs.isNotEmpty() || input.taprootKeySignature != null }
            ?.map { it.index } ?: emptyList()

    private fun refusals(result: Either<List<InputSigningRefusal>, SigningResult.Success>): List<InputSigningRefusal> =
        when (result) {
            is Either.Left -> result.value
            is Either.Right -> result.value.refusals
        }

    /** Nothing is signed, and input 0 is refused naming [path]. */
    private fun assertRefused(label: String, result: Either<List<InputSigningRefusal>, SigningResult.Success>, path: String) {
        assertEquals("$label signed: $result", emptyList<Int>(), signedInputs(result))
        val refusal = refusals(result).singleOrNull()
        assertTrue("$label: one refusal for input 0: ${refusals(result)}", refusal?.inputIndex == 0)
        assertTrue("$label: the refusal names $path: ${refusal?.message}", refusal!!.message.contains(path))
    }

    @Test
    fun anotherAccountsCoinIsRefused() {
        assertRefused("account 1", sign(psbt(p2wpkhSpend("m/84'/0'/1'/0/0"))), "m/84'/0'/1'/0/0")
    }

    @Test
    fun anotherAddressTypesCoinIsRefused() {
        assertRefused("BIP-86", sign(psbt(p2trSpend("m/86'/0'/0'/0/0"))), "m/86'/0'/0'/0/0")
        assertRefused("BIP-44", sign(psbt(p2pkhSpend("m/44'/0'/0'/0/0"))), "m/44'/0'/0'/0/0")
    }

    @Test
    fun theMasterKeyIsRefused() {
        val prevTx = prevTx(Script.pay2wpkh(master.publicKey))
        val spend = prevTx to witnessInput(prevTx, mapOf(master.publicKey to KeyPathWithMaster(fingerprint, KeyPath.empty)))
        assertRefused("master key", sign(psbt(spend)), "master key (m)")
    }

    @Test
    fun keysOffTheWalletsReceiveAndChangeBranchesAreRefused() {
        // Branch 2, a hardened branch, a hardened index, and one level deeper
        for (path in listOf("m/84'/0'/0'/2/0", "m/84'/0'/0'/0'/0", "m/84'/0'/0'/0/0'", "m/84'/0'/0'/0/0/0")) {
            val result = sign(psbt(p2wpkhSpend(path)))
            assertRefused(path, result, path)
            assertTrue(path, refusals(result).single() is InputSigningRefusal.OutsideWallet)
        }
    }

    @Test
    fun aMultisigCoinOfTheSameSeedIsRefused() {
        // No multisig wallet is open, so none of its checks (registration, change, global xpubs) ran
        val others = listOf(
            "legal winner thank year wave sausage worth useful legal winner thank yellow",
            "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong",
        ).map { DeterministicWallet.generate(MnemonicCode.toSeed(it.split(" "), "")).derivePrivateKey(KeyPath("m/48'/0'/0'/2'/0/0")).publicKey }
        val path = "m/48'/0'/0'/2'/0/0"
        val witnessScript = Script.createMultiSigMofN(2, (others + key(path)).sortedBy { it.value.toHex() })
        val prevTx = prevTx(Script.pay2wsh(witnessScript))
        val result = sign(psbt(prevTx to witnessInput(prevTx, claim(path), witnessScript = witnessScript)))
        assertRefused("multisig", result, path)
        // The message says where such a coin can be signed
        assertTrue(refusals(result).single().message, refusals(result).single().message.contains("open the multisig wallet the key is a cosigner of"))
    }

    @Test
    fun aKeyTheSweepFindsInAnotherAccountIsRefused() {
        // Declared under account 0, where it doesn't derive; the sweep finds it in account 1
        val result = sign(psbt(p2wpkhSpend("m/84'/0'/1'/0/3", declared = "m/84'/0'/0'/0/3")))
        assertRefused("sweep", result, "m/84'/0'/1'/0/3")
    }

    @Test
    fun theWalletsOwnKeyInAScriptItDoesNotMakeIsRefused() {
        val path = "m/84'/0'/0'/0/0"
        assertRefused("P2PKH", sign(psbt(p2pkhSpend(path))), path)

        val witnessScript = Script.createMultiSigMofN(1, listOf(key(path)))
        val prevTx = prevTx(Script.pay2wsh(witnessScript))
        assertRefused("P2WSH", sign(psbt(prevTx to witnessInput(prevTx, claim(path), witnessScript = witnessScript))), path)

        assertRefused("BIP-86 output of the BIP-84 key", sign(psbt(p2trSpend(path))), path)

        // The script a BIP-49 wallet would make for the same key
        val redeemScript = Script.pay2wpkh(key(path))
        val nestedPrevTx = prevTx(Script.pay2sh(redeemScript))
        val nested = sign(psbt(nestedPrevTx to witnessInput(nestedPrevTx, claim(path), redeemScript = redeemScript)))
        assertRefused("P2SH-P2WPKH", nested, path)
        assertTrue(refusals(nested).single() is InputSigningRefusal.NotWalletScript)
    }

    @Test
    fun aTaprootWalletsKeyInAnOutputWithAScriptTreeIsRefused() {
        val path = "m/86'/0'/0'/0/0"
        val internalKey = XonlyPublicKey(key(path))
        val tree = ScriptTree.Leaf(listOf(OP_PUSHDATA(XonlyPublicKey(payee)), OP_CHECKSIG))
        val prevTx = prevTx(Script.pay2tr(internalKey, tree))
        val input = witnessInput(prevTx, emptyMap(), taprootClaim = internalKey to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath(path)))
        val result = sign(psbt(prevTx to input), "m/86'/0'/0'")
        assertRefused("script tree", result, path)
        assertTrue(refusals(result).single() is InputSigningRefusal.NotWalletScript)
    }

    @Test
    fun anInputThatNamesTwoOfOurKeysIsSignedWithNeither() {
        // A 1-of-2 of this wallet's key and account 1's, declaring both, in either order
        val own = "m/84'/0'/0'/0/0"
        val other = "m/84'/0'/1'/0/0"
        val witnessScript = Script.createMultiSigMofN(1, listOf(key(own), key(other)).sortedBy { it.value.toHex() })
        val prevTx = prevTx(Script.pay2wsh(witnessScript))
        for (claims in listOf(claim(own) + claim(other), claim(other) + claim(own))) {
            val result = sign(psbt(prevTx to witnessInput(prevTx, claims, witnessScript = witnessScript)))
            assertEquals("$claims", emptyList<Int>(), signedInputs(result))
            assertEquals("$claims", 1, refusals(result).size)
        }
    }

    @Test
    fun theWalletsOwnCoinDeclaredWithAForeignEntryFirstIsSignedWithItsOwnKeyOnly() {
        // The first entry is account 1's key and is refused; the address lookup still finds the
        // coin among the wallet's own addresses
        val own = "m/84'/0'/0'/0/0"
        val prevTx = prevTx(Script.pay2wpkh(key(own)))
        val result = sign(psbt(prevTx to witnessInput(prevTx, claim("m/84'/0'/1'/0/0") + claim(own))))
        assertEquals("$result", listOf(0), signedInputs(result))
        assertEquals(setOf(key(own)), (result as Either.Right).value.psbt.inputs[0].partialSigs.keys)
        assertEquals(emptyList<InputSigningRefusal>(), refusals(result))
    }

    @Test
    fun ourKeyDeclaredOnSomeoneElsesScriptIsStillAKeyMismatch() {
        // The script does not contain our key at all: the signer's own refusal says so
        val prevTx = prevTx(Script.pay2wpkh(payee))
        val result = sign(psbt(prevTx to witnessInput(prevTx, claim("m/84'/0'/0'/0/0"))))

        assertEquals(emptyList<Int>(), signedInputs(result))
        assertTrue("${refusals(result)}", refusals(result).single() is InputSigningRefusal.KeyMismatch)
    }

    @Test
    fun theWalletsOwnInputsAreStillSignedBesideARefusedOne() {
        val result = sign(psbt(p2wpkhSpend("m/84'/0'/0'/1/7", salt = 1), p2wpkhSpend("m/84'/0'/1'/0/0", salt = 2)))

        assertEquals("$result", listOf(0), signedInputs(result))
        val refusal = refusals(result).single()
        assertEquals(1, refusal.inputIndex)
        assertTrue(refusal.message, refusal.message.contains("m/84'/0'/1'/0/0"))
    }

    @Test
    fun manyInputsOfAnotherAccountAreDescribedInOneParagraph() {
        val result = sign(psbt(
            p2wpkhSpend("m/84'/0'/1'/0/0", salt = 1),
            p2wpkhSpend("m/84'/0'/1'/0/1", salt = 2),
            p2wpkhSpend("m/84'/0'/1'/1/5", salt = 3),
        ))
        assertEquals(3, refusals(result).size)
        val text = InputSigningRefusal.describe(refusals(result))
        assertTrue(text, text.startsWith("Inputs #0 to #2: These inputs need keys"))
        assertTrue(text, text.contains("m/84'/0'/1'/0/0"))
        assertFalse(text, text.contains("\n"))
    }

    @Test
    fun eachAddressTypeStillSignsItsOwnCoins() {
        assertEquals(listOf(0), signedInputs(sign(psbt(p2wpkhSpend("m/84'/0'/0'/0/0")))))
        assertEquals(listOf(0), signedInputs(sign(psbt(p2wpkhSpend("m/84'/0'/0'/1/7")))))
        assertEquals(listOf(0), signedInputs(sign(psbt(p2trSpend("m/86'/0'/0'/0/0")), "m/86'/0'/0'")))
        assertEquals(listOf(0), signedInputs(sign(psbt(p2pkhSpend("m/44'/0'/0'/0/0")), "m/44'/0'/0'")))

        val path = "m/49'/0'/0'/0/0"
        val redeemScript = Script.pay2wpkh(key(path))
        val prevTx = prevTx(Script.pay2sh(redeemScript))
        val nested = prevTx to witnessInput(prevTx, claim(path), redeemScript = redeemScript)
        assertEquals(listOf(0), signedInputs(sign(psbt(nested), "m/49'/0'/0'")))
    }

    @Test
    fun aTestnetWalletSignsItsOwnAccountOnly() {
        val account = "m/84'/1'/0'"
        assertEquals(listOf(0), signedInputs(sign(psbt(p2wpkhSpend("$account/0/0")), account)))
        assertRefused("testnet account 1", sign(psbt(p2wpkhSpend("m/84'/1'/1'/0/0")), account), "m/84'/1'/1'/0/0")
    }

    @Test
    fun theFallbacksStillFindTheWalletsOwnKeys() {
        // A coordinator that rewrote the account: the sweep finds the key in this wallet's account
        val swept = sign(psbt(p2wpkhSpend("m/84'/0'/0'/0/3", declared = "m/84'/0'/5'/0/3")))
        assertEquals(listOf(0), signedInputs(swept))
        assertEquals(listOf("m/84'/0'/0'/0/3"), (swept as Either.Right).value.alternativePathsUsed)

        // No derivation entry: the address lookup finds it among this wallet's addresses
        val lookedUp = sign(psbt(p2wpkhSpend("m/84'/0'/0'/1/2", declared = null)))
        assertEquals(listOf(0), signedInputs(lookedUp))
        assertEquals(listOf(0), (lookedUp as Either.Right).value.addressLookupInputIndices)
    }

    /** [spend] with its input carrying only the previous transaction, which is how vaultovich reads any such input. */
    private fun previousTransactionOnly(spend: Pair<Transaction, Input>): Pair<Transaction, Input> {
        val (prevTx, input) = spend
        return prevTx to Input.NonWitnessInput.PartiallySignedNonWitnessInput(
            prevTx, 0, null, emptyMap(), input.derivationPaths, input.redeemScript, emptySet(), emptySet(), emptySet(), emptySet(),
            input.unknown, input.witnessScript, null, input.taprootDerivationPaths, input.taprootInternalKey
        )
    }

    @Test
    fun segwitInputsWithOnlyTheirPreviousTransactionAreHeldToTheSameScope() {
        for ((account, own, foreign) in listOf(
            Triple("m/84'/0'/0'", p2wpkhSpend("m/84'/0'/0'/0/3"), "m/84'/0'/1'/0/0" to p2wpkhSpend("m/84'/0'/1'/0/0")),
            Triple("m/86'/0'/0'", p2trSpend("m/86'/0'/0'/0/3"), "m/86'/0'/1'/0/0" to p2trSpend("m/86'/0'/1'/0/0")),
        )) {
            assertEquals(account, listOf(0), signedInputs(sign(psbt(previousTransactionOnly(own)), account)))
            assertRefused(account, sign(psbt(previousTransactionOnly(foreign.second)), account), foreign.first)
        }
        val path = "m/84'/0'/0'/0/0"
        val witnessScript = Script.createMultiSigMofN(1, listOf(key(path)))
        val prevTx = prevTx(Script.pay2wsh(witnessScript))
        val multisig = prevTx to witnessInput(prevTx, claim(path), witnessScript = witnessScript)
        assertRefused("P2WSH", sign(psbt(previousTransactionOnly(multisig))), path)
    }

    @Test
    fun aTaprootInputFoundByItsAddressDeclaresTheKeyThatSigned() {
        // BIP-371: the x-only internal key and its derivation, however the input carries its output
        val path = "m/86'/0'/0'/1/2"
        val internalKey = XonlyPublicKey(key(path))
        val prevTx = p2trSpend(path).first
        for ((label, input) in listOf("both" to witnessInput(prevTx, emptyMap()), "previous transaction" to legacyInput(prevTx, emptyMap()))) {
            val result = sign(psbt(prevTx to input), "m/86'/0'/0'")
            assertEquals("$label: $result", listOf(0), signedInputs(result))
            val success = (result as Either.Right).value
            assertEquals(label, listOf(0), success.addressLookupInputIndices)
            assertEquals(label, internalKey, success.psbt.inputs[0].taprootInternalKey)
            assertEquals(label, mapOf(internalKey to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath(path))), success.psbt.inputs[0].taprootDerivationPaths)
            assertTrue(label, success.psbt.inputs[0].derivationPaths.isEmpty())
        }
    }

    @Test
    fun aReceivedSilentPaymentIsStillSignedWhenThePsbtDeclaresTheSpendKey() {
        // signSingleSig's receive pre-stage signs the input with the spend key and the tweak. The
        // PSBT also declares the spend key under our fingerprint, at a path off the wallet's branches.
        val accountPath = "m/352'/1'/0'"
        val spendPath = "$accountPath/0'/0"
        val spendKey = master.derivePrivateKey(KeyPath(spendPath)).privateKey
        val tweak = ByteVector32("0303030303030303030303030303030303030303030303030303030303030303")
        val prevTx = prevTx(Script.pay2tr((spendKey + PrivateKey(tweak)).xOnlyPublicKey()))
        val input = witnessInput(
            prevTx, emptyMap(),
            taprootClaim = XonlyPublicKey(spendKey.publicKey()) to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath(spendPath)),
            unknown = listOf(DataEntry(ByteVector("20"), ByteVector(tweak.toByteArray()))),
        )
        val preSigned = (SilentPaymentReceiveSigner.signTweakedInputs(psbt(prevTx to input), spendKey) as Either.Right).value

        val result = sign(preSigned, accountPath, acceptNothingToSign = true)
        assertEquals("$result", listOf(0), signedInputs(result))
        assertEquals(emptyList<InputSigningRefusal>(), refusals(result))
    }

    @Test
    fun aMessageForAReceivedSilentPaymentIsSignedWhenThePsbtDeclaresTheSpendKey() {
        // Sign Message passes no scope, so the signer must leave the input to the receive pre-stage
        // on its own: vaultovich refuses to sign one with a key it isn't told is the spend key
        val accountPath = "m/352'/1'/0'"
        val spendPath = "$accountPath/0'/0"
        val spendKey = master.derivePrivateKey(KeyPath(spendPath)).privateKey
        val tweak = ByteVector32("0303030303030303030303030303030303030303030303030303030303030303")
        val message = "This payment is mine."
        val toSpend = Bip322.toSpend(ByteVector(Script.write(Script.pay2tr((spendKey + PrivateKey(tweak)).xOnlyPublicKey()))), message)
        val request = Psbt(
            Global(2, Bip322.toSign(toSpend), emptyList(), listOf(DataEntry(ByteVector(byteArrayOf(Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE)), ByteVector(message.encodeToByteArray()))), fallbackLocktime = 0L),
            listOf(
                Input.WitnessInput.PartiallySignedWitnessInput(
                    toSpend.txOut[0], null, null, emptyMap(), emptyMap(), null, null,
                    emptySet(), emptySet(), emptySet(), emptySet(), null,
                    mapOf(XonlyPublicKey(spendKey.publicKey()) to TaprootBip32DerivationPath(emptyList(), fingerprint, KeyPath(spendPath))),
                    null, listOf(DataEntry(ByteVector("20"), ByteVector(tweak.toByteArray())))
                )
            ),
            listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()))
        )
        val chain = Block.Testnet4GenesisBlock.hash
        val shown = Bip322.parseMessagePsbt(request, chain)
        assertNotNull("premise: a real BIP-322 message request", shown)
        val preSigned = (SilentPaymentReceiveSigner.signTweakedInputs(request, spendKey) as Either.Right).value

        val signed = sign(preSigned, accountPath, messageSigning = true, acceptNothingToSign = true)
        assertEquals("$signed", emptyList<InputSigningRefusal>(), refusals(signed))
        val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)!!
        assertTrue(Bip322.verifySimple(shown!!.address, shown.message, signature, chain))

        // The signer itself signs nothing for such an input, whatever key it declares
        assertEquals(emptyList<Int>(), signedInputs(sign(request, accountPath, messageSigning = true)))
    }

    @Test
    fun signMessageStillSignsAMessageRequestForAnotherAccountsAddress() {
        // A BIP-322 request to prove the address at m/84'/0'/1'/0/0. Sign PSBT refuses it like any
        // input of account 1; Sign Message, which has checked it, signs it, and that signature cannot
        // spend: the input spends BIP-322's virtual to_spend
        val path = "m/84'/0'/1'/0/0"
        val message = "This address is mine."
        val toSpend = Bip322.toSpend(ByteVector(Script.write(Script.pay2wpkh(key(path)))), message)
        val request = Psbt(
            Global(0, Bip322.toSign(toSpend), emptyList(), listOf(DataEntry(ByteVector(byteArrayOf(Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE)), ByteVector(message.encodeToByteArray())))),
            listOf(
                Input.WitnessInput.PartiallySignedWitnessInput(
                    toSpend.txOut[0], null, null, emptyMap(), claim(path), null, null,
                    emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
                )
            ),
            listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()))
        )
        val chain = Block.LivenetGenesisBlock.hash
        val shown = Bip322.parseMessagePsbt(request, chain)
        assertNotNull("premise: a real BIP-322 message request", shown)

        assertRefused("Sign PSBT", sign(request), path)

        val signed = sign(request, messageSigning = true)
        assertEquals("$signed", listOf(0), signedInputs(signed))
        val signature = Bip322.signatureFromSignedMessagePsbt((signed as Either.Right).value.psbt)!!
        assertTrue(Bip322.verifySimple(shown!!.address, shown.message, signature, chain))
    }
}
