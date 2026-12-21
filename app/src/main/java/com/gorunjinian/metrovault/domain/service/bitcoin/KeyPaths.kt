package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath

/**
 * The network this path's coin type, its second element (BIP-44), is for: true for testnet's 1',
 * which every test network uses, false for mainnet's 0', null when it is neither.
 */
internal fun KeyPath.isTestnetCoinType(): Boolean? = when (path.getOrNull(1)) {
    DeterministicWallet.hardened(0) -> false
    DeterministicWallet.hardened(1) -> true
    else -> null
}

/** Whether this path's coin type is [testnet]'s, or else mainnet's. Neither for a path without one. */
internal fun KeyPath.isOnNetwork(testnet: Boolean): Boolean = isTestnetCoinType() == testnet

/** This path with the coin type of the other network, or null when it has neither network's. */
internal fun KeyPath.onOtherNetwork(): KeyPath? {
    val testnet = isTestnetCoinType() ?: return null
    return KeyPath(path.toMutableList().also { it[1] = DeterministicWallet.hardened(if (testnet) 0 else 1) })
}

/**
 * The `branch/index` of this path when it is an address of the account at [accountPath]: branch 0
 * (receive) or 1 (change) and an unhardened index right below it. Null for any other path. The
 * index is not bounded: a coin at a deep index is still the wallet's own.
 */
internal fun KeyPath.addressUnder(accountPath: KeyPath): Pair<Long, Long>? {
    val account = accountPath.path
    if (path.size != account.size + 2 || path.subList(0, account.size) != account) return null
    val (branch, index) = path.takeLast(2)
    return if (branch in 0L..1L && !DeterministicWallet.isHardened(index)) branch to index else null
}
