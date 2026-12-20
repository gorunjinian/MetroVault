package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.bitcoin.NetworkSpends.Coin
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.coin
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.master
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.spend
import com.gorunjinian.metrovault.bitcoin.NetworkSpends.stranger
import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.KeysElsewhere
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch.OpenWallet
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletSigningService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator.Result
import com.gorunjinian.metrovault.domain.service.psbt.PsbtNetworkMatcher
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentWalletService
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.byteVector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user is told about a PSBT for the other network, and which saved wallet is named for it. */
class PsbtNetworkMatcherTest {

    private val validator = MultisigChangeValidator(MultisigAddressService())
    private val matcher = PsbtNetworkMatcher(validator)

    private fun wallet(name: String, path: String, seed: DeterministicWallet.ExtendedPrivateKey = master, silentPayment: Boolean = false) =
        WalletMetadata(
            id = name, name = name, derivationPath = path,
            masterFingerprint = Descriptor.formatFingerprint(BitcoinUtils.computeFingerprintLong(seed.publicKey)),
            hasPassphrase = false, createdAt = 0,
            activeAccountNumber = DerivationPaths.getAccountNumber(path), isSilentPayment = silentPayment,
        )

    private fun single(psbt: Psbt, vararg others: WalletMetadata, path: String = "m/84'/0'/0'", saved: Boolean = true) =
        matcher.forSingleKey(psbt, SeedAccount(master, path), saved, others.toList())

    // ----- a 2-of-2 of the seed and a stranger's -----

    private fun setup(coinType: Int, account: Int = 0): MultisigConfig {
        val path = "m/48'/$coinType'/$account'/2'"
        return MultisigConfig(
            m = 2, n = 2,
            cosigners = listOf(master, stranger).mapIndexed { index, seed ->
                CosignerInfo(
                    xpub = DeterministicWallet.encode(
                        seed.derivePrivateKey(KeyPath(path)).extendedPublicKey,
                        if (coinType == 1) DeterministicWallet.tpub else DeterministicWallet.xpub
                    ),
                    fingerprint = Descriptor.formatFingerprint(BitcoinUtils.computeFingerprintLong(seed.publicKey)),
                    derivationPath = path.removePrefix("m/"),
                    isLocal = index == 0,
                )
            },
            localKeyFingerprints = emptyList(), scriptType = MultisigScriptType.P2WSH, rawDescriptor = "",
        )
    }

    /** The coin of [setup] on [coinType] at [child], declared at [declaredCoinType]. */
    private fun multisigCoin(coinType: Int, child: String = "0/0", declaredCoinType: Int = coinType, account: Int = 0): Coin {
        val seeds = listOf(master, stranger)
        fun path(coin: Int) = KeyPath("m/48'/$coin'/$account'/2'/$child")
        val keys = seeds.map { it.derivePrivateKey(path(coinType)).publicKey }
        val script = Script.createMultiSigMofN(2, keys.sortedBy { it.value.toHex() })
        return Coin(
            Script.write(Script.pay2wsh(script)).byteVector(), witnessScript = script,
            claims = seeds.zip(keys).associate { (seed, key) ->
                key to KeyPathWithMaster(BitcoinUtils.computeFingerprintLong(seed.publicKey), path(declaredCoinType))
            },
        )
    }

    private fun multisigWallet(name: String, config: MultisigConfig) =
        wallet(name, "m/48'/0'/0'/2'").copy(isMultisig = true, multisigConfig = config)

    @Test
    fun aSavedWalletCanSwitchAndAStatelessOneCannot() {
        val psbt = spend(coin("m/84'/1'/0'/0/0"))
        assertEquals(PsbtNetworkMismatch(true, OpenWallet.SINGLE_KEY, AddressFormat.NATIVE_SEGWIT), single(psbt))
        assertTrue(single(psbt)!!.canSwitch)
        assertEquals(PsbtNetworkMismatch(true, OpenWallet.STATELESS, AddressFormat.NATIVE_SEGWIT), single(psbt, saved = false))
        assertFalse(single(psbt, saved = false)!!.canSwitch)
        assertNull(single(psbt, path = "m/84'/1'/0'"))
        assertEquals(false, single(spend(coin("m/84'/0'/0'/0/0")), path = "m/84'/1'/0'")?.isTestnet)
    }

