package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.bitcoin.NetworkSpends.Coin
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.coin
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.fingerprint
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.key
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.master
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.script
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.spend
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.stranger
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.KeysElsewhere
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletSigningService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.psbt.InputKey
import com.gorunjinian.metrovault.domain.service.psbt.PsbtNetworkCheck
import com.gorunjinian.metrovault.domain.service.psbt.PsbtSigner
import com.gorunjinian.metrovault.domain.service.psbt.SigningError
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentWalletService
import com.gorunjinian.metrovault.storage.RamContext
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.SigHash
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.utils.Either
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A PSBT for the network a wallet isn't set to is recognized by proof, never by what the PSBT claims:
 * the coin type in its key paths is the coordinator's to write.
 */
class PsbtNetworkCheckTest {

    private val segwit = "m/84'/0'/0'"
    private val segwitTestnet = "m/84'/1'/0'"

    private fun check(psbt: Psbt, accountPath: String, searchAddresses: Boolean = true): List<InputKey> =
        PsbtNetworkCheck(SeedAccount(master, accountPath)).otherNetworkKeys(psbt, searchAddresses)

    private fun needs(vararg keys: Pair<Int, String>) = keys.map { (index, path) -> InputKey(index, fingerprint, KeyPath(path)) }

    private fun sign(psbt: Psbt, accountPath: String): Either<List<InputSigningRefusal>, SigningResult.Success> {
        val account = SeedAccount(master, accountPath)
        return PsbtSigner.signPsbt(psbt, account, scope = account.scope)
    }

    @Test
    fun aPsbtForTheOtherNetworkIsFoundForEveryAddressTypeBothWays() {
        val types = mapOf(44 to ScriptType.P2PKH, 49 to ScriptType.P2SH_P2WPKH, 84 to ScriptType.P2WPKH, 86 to ScriptType.P2TR)
        for ((purpose, type) in types) for ((coinType, wallet) in listOf(1 to 0, 0 to 1)) {
            val path = "m/$purpose'/$coinType'/0'/1/7"
            val psbt = spend(coin(path, type))
            assertEquals("$path in a wallet on $wallet'", needs(0 to path), check(psbt, "m/$purpose'/$wallet'/0'"))
            assertEquals("$path on its own network", emptyList<InputKey>(), check(psbt, "m/$purpose'/$coinType'/0'"))
        }
    }

    @Test
    fun aClaimTheSeedDoesNotBearOutCountsForNothing() {
        // A stranger's coin declared as this seed's testnet key
        val strangerKey = key("$segwitTestnet/0/0", stranger)
        val forged = Coin(script(strangerKey, ScriptType.P2WPKH), mapOf(strangerKey to KeyPathWithMaster(fingerprint, KeyPath("$segwitTestnet/0/0"))))
        assertEquals(emptyList<InputKey>(), check(spend(forged), segwit))
    }

    @Test
    fun theWalletsOwnCoinDeclaredWithTheWrongCoinTypeStaysItsOwn() {
        // The coordinator rewrote the coin type. The signer finds the key, so the review opens
        val psbt = spend(coin("$segwit/0/3", declaredPath = "$segwitTestnet/0/3"))
        assertEquals(emptyList<InputKey>(), check(psbt, segwit))
        assertTrue(sign(psbt, segwit) is Either.Right)
    }

    @Test
    fun aRealTestnetKeyOnAnotherOutputProvesNothing() {
        // The testnet key is the seed's, but the coin is at the wallet's own mainnet address, which
        // the signer finds by its script
        val psbt = spend(coin("$segwitTestnet/0/3", output = script(key("$segwit/0/3"), ScriptType.P2WPKH)))
        assertEquals(emptyList<InputKey>(), check(psbt, segwit))
        assertTrue(sign(psbt, segwit) is Either.Right)
    }

    @Test
    fun oneInputOfTheWalletsOwnKeepsTheReview() {
        val other = coin("$segwitTestnet/0/1")
        for (own in listOf(coin("$segwit/0/0"), coin("$segwit/0/0", declaredPath = null), coin("$segwit/0/0", declaredPath = "$segwitTestnet/0/0"))) {
            for (psbt in listOf(spend(own, other), spend(other, own))) {
                assertEquals(emptyList<InputKey>(), check(psbt, segwit))
            }
        }
    }

