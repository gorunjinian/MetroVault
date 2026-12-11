package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.core.util.hexToByteArray
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatch
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatcher
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath

/** What the keys saved on this phone are to a multisig setup's cosigners ([LocalCosigners.check]). */
sealed interface LocalCosignerCheck {

    /**
     * Every cosigner that has a saved key's fingerprint is that key: its seed gives the extended
     * public key the setup lists, at the path it lists. [config] marks exactly those cosigners
     * local, each with its key's id, and lists their fingerprints as its local keys.
     */
    data class Proven(val config: MultisigConfig) : LocalCosignerCheck

    /**
     * [cosigner] has the fingerprint of a key saved on this phone, but that key's seed doesn't give
     * the extended public key the setup lists for it at its path. A passphrase can't explain this,
     * since it would change the fingerprint too: the setup lists another key, or another path.
     */
    data class WrongKey(val cosigner: CosignerInfo) : LocalCosignerCheck {
        /**
         * For the user, worded as a scanned seed's [CosignerSeedMatch.WrongKey] is. The path is
         * written by the app from the one it read, never copied from the setup's text, which may
         * say anything; a path that doesn't read as one is left out.
         */
        val message: String
            get() = "Key ${cosigner.fingerprint.trim().uppercase()} is saved on this phone, but it doesn't " +
                "give the public key this setup lists for it${pathText()}. Check the setup with your coordinator."

        private fun pathText(): String {
            val path = runCatching { KeyPath(cosigner.derivationPath.trim().replace('H', 'h')) }.getOrNull()
            // A BIP-32 depth is one byte
            return if (path == null || path.path.isEmpty() || path.path.size > 255) "" else " at ${path.asString('h')}"
        }
    }

    /**
     * [key] has [cosigner]'s fingerprint but holds only its base seed, as a key whose wallets ask
     * for the passphrase does, and no passphrase was entered for it this session. It can be
     * checked once its passphrase is ([PassphraseManager.setKeyPassphrase]). Meanwhile [config]
     * marks local only the cosigners proven so far.
     */
    data class NeedsPassphrase(
        val key: PassphraseManager.KeyPassphraseInfo,
        val cosigner: CosignerInfo,
        val config: MultisigConfig
    ) : LocalCosignerCheck
}

/**
 * Decides which of a multisig setup's cosigners are keys saved on this phone. A fingerprint only
 * says which saved key to try: it is four bytes, which a setup can list beside any key. A cosigner
 * is a saved key's only when the key's seed derives exactly the extended public key the setup
 * lists, at the path it lists, which [CosignerSeedMatcher] decides as it does for a scanned seed.
 * Otherwise the wallet would show "Local" for a key it doesn't hold, and its addresses would not
 * need this phone's key at all.
 */
internal object LocalCosigners {

    /**
     * Checks [config]'s cosigners against [keys], the vault's saved keys. A key's seed is its
     * stored one, which is the full seed unless its wallets ask for the passphrase, or else
     * [sessionSeed] for its id: the seed with the passphrase entered this session, if any.
     *
     * A key that gives another xpub is [LocalCosignerCheck.WrongKey], whatever else the setup
     * holds; a key that can't be checked yet is [LocalCosignerCheck.NeedsPassphrase].
     */
    fun check(
        config: MultisigConfig,
        keys: List<WalletKeys>,
        sessionSeed: (keyId: String) -> String?
    ): LocalCosignerCheck {
        var wrongKey: CosignerInfo? = null
        var locked: Pair<WalletKeys, CosignerInfo>? = null
        val cosigners = config.cosigners.map { cosigner ->
            val matches = keys.filter { it.fingerprint.equals(cosigner.fingerprint.trim(), ignoreCase = true) }
                .map { key -> key to match(key, cosigner, sessionSeed(key.keyId)) }
            val proven = matches.firstOrNull { it.second is CosignerSeedMatch.Found }?.first
            if (proven != null) return@map cosigner.copy(isLocal = true, keyId = proven.keyId)

            val needsPassphrase = matches.firstOrNull { it.second is CosignerSeedMatch.NotACosigner }?.first
            when {
                needsPassphrase != null -> if (locked == null) locked = needsPassphrase to cosigner
                matches.isNotEmpty() -> if (wrongKey == null) wrongKey = cosigner
            }
            cosigner.copy(isLocal = false, keyId = null)
        }
        wrongKey?.let { return LocalCosignerCheck.WrongKey(it) }
        val checked = config.copy(
            cosigners = cosigners,
            localKeyFingerprints = cosigners.filter { it.isLocal }.map { it.fingerprint.trim().lowercase() }
        )
        return locked?.let { (key, cosigner) -> LocalCosignerCheck.NeedsPassphrase(passphraseInfo(key), cosigner, checked) }
            ?: LocalCosignerCheck.Proven(checked)
    }

    /** Whether [key] is [cosigner], read from its stored seed or else from [sessionSeed]. */
    fun proves(key: WalletKeys, cosigner: CosignerInfo, sessionSeed: String?): Boolean =
        key.fingerprint.equals(cosigner.fingerprint.trim(), ignoreCase = true) &&
            match(key, cosigner, sessionSeed) is CosignerSeedMatch.Found

    /**
     * [CosignerSeedMatcher.match] of [cosigner] alone, from [key]'s stored seed and then from
     * [sessionSeed]. A seed whose fingerprint isn't the key's (a base seed, or a session seed from
     * another passphrase) proves nothing either way: then the result is
     * [CosignerSeedMatch.NotACosigner].
     */
    private fun match(key: WalletKeys, cosigner: CosignerInfo, sessionSeed: String?): CosignerSeedMatch {
        for (seedHex in listOfNotNull(key.bip39Seed, sessionSeed)) {
            val master = masterOf(seedHex) ?: continue
            val match = CosignerSeedMatcher.match(master, listOf(cosigner))
            if (match !is CosignerSeedMatch.NotACosigner) return match
        }
        return CosignerSeedMatch.NotACosigner(key.fingerprint.lowercase())
    }

    /** The master key of a hex seed, or null when it isn't one; the seed bytes are wiped. */
    private fun masterOf(seedHex: String): DeterministicWallet.ExtendedPrivateKey? {
        val seed = runCatching { seedHex.hexToByteArray() }.getOrNull() ?: return null
        return try {
            // The ByteArray overload hashes the seed in place, so zeroing it leaves no copy behind
            runCatching { DeterministicWallet.generate(seed) }.getOrNull()
        } finally {
            seed.fill(0)
        }
    }

    private fun passphraseInfo(key: WalletKeys) = PassphraseManager.KeyPassphraseInfo(
        keyId = key.keyId,
        label = key.label.ifEmpty { "Key ${key.fingerprint.take(8)}" },
        fingerprint = key.fingerprint,
        mnemonic = key.mnemonic.split(" ")
    )
}