    @Test
    fun theSavedWalletThatHoldsTheKeysIsNamed() {
        val psbt = spend(coin("m/84'/1'/0'/0/0"), coin("m/84'/1'/0'/1/4"))
        val right = wallet("Testnet copy", "m/84'/1'/0'")
        val wrong = listOf(
            wallet("Mainnet", "m/84'/0'/0'"),
            wallet("Other type", "m/86'/1'/0'"),
            wallet("Other account", "m/84'/1'/1'"),
            wallet("Other seed", "m/84'/1'/0'", stranger),
            wallet("Silent", DerivationPaths.account(AddressFormat.SILENT_PAYMENTS, testnet = true), silentPayment = true),
            multisigWallet("Multisig", setup(1)),
            multisigWallet("Broken", setup(1)).copy(multisigConfig = null),
            wallet("Bad path", "nonsense"),
            wallet("Bad fingerprint", "m/84'/1'/0'").copy(masterFingerprint = ""),
        )
        assertNull(single(psbt, *wrong.toTypedArray())?.otherWallet)
        assertEquals("Testnet copy", single(psbt, *wrong.toTypedArray(), right)?.otherWallet)
        // The account it is on counts, not the one it was made with
        assertNull(single(psbt, right.copy(activeAccountNumber = 3))?.otherWallet)
        assertEquals("Moved", single(psbt, wallet("Moved", "m/84'/1'/2'").copy(activeAccountNumber = 0))?.otherWallet)
    }

    @Test
    fun aWalletThatHoldsOnlySomeOfTheInputsIsNotNamed() {
        val psbt = spend(coin("m/84'/1'/0'/0/0"), coin("m/84'/1'/2'/0/0"))
        assertNull(single(psbt, wallet("First", "m/84'/1'/0'"), wallet("Third", "m/84'/1'/2'"))?.otherWallet)
    }

    @Test
    fun aMultisigCoinInASingleKeyWalletNamesTheMultisigWallet() {
        val mismatch = single(spend(multisigCoin(1)), multisigWallet("Main setup", setup(0)), multisigWallet("Test setup", setup(1)))
        assertEquals(PsbtNetworkMismatch(true, OpenWallet.SINGLE_KEY, AddressFormat.NATIVE_SEGWIT, KeysElsewhere.OtherKey, "Test setup"), mismatch)
        // Its address type has no such key on either network, so switching would not help
        assertFalse(mismatch!!.canSwitch)
    }

    @Test
    fun aReceivedSilentPaymentNamesTheSilentPaymentWallet() {
        val tweak = ByteVector32("03".repeat(32))
        val spendKey = SilentPaymentWalletService.deriveKeys(master, 0, isTestnet = true).spendPrivateKey
        val output = Script.write(Script.pay2tr((spendKey + PrivateKey(tweak)).xOnlyPublicKey())).byteVector()
        val psbt = spend(Coin(output, unknown = listOf(DataEntry(ByteVector("20"), tweak))))
        val mismatch = single(
            psbt, wallet("Segwit", "m/84'/1'/0'"),
            wallet("Silent mainnet", DerivationPaths.account(AddressFormat.SILENT_PAYMENTS), silentPayment = true),
            wallet("Silent testnet", DerivationPaths.account(AddressFormat.SILENT_PAYMENTS, testnet = true), silentPayment = true),
            path = DerivationPaths.account(AddressFormat.SILENT_PAYMENTS),
        )
        assertEquals(PsbtNetworkMismatch(true, OpenWallet.SINGLE_KEY, AddressFormat.SILENT_PAYMENTS, otherWallet = "Silent testnet"), mismatch)
    }

