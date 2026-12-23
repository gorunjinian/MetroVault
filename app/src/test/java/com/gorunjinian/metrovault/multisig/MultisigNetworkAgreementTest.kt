package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Descriptor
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
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.TxId
import com.gorunjinian.vaultovich.TxIn
import com.gorunjinian.vaultovich.TxOut
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A multisig wallet is shown on one network, [MultisigConfig.isTestnet]: true when any cosigner has
 * a testnet xpub prefix or a testnet coin type in its path. The signer takes a key's network from
 * the coin type in the key's own cosigner path. In a setup that mixes networks the two disagree,
 * and the wallet would be shown as testnet while one of its keys signs as a mainnet key. A single
 * key can mix them too: a tpub at a 0' path. The gate refuses an input that such a key of this
 * phone's would sign. A path without a coin type, such as BIP-45's m/45', signs the same on either
 * network.
 */
class MultisigNetworkAgreementTest {

    private val validator = MultisigChangeValidator(MultisigAddressService())

    private inner class Signer(words: String, path: String) {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), ""))
        val fingerprint = BitcoinUtils.computeFingerprintLong(master.publicKey)
        val accountPath = KeyPath(path)
        val account = master.derivePrivateKey(accountPath).extendedPublicKey
        fun key(branch: Long, index: Long): PublicKey = account.derivePublicKey(listOf(branch, index)).publicKey
        fun claim(branch: Long, index: Long) = key(branch, index) to KeyPathWithMaster(fingerprint, accountPath.append(listOf(branch, index)))
        fun cosignerInfo(prefix: Int, isLocal: Boolean = false, isExternal: Boolean = false) = CosignerInfo(
            xpub = DeterministicWallet.encode(account, prefix),
            fingerprint = Descriptor.formatFingerprint(fingerprint),
            derivationPath = accountPath.asString('h').removePrefix("m/"),
            isLocal = isLocal,
            isExternal = isExternal,
        )
    }

    private val abandon = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val legal = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    private val payee = DeterministicWallet.generate(MnemonicCode.toSeed("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong".split(" "), ""))
        .derivePrivateKey(KeyPath("m/84'/0'/0'/0/0")).publicKey

    private fun config(vararg cosigners: CosignerInfo) = MultisigConfig(
        m = 2,
        n = cosigners.size,
        cosigners = cosigners.toList(),
        localKeyFingerprints = emptyList(),
        scriptType = MultisigScriptType.P2WSH,
        rawDescriptor = ""
    )

    /**
     * A spend of the 2-of-[members] coin at `branch/index`, declared for [claimed], after
     * [extraClaims] if any.
     */
    private fun spend(
        members: List<Signer>,
        branch: Long,
        index: Long,
        claimed: List<Signer> = members,
        extraClaims: Map<PublicKey, KeyPathWithMaster> = emptyMap(),
    ): Psbt {
        val witnessScript = Script.createMultiSigMofN(2, members.map { it.key(branch, index) }.sortedBy { it.value.toHex() })
        val prevTx = Transaction(
            2,
            listOf(TxIn(OutPoint(TxId(ByteVector32.Zeroes), 0xffffffffL), ByteVector.empty, 0xffffffffL)),
            listOf(TxOut(Satoshi(100_000), Script.pay2wsh(witnessScript))),
            0
        )
        val input = Input.WitnessInput.PartiallySignedWitnessInput(
            prevTx.txOut[0], prevTx, null, emptyMap(), extraClaims + claimed.associate { it.claim(branch, index) }, null, witnessScript,
            emptySet(), emptySet(), emptySet(), emptySet(), null, emptyMap(), null, emptyList()
        )
        val tx = Transaction(
            2,
            listOf(TxIn(OutPoint(prevTx, 0L), ByteVector.empty, 0xfffffffdL)),
            listOf(TxOut(Satoshi(99_000), Script.pay2wpkh(payee))),
            0
        )
        return Psbt(Global(0, tx, emptyList(), emptyList()), listOf(input), listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList())))
    }

    private fun mismatch(keyPath: String) = MultisigChangeValidator.Result.NetworkMismatch(0, walletIsTestnet = true, keyPath = keyPath)

    @Test
    fun aSetupThatMixesNetworksIsRefusedForOurMainnetKey() {
        // The other cosigner makes the wallet testnet; our key's path is a mainnet one
        val a = Signer(abandon, "m/48'/0'/0'/2'")
        val b = Signer(legal, "m/48'/1'/0'/2'")
        val setup = config(a.cosignerInfo(DeterministicWallet.xpub, isLocal = true), b.cosignerInfo(DeterministicWallet.tpub))

        assertEquals(mismatch("m/48h/0h/0h/2h"), validator.validate(spend(listOf(a, b), 1, 4), setup))
    }

    @Test
    fun aCosignerSeedScannedToSignCountsAsOurs() {
        val a = Signer(abandon, "m/48'/0'/0'/2'")
        val b = Signer(legal, "m/48'/1'/0'/2'")
        val setup = config(a.cosignerInfo(DeterministicWallet.xpub, isExternal = true), b.cosignerInfo(DeterministicWallet.tpub))

        assertEquals(mismatch("m/48h/0h/0h/2h"), validator.validate(spend(listOf(a, b), 0, 0), setup))
    }

    @Test
    fun theRefusalNamesOurKeysPathInTheSetupNotOneThePsbtClaims() {
        // An extra entry under our fingerprint, ahead of the real one, does not change the path shown
        val a = Signer(abandon, "m/48'/0'/0'/2'")
        val b = Signer(legal, "m/48'/1'/0'/2'")
        val setup = config(a.cosignerInfo(DeterministicWallet.xpub, isLocal = true), b.cosignerInfo(DeterministicWallet.tpub))
        val extra = mapOf(payee to KeyPathWithMaster(a.fingerprint, KeyPath("m/44'/1'/0'/0/0")))

        assertEquals(mismatch("m/48h/0h/0h/2h"), validator.validate(spend(listOf(a, b), 1, 4, extraClaims = extra), setup))
    }

    @Test
    fun tpubKeysAtAMainnetCoinTypeAreRefused() {
        // Every key agrees with every other, but each one mixes networks: the tpub prefixes show
        // the wallet as testnet, while our key signs at a mainnet path. Import accepts this setup
        val a = Signer(abandon, "m/48'/0'/0'/2'")
        val b = Signer(legal, "m/48'/0'/0'/2'")
        val setup = config(a.cosignerInfo(DeterministicWallet.tpub, isLocal = true), b.cosignerInfo(DeterministicWallet.tpub))

        assertEquals(mismatch("m/48h/0h/0h/2h"), validator.validate(spend(listOf(a, b), 0, 0), setup))
    }

    @Test
    fun xpubKeysAtATestnetCoinTypePass() {
        // The other way around: the 1' paths show the wallet as testnet whatever the prefixes say,
        // and our key signs at a testnet path, so the two agree
        val a = Signer(abandon, "m/48'/1'/0'/2'")
        val b = Signer(legal, "m/48'/1'/0'/2'")
        val setup = config(a.cosignerInfo(DeterministicWallet.xpub, isLocal = true), b.cosignerInfo(DeterministicWallet.xpub))

        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend(listOf(a, b), 0, 0), setup))
    }

    @Test
    fun tpubKeysAtAPathWithoutACoinTypePass() {
        // Shown as testnet by the tpub prefix. m/45' has no coin type, so our key signs the same
        // on either network
        val a = Signer(abandon, "m/45'")
        val b = Signer(legal, "m/45'")
        val setup = config(a.cosignerInfo(DeterministicWallet.tpub, isLocal = true), b.cosignerInfo(DeterministicWallet.tpub))

        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend(listOf(a, b), 0, 0), setup))
    }

    @Test
    fun ourKeyAtAPathWithoutACoinTypePassesInASetupThatMixesNetworks() {
        val a = Signer(abandon, "m/45'")
        val b = Signer(legal, "m/48'/1'/0'/2'")
        val setup = config(a.cosignerInfo(DeterministicWallet.xpub, isLocal = true), b.cosignerInfo(DeterministicWallet.tpub))

        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend(listOf(a, b), 0, 0), setup))
    }

    @Test
    fun oneNetworkPasses() {
        // The same m/45' keys with mainnet prefixes, and BIP-48 setups on either network
        val a45 = Signer(abandon, "m/45'")
        val b45 = Signer(legal, "m/45'")
        assertEquals(
            MultisigChangeValidator.Result.Valid,
            validator.validate(spend(listOf(a45, b45), 0, 0), config(a45.cosignerInfo(DeterministicWallet.xpub, isLocal = true), b45.cosignerInfo(DeterministicWallet.xpub)))
        )
        for ((coinType, prefix) in listOf(0 to DeterministicWallet.xpub, 1 to DeterministicWallet.tpub)) {
            val a = Signer(abandon, "m/48'/$coinType'/0'/2'")
            val b = Signer(legal, "m/48'/$coinType'/0'/2'")
            assertEquals(
                "coin type $coinType",
                MultisigChangeValidator.Result.Valid,
                validator.validate(spend(listOf(a, b), 1, 2), config(a.cosignerInfo(prefix, isLocal = true), b.cosignerInfo(prefix)))
            )
        }
    }

    @Test
    fun onlyKeysThisPhoneSignsWithCount() {
        // The off-network cosigner is held elsewhere, and our key's path agrees with the wallet
        val a = Signer(abandon, "m/48'/1'/0'/2'")
        val b = Signer(legal, "m/48'/0'/0'/2'")
        val setup = config(a.cosignerInfo(DeterministicWallet.tpub, isLocal = true), b.cosignerInfo(DeterministicWallet.xpub))
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend(listOf(a, b), 0, 0), setup))

        // Our key is off the wallet's network, but the input names only the other cosigner
        val mixed = config(b.cosignerInfo(DeterministicWallet.xpub, isLocal = true), a.cosignerInfo(DeterministicWallet.tpub))
        assertEquals(MultisigChangeValidator.Result.Valid, validator.validate(spend(listOf(a, b), 0, 0, claimed = listOf(a)), mixed))
    }
}
