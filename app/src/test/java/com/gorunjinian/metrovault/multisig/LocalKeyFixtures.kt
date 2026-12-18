package com.gorunjinian.metrovault.multisig

import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseRule
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseSeeds
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath

/** Keys and setups for the tests of which multisig cosigners are saved keys. Public BIP-39 vectors only. */
internal object LocalKeyVectors {
    const val ABANDON = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    const val LEGAL = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    const val ZOO = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"
    const val STRANGER = "letter advice cage absurd amount doctor acoustic avoid letter advice cage above"
    const val PASSPHRASE = "throwaway passphrase 7"

    /** 2-of-3 wsh(sortedmulti) of ABANDON, LEGAL and ZOO at m/48'/0'/0'/2': receive address 0. */
    const val HONEST_FIRST_ADDRESS = "bc1qea2gkgeszr7wm66x2ejkgdxm9nhg9462sszn75zmkhazev0t02vs70kkll"

    /** The same with STRANGER's key in ABANDON's place: an address ABANDON's key has no part in. */
    const val FORGED_FIRST_ADDRESS = "bc1q6ufywgsc50lv78rp6q0ag3vdh9637vw8h275aa82lyp58e36xm9su76h6r"

    val ACCOUNT_0: KeyPath = KeyPath("m/48'/0'/0'/2'")
    val ACCOUNT_1: KeyPath = KeyPath("m/48'/0'/1'/2'")

    fun wsh(vararg keys: String) = "wsh(sortedmulti(2,${keys.joinToString(",")}))"

    /** As the import screen parses it: cosigners with a saved key's fingerprint come out local. */
    fun parseSetup(text: String, savedFingerprints: List<String>): MultisigConfig =
        when (val result = MultisigDescriptorParser().parse(text, savedFingerprints)) {
            is Result.Success -> result.value.config
            is Result.Error -> throw AssertionError("premise: the setup parses: ${result.error}")
        }
}

/** [rule] PRE_V4 makes the seed as MetroVault up to v3.9.5 did (#111). */
internal class TestSeed(val phrase: String, passphrase: String = "", rule: PassphraseRule = PassphraseRule.BIP39) {
    val words = phrase.split(" ")
    val seedHex = PassphraseSeeds.seed(words, passphrase, rule).toHexString()
    val baseSeedHex = PassphraseSeeds.seed(words, "", PassphraseRule.BIP39).toHexString()
    val master = DeterministicWallet.generate(PassphraseSeeds.seed(words, passphrase, rule))
    val fingerprint = Descriptor.formatFingerprint(BitcoinUtils.computeFingerprintLong(master.publicKey))

    fun xpub(path: KeyPath = LocalKeyVectors.ACCOUNT_0, prefix: Int = DeterministicWallet.xpub): String =
        DeterministicWallet.encode(master.derivePrivateKey(path).extendedPublicKey, prefix)

    /** The key as a coordinator lists it. */
    fun key(origin: String = "48h/0h/0h/2h", xpub: String = xpub(), children: String = "/<0;1>/*") =
        "[$fingerprint/$origin]$xpub$children"

    /**
     * This seed saved on the phone. With [savePassphrase] false the key keeps only its base seed,
     * as it does when its wallets ask for the passphrase; its fingerprint is the full one.
     */
    fun saved(keyId: String, savePassphrase: Boolean = true) =
        WalletKeys(keyId, phrase, if (savePassphrase) seedHex else baseSeedHex, fingerprint, "Key 1")
}