    @Test
    fun aMultisigWalletSaysTheNetworkAndNeverOffersASwitch() {
        for ((psbtNetwork, walletNetwork) in listOf(1 to 0, 0 to 1)) {
            val psbt = spend(multisigCoin(psbtNetwork))
            val mismatch = matcher.forMultisig(psbt, setup(walletNetwork), emptyList())
            assertEquals(PsbtNetworkMismatch(psbtNetwork == 1, OpenWallet.MULTISIG), mismatch)
            assertFalse(mismatch!!.canSwitch)
            assertEquals(Result.OtherNetwork(isTestnet = psbtNetwork == 1), validator.validate(psbt, setup(walletNetwork)))

            assertNull(matcher.forMultisig(psbt, setup(psbtNetwork), emptyList()))
            assertEquals(Result.Valid, validator.validate(psbt, setup(psbtNetwork)))
        }
        assertEquals("Test setup", matcher.forMultisig(spend(multisigCoin(1)), setup(0), listOf(multisigWallet("Test setup", setup(1))))?.otherWallet)
        assertNull(matcher.forMultisig(spend(multisigCoin(1)), setup(0), listOf(multisigWallet("Other account", setup(1, account = 1))))?.otherWallet)
    }

    @Test
    fun aMultisigWalletNamesTheSingleKeyWalletThatHoldsTheCoin() {
        // A single-key coin of one cosigner's seed, opened in the multisig wallet
        val psbt = spend(coin("m/84'/1'/0'/0/0"))
        assertEquals("Segwit", matcher.forMultisig(psbt, setup(0), listOf(wallet("Segwit", "m/84'/1'/0'")))?.otherWallet)
    }

    @Test
    fun aMultisigCoinOfTheWalletIsNeverCalledTheOtherNetworks() {
        // Declared with the other coin type: the wallet's coin all the same, refused as before
        val mislabeled = spend(multisigCoin(0, "1/5", declaredCoinType = 1))
        assertNull(matcher.forMultisig(mislabeled, setup(0), emptyList()))
        assertEquals(Result.ForeignInput(0), validator.validate(mislabeled, setup(0)))

        // One input of the wallet's own beside one of the other network's
        val mixed = spend(multisigCoin(1), multisigCoin(0))
        assertNull(matcher.forMultisig(mixed, setup(0), emptyList()))
        assertEquals(Result.ForeignInput(0), validator.validate(mixed, setup(0)))

        // Another account on the wallet's own network
        val otherAccount = spend(multisigCoin(0, account = 1))
        assertNull(matcher.forMultisig(otherAccount, setup(0), emptyList()))
        assertEquals(Result.ForeignInput(0), validator.validate(otherAccount, setup(0)))
    }

    @Test
    fun signingRefusesBeforeTheSilentPaymentStagesWithTheSameReason() {
        val refusals = WalletSigningService.otherNetworkRefusals(spend(coin("m/84'/1'/0'/0/6")), SeedAccount(master, "m/84'/0'/0'"))
        assertEquals(listOf(InputSigningRefusal.OtherNetwork(0, "m/84'/1'/0'/0/6", keyIsTestnet = true)), refusals)
        assertEquals(emptyList<InputSigningRefusal>(), WalletSigningService.otherNetworkRefusals(spend(coin("m/84'/1'/0'/0/6")), SeedAccount(master, "m/84'/1'/0'")))
        // Nothing is looked for among the addresses here: the review has done that
        assertEquals(
            emptyList<InputSigningRefusal>(),
            WalletSigningService.otherNetworkRefusals(spend(coin("m/84'/1'/0'/0/6", declaredPath = null)), SeedAccount(master, "m/84'/0'/0'"))
        )
    }

    @Test
    fun anotherAddressTypeIsReportedWithTheWalletThatHasIt() {
        val psbt = spend(coin("m/86'/1'/0'/0/0", ScriptType.P2TR))
        assertEquals(
            PsbtNetworkMismatch(
                true, OpenWallet.SINGLE_KEY, AddressFormat.NATIVE_SEGWIT,
                KeysElsewhere.OtherAccount(AddressFormat.TAPROOT, null), "Taproot"
            ),
            single(psbt, wallet("Taproot", "m/86'/1'/0'"))
        )
    }
}