    @Test
    fun theOtherInputsOfAMixedPsbtAreNamedWhenTheWalletsOwnAreSigned() {
        val result = sign(spend(coin("$segwit/0/0"), coin("$segwitTestnet/0/1"), coin("$segwitTestnet/0/2")), segwit)
        val signed = (result as Either.Right).value
        assertEquals(listOf(1, 0, 0), signed.psbt.inputs.map { it.partialSigs.size })
        assertEquals(
            listOf(
                InputSigningRefusal.OtherNetwork(1, "$segwitTestnet/0/1", keyIsTestnet = true),
                InputSigningRefusal.OtherNetwork(2, "$segwitTestnet/0/2", keyIsTestnet = true),
            ),
            signed.refusals
        )
        assertEquals(
            "Inputs #1 and #2: These inputs are for testnet: they need keys such as the one at " +
                "m/84'/1'/0'/0/1. This wallet is set to mainnet, so MetroVault did not sign them. " +
                "To sign them, use a wallet set to testnet that signs with those keys.",
            InputSigningRefusal.describe(signed.refusals)
        )
    }

    @Test
    fun theSignerRefusesWithTheNetworkAsTheReason() {
        val result = sign(spend(coin("$segwit/0/1")), segwitTestnet)
        val refusal = (result as Either.Left).value.single()
        assertEquals(InputSigningRefusal.OtherNetwork(0, "$segwit/0/1", keyIsTestnet = false), refusal)
        assertEquals(
            "Input #0: This input is for mainnet: it needs the key at m/84'/0'/0'/0/1. This wallet is " +
                "set to testnet, so MetroVault did not sign it. To sign it, use a wallet set to mainnet " +
                "that signs with this key.",
            refusal.message
        )
    }

    @Test
    fun anInputThatNamesNoKeyIsFoundAmongTheAddressesOfTheOtherNetwork() {
        val psbt = spend(coin("$segwitTestnet/1/40", declaredPath = null), coin("$segwitTestnet/0/2", declaredPath = null))
        assertEquals(needs(0 to "$segwitTestnet/1/40", 1 to "$segwitTestnet/0/2"), check(psbt, segwit))
        assertEquals(emptyList<InputKey>(), check(psbt, segwit, searchAddresses = false))
        assertEquals(emptyList<InputKey>(), check(psbt, segwitTestnet))
    }

    @Test
    fun aPsbtOfAnotherSeedIsNotThisWalletsOnAnyNetwork() {
        val strangerKey = key("$segwitTestnet/0/0", stranger)
        assertEquals(emptyList<InputKey>(), check(spend(Coin(script(strangerKey, ScriptType.P2WPKH))), segwit))
    }

    @Test
    fun finalizedInputsSayNothing() {
        assertEquals(emptyList<InputKey>(), check(spend(coin("$segwitTestnet/0/0", finalized = true)), segwit))
        val psbt = spend(coin("$segwit/0/0", finalized = true), coin("$segwitTestnet/0/1"))
        assertEquals(needs(1 to "$segwitTestnet/0/1"), check(psbt, segwit))
    }

    @Test
    fun aMultisigKeyCountsOnlyInAScriptTheOutputCommitsTo() {
        val path = "m/48'/1'/0'/2'/0/0"
        val cosigners = listOf(key(path), key(path, stranger))
        val script = Script.createMultiSigMofN(2, cosigners)
        val claims = mapOf(key(path) to KeyPathWithMaster(fingerprint, KeyPath(path)))
        fun output(elements: List<ScriptElt>) = Script.write(elements).byteVector()

        val p2wsh = Script.pay2wsh(script)
        assertEquals(needs(0 to path), check(spend(Coin(output(p2wsh), claims, witnessScript = script)), segwit))
        assertEquals(needs(0 to path), check(spend(Coin(output(Script.pay2sh(p2wsh)), claims, redeemScript = p2wsh, witnessScript = script)), segwit))
        assertEquals(needs(0 to path), check(spend(Coin(output(Script.pay2sh(script)), claims, redeemScript = script)), segwit))

        // A script with the key in it beside an output that has nothing to do with it
        val unrelated = output(Script.pay2wsh(Script.createMultiSigMofN(1, listOf(key(path, stranger)))))
        assertEquals(emptyList<InputKey>(), check(spend(Coin(unrelated, claims, witnessScript = script)), segwit))
        assertEquals(emptyList<InputKey>(), check(spend(Coin(unrelated, claims)), segwit))
    }

