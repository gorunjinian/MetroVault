package com.gorunjinian.metrovault.domain.service.scan

import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.SerializedXpub
import com.gorunjinian.metrovault.domain.service.bitcoin.isTestnetCoinType
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.DeterministicWallet.hardened
import com.gorunjinian.vaultovich.KeyPath

/**
 * What a scanned extended public key is to the open wallet. A match is always proven by deriving
 * the key from the wallet's seed; the key's origin only says where to look first.
 */
sealed interface KeyOwnership {
    /**
     * The open account's key. [issues] are what would still make a watch-only wallet built from
     * this scan disagree with this one.
     */
    data class WalletAccount(val issues: Set<KeyIssue>) : KeyOwnership

    /**
     * Derived from this wallet's seed at [path], which isn't the open account: another account, a
     * multisig cosigner key, or the master key itself.
     */
    data class SameSeed(val path: KeyPath, val issues: Set<KeyIssue>) : KeyOwnership

    /**
     * Its origin names this wallet's master fingerprint, but [path] gives a different key, and so
     * does every other path checked. A different passphrase doesn't explain it, since that changes
     * the fingerprint too: the origin was mistyped or forged.
     */
    data class ClaimMismatch(val path: KeyPath) : KeyOwnership

    /** Not derived from this wallet's seed at any path checked. */
    data object NotOurs : KeyOwnership
}

/** Why a key that is ours, or the scan it came in, would still not give what this wallet expects. */
enum class KeyIssue {
    /** Its version bytes are for the other network, so it would give that network's addresses. */
    NETWORK,

    /** Its descriptor or SLIP-132 version names another address type than the path it is at. */
    ADDRESS_TYPE,

    /**
     * Its origin names another fingerprint or path than the one it is at, so PSBTs built from it
     * would point signers at the wrong key.
     */
    ORIGIN,

    /** Its descriptor derives addresses outside the receive (0) and change (1) branches. */
    BRANCH,

    /**
     * The scan also holds a key that isn't from this wallet's seed. Several descriptors in one scan
     * describe one wallet, typically one for receiving and one for change, with keys from the same
     * master key (BIP-389), and a UR account's are all from its one master key (BCR-2023-019). So a
     * wallet built from the whole scan could receive, or take its change, at another key's addresses.
     */
    FOREIGN_KEY
}

data class KeyCheck(val key: ScannedExtendedKey, val ownership: KeyOwnership)

object ExtendedKeyChecker {

    /**
     * What each of one scan's [keys] is to the open single-sig [wallet], at the account it is on.
     * Each is derived on its own, but the open account's key also answers for the rest of the scan
     * (see [KeyIssue.FOREIGN_KEY]).
     */
    fun check(keys: List<ScannedExtendedKey>, wallet: SeedAccount): List<KeyCheck> {
        val search = Search(wallet)
        val checks = keys.map { KeyCheck(it, search.ownership(it)) }
        if (checks.none { it.ownership.isForeign }) return checks
        return checks.map { check ->
            val account = check.ownership as? KeyOwnership.WalletAccount ?: return@map check
            check.copy(ownership = KeyOwnership.WalletAccount(account.issues + KeyIssue.FOREIGN_KEY))
        }
    }

    /** Not from this wallet's seed, whatever its origin claims. */
    private val KeyOwnership.isForeign: Boolean
        get() = when (this) {
            is KeyOwnership.ClaimMismatch, KeyOwnership.NotOurs -> true
            is KeyOwnership.WalletAccount, is KeyOwnership.SameSeed -> false
        }

    /** One check's derivations, kept for the keys after it: an account export repeats paths. */
    private class Search(private val wallet: SeedAccount) {
        private val derived = HashMap<KeyPath, DeterministicWallet.ExtendedPublicKey>()

        private fun publicKeyAt(path: KeyPath) =
            derived.getOrPut(path) { wallet.master.derivePrivateKey(path).extendedPublicKey }

        fun ownership(key: ScannedExtendedKey): KeyOwnership {
            val scanned = SerializedXpub.read(key.xpub) ?: return KeyOwnership.NotOurs
            val origin = origin(key)

            if (scanned.matches(publicKeyAt(wallet.path))) {
                val issues = issues(key, scanned, origin, wallet.path, AddressKind.of(wallet.scriptType))
                return KeyOwnership.WalletAccount(issues)
            }

            val path = candidatePaths(scanned, origin)
                .filter { it != wallet.path }
                .firstOrNull { scanned.matches(publicKeyAt(it)) }
            if (path != null) {
                return KeyOwnership.SameSeed(path, issues(key, scanned, origin, path, AddressKind.ofPath(path)))
            }

            if (origin != null && origin.fingerprint == wallet.fingerprint) {
                return KeyOwnership.ClaimMismatch(origin.path)
            }
            return KeyOwnership.NotOurs
        }

        private fun issues(
            key: ScannedExtendedKey,
            scanned: SerializedXpub,
            origin: Origin?,
            foundAt: KeyPath,
            expectedKind: AddressKind?
        ): Set<KeyIssue> = buildSet {
            if (key.network != expectedNetwork(foundAt)) add(KeyIssue.NETWORK)
            val claimedKind = key.descriptorScript?.let(AddressKind::of) ?: AddressKind.ofVersion(scanned.prefix)
            if (expectedKind != null && claimedKind != null && claimedKind != expectedKind) add(KeyIssue.ADDRESS_TYPE)
            if (origin != null && (origin.fingerprint != wallet.fingerprint || origin.path != foundAt)) add(KeyIssue.ORIGIN)
            if (key.otherBranch != null) add(KeyIssue.BRANCH)
        }

        /** The coin type in a BIP-44-style path decides; any other path is on the wallet's network. */
        private fun expectedNetwork(path: KeyPath) = ScanNetwork.of(path.isTestnetCoinType() ?: wallet.isTestnet)
    }

    /** The origin a key claims; a fingerprint with no path claims the master key itself. */
    private class Origin(val fingerprint: Long, val path: KeyPath)

    private fun origin(key: ScannedExtendedKey): Origin? {
        val fingerprint = key.fingerprint?.toLongOrNull(16) ?: return null
        if (key.derivationPath == null) return Origin(fingerprint, KeyPath.empty)
        return key.originPath?.let { Origin(fingerprint, it) }
    }

    private fun candidatePaths(scanned: SerializedXpub, origin: Origin?): Sequence<KeyPath> = sequence {
        origin?.let { yield(it.path) }
        val child = scanned.childNumber
        when (scanned.depth) {
            0 -> yield(KeyPath.empty)
            3 -> if (DeterministicWallet.isHardened(child)) {
                for (purpose in SINGLE_SIG_PURPOSES) {
                    for (coin in COIN_TYPES) yield(KeyPath(listOf(hardened(purpose), hardened(coin), child)))
                }
            }
            4 -> if (child == hardened(1) || child == hardened(2)) {
                for (coin in COIN_TYPES) {
                    for (account in 0 until BIP48_ACCOUNTS_SEARCHED) {
                        yield(KeyPath(listOf(hardened(48), hardened(coin), hardened(account.toLong()), child)))
                    }
                }
            }
        }
    }.distinct()

    /** BIP-48 accounts tried for a depth-4 key with no origin. */
    const val BIP48_ACCOUNTS_SEARCHED = 10

    private val SINGLE_SIG_PURPOSES = listOf(84L, 86L, 49L, 44L)
    private val COIN_TYPES = listOf(0L, 1L)
}