    @Test
    fun oddPathsAreNoProofAndNoCrash() {
        // Declared at the master key, at a purpose alone, and with an unhardened coin type, each key
        // really being the seed's: none is on the other network, so the review opens as before
        for (path in listOf("m", "m/84'", "m/84'/1/0/0/0", "m/45'/0/0")) {
            assertEquals(path, emptyList<InputKey>(), check(spend(coin(path)), segwit))
        }
        val deep = "$segwitTestnet/0/0" + "/1".repeat(200)
        assertEquals(needs(0 to deep), check(spend(coin(deep)), segwit))
    }

    private fun elsewhere(accountPath: String, vararg coins: Coin): KeysElsewhere? {
        val check = PsbtNetworkCheck(SeedAccount(master, accountPath))
        val keys = check.otherNetworkKeys(spend(*coins))
        assertTrue("premise: for the other network", keys.isNotEmpty())
        return check.elsewhere(keys)
    }

    @Test
    fun switchingTheNetworkAloneIsEnoughForTheSameAccount() {
        assertNull(elsewhere(segwit, coin("$segwitTestnet/0/0")))
        assertNull("one own input is enough", elsewhere(segwit, coin("m/86'/1'/0'/0/0", ScriptType.P2TR), coin("$segwitTestnet/0/0")))
        assertNull(elsewhere("m/84'/0'/3'", coin("m/84'/1'/3'/1/9")))
    }

    @Test
    fun anotherAddressTypeOrAccountIsNamed() {
        val taproot = coin("m/86'/1'/0'/0/0", ScriptType.P2TR)
        assertEquals(KeysElsewhere.OtherAccount(AddressFormat.TAPROOT, null), elsewhere(segwit, taproot))
        assertEquals(KeysElsewhere.OtherAccount(null, 2), elsewhere(segwit, coin("m/84'/1'/2'/0/0")))
        val taprootAccount5 = coin("m/86'/1'/5'/0/0", ScriptType.P2TR)
        assertEquals(KeysElsewhere.OtherAccount(AddressFormat.TAPROOT, 5), elsewhere(segwit, taprootAccount5))
        assertEquals(KeysElsewhere.OtherAccount(AddressFormat.TAPROOT, null), elsewhere("m/84'/0'/5'", taprootAccount5))
    }

    @Test
    fun aKeyNoSingleKeyWalletUsesIsSaidToBeOne() {
        for (path in listOf("m/48'/1'/0'/2'/0/0", "m/84'/1'/0'/7/0", "m/84'/1'/0'/0/0'", "m/84'/1'/0'", "m/84'/1'/0/0/0", "m/1'/1'/0'/0/0")) {
            assertEquals(path, KeysElsewhere.OtherKey, elsewhere(segwit, coin(path)))
        }
    }

    // ----- silent payments -----

    private val silentPayments = DerivationPaths.account(AddressFormat.SILENT_PAYMENTS)
    private val silentPaymentsTestnet = DerivationPaths.account(AddressFormat.SILENT_PAYMENTS, testnet = true)
    private val tweak = ByteVector32("0303030303030303030303030303030303030303030303030303030303030303")

    /** A coin received by this seed's silent payment wallet on [testnet], with [declared] as its tweak. */
    private fun receivedCoin(testnet: Boolean, declared: ByteVector = tweak): Coin {
        val spendKey = SilentPaymentWalletService.deriveKeys(master, 0, testnet).spendPrivateKey
        val output = Script.write(Script.pay2tr((spendKey + PrivateKey(tweak)).xOnlyPublicKey())).byteVector()
        return Coin(output, unknown = listOf(DataEntry(ByteVector("20"), declared)))
    }

    @Test
    fun aReceivedSilentPaymentIsProvenByItsTweak() {
        val testnet = spend(receivedCoin(testnet = true))
        val check = PsbtNetworkCheck(SeedAccount(master, silentPayments))
        val keys = check.otherNetworkKeys(testnet)
        assertEquals(needs(0 to DerivationPaths.silentPaymentSpend(0, testnet = true)), keys)
        assertNull(check.elsewhere(keys))

        assertEquals(emptyList<InputKey>(), check(testnet, silentPaymentsTestnet))
        assertEquals("not a silent payment wallet", emptyList<InputKey>(), check(testnet, segwit))
        assertEquals("another account's", emptyList<InputKey>(), check(testnet, DerivationPaths.account(AddressFormat.SILENT_PAYMENTS, 1)))
    }

    @Test
    fun aTweakThatDoesNotGiveTheOutputProvesNothing() {
        for (declared in listOf(ByteVector("04".repeat(32)), ByteVector("00".repeat(32)), ByteVector("ff".repeat(32)), ByteVector("0303"), ByteVector.empty)) {
            assertEquals(declared.toHex(), emptyList<InputKey>(), check(spend(receivedCoin(true, declared)), silentPayments))
        }
    }

    /** Signed by the silent payment wallet through `signSingleSig`, which signs received coins itself. */
    private fun signInSilentPaymentWallet(psbt: Psbt): SigningResult =
        WalletSigningService(SecureStorage(RamContext()), BitcoinService(), MultisigChangeValidator(MultisigAddressService()))
            .signSingleSig(psbt, SeedAccount(master, silentPayments))

    @Test
    fun aReceivedSilentPaymentIsSignedBesideAnInputForTheOtherNetwork() {
        // As any wallet signs its own inputs of a mixed PSBT, and names the rest
        val psbt = spend(receivedCoin(testnet = false), coin("$segwitTestnet/0/1"))
        val signed = signInSilentPaymentWallet(psbt) as SigningResult.Success
        assertEquals(listOf(InputSigningRefusal.OtherNetwork(1, "$segwitTestnet/0/1", keyIsTestnet = true)), signed.refusals)
        assertTrue("signed for the other network", signed.psbt.inputs[1].partialSigs.isEmpty())

        // The signature commits to both inputs' amounts and scripts (BIP-341), so releasing it gives nothing away
        val sighash = psbt.global.tx.hashForSigningTaprootKeyPath(0, psbt.inputs.map { it.witnessUtxo!! }, SigHash.SIGHASH_DEFAULT)
        val outputKey = Script.pay2trOutputKey(Script.parse(psbt.inputs[0].witnessUtxo!!.publicKeyScript))!!
        assertTrue(Crypto.verifySignatureSchnorr(sighash, signed.psbt.inputs[0].taprootKeySignature!!, outputKey))
    }

    @Test
    fun aReceivedSilentPaymentIsStillWithheldForAnyOtherRefusal() {
        val received = receivedCoin(testnet = false)
        val ownOtherAccount = coin("$segwit/0/0") // This network's key, but not the open wallet's
        val otherNetwork = coin("$segwitTestnet/0/1")
        for (coins in listOf(arrayOf(received, ownOtherAccount), arrayOf(received, ownOtherAccount, otherNetwork), arrayOf(otherNetwork, ownOtherAccount, received))) {
            val result = signInSilentPaymentWallet(spend(*coins)) as SigningResult.Failure
            assertEquals(SigningError.SIGNING_FAILED, result.error)
            assertEquals(coins.size - 1, result.refusals.size)
            assertTrue(result.refusals.any { it is InputSigningRefusal.OutsideWallet })
        }
    }

    @Test
    fun aSilentPaymentWalletStillSeesOrdinaryKeysOfItsSeed() {
        val psbt = spend(coin("$segwitTestnet/0/0"))
        val check = PsbtNetworkCheck(SeedAccount(master, silentPayments))
        val keys = check.otherNetworkKeys(psbt)
        assertEquals(needs(0 to "$segwitTestnet/0/0"), keys)
        assertEquals(KeysElsewhere.OtherAccount(AddressFormat.NATIVE_SEGWIT, null), check.elsewhere(keys))
    }
}
