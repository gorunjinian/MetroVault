package com.gorunjinian.metrovault.feature.scan

import com.gorunjinian.metrovault.domain.service.scan.KeyAddresses
import com.gorunjinian.metrovault.domain.service.scan.KeyCheck
import com.gorunjinian.metrovault.domain.service.scan.KeyDetailsReason
import com.gorunjinian.metrovault.domain.service.scan.KeyIssue
import com.gorunjinian.metrovault.domain.service.scan.KeyOwnership
import com.gorunjinian.metrovault.domain.service.scan.ScanNetwork
import com.gorunjinian.metrovault.domain.service.scan.ScannedExtendedKey
import com.gorunjinian.vaultovich.DeterministicWallet.hardened
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.ScriptType

/**
 * The open wallet, as the key-check screen names it.
 *
 * @property accountPath The open account, which a matching key sits at
 * @property fingerprint The loaded master fingerprint, lowercase hex: with the session passphrase,
 *   if there is one, like the key check itself
 */
class CheckedWallet(val name: String, val accountPath: KeyPath, val fingerprint: String)

/** How a verdict is drawn: its card color and icon. */
enum class KeyVerdictTone {
    /** The open account's key, nothing wrong. */
    MATCH,

    /** The open account's key, with something that would still make a watch-only wallet disagree. */
    CAUTION,

    /** From this seed, at another path. */
    INFO,

    /** Not from this seed. */
    NOT_OURS,

    /** Claims this wallet's fingerprint, but is another key. */
    MISMATCH
}

/**
 * What the key-check screen says about one key.
 *
 * @property issues One line per [KeyIssue], each saying what would go wrong
 */
data class KeyVerdict(
    val tone: KeyVerdictTone,
    val title: String,
    val body: String,
    val issues: List<String> = emptyList()
)

fun KeyCheck.verdict(wallet: CheckedWallet): KeyVerdict = when (val ownership = ownership) {
    is KeyOwnership.WalletAccount -> {
        val account = "the account key of \"${wallet.name}\" at ${wallet.accountPath}"
        val issues = issueLines(ownership.issues, wallet.accountPath, wallet)
        if (issues.isEmpty()) {
            KeyVerdict(
                KeyVerdictTone.MATCH,
                "Matches this wallet",
                "It's $account. A watch-only wallet built from it shows this wallet's addresses."
            )
        } else {
            KeyVerdict(KeyVerdictTone.CAUTION, "This wallet's key, but…", "It's $account, but:", issues)
        }
    }
    is KeyOwnership.SameSeed -> KeyVerdict(
        KeyVerdictTone.INFO,
        "From this wallet's seed",
        sameSeedBody(ownership.path, wallet),
        issueLines(ownership.issues, ownership.path, wallet)
    )
    is KeyOwnership.ClaimMismatch -> {
        val claimed = if (ownership.path.path.isEmpty()) "master key" else "key at ${ownership.path}"
        KeyVerdict(
            KeyVerdictTone.MISMATCH,
            "Doesn't match its origin",
            "Its origin says it's this wallet's $claimed (${wallet.fingerprint.uppercase()}), but that key is a " +
                "different one. The origin was mistyped or forged, so don't build a watch-only wallet from it."
        )
    }
    KeyOwnership.NotOurs -> KeyVerdict(
        KeyVerdictTone.NOT_OURS,
        "Not from this wallet",
        "It doesn't come from this wallet's seed, at its origin or at any standard path."
    )
}

private fun sameSeedBody(path: KeyPath, wallet: CheckedWallet): String {
    val uses = "\"${wallet.name}\" uses ${wallet.accountPath}"
    return when {
        path.path.isEmpty() -> "It's the master key of this wallet's seed. $uses."
        path.path.first() == hardened(48) -> "It's a multisig cosigner key of this wallet's seed, at $path. $uses."
        else -> "It's another key of this wallet's seed, at $path. $uses, so a watch-only wallet built " +
            "from this key shows other addresses."
    }
}

/** Issues in a fixed order, so the lines don't move around between keys. */
private fun KeyCheck.issueLines(issues: Set<KeyIssue>, foundAt: KeyPath, wallet: CheckedWallet): List<String> =
    KeyIssue.entries.filter { it in issues }.map { issueLine(it, key, foundAt, wallet) }

private fun issueLine(issue: KeyIssue, key: ScannedExtendedKey, foundAt: KeyPath, wallet: CheckedWallet): String =
    when (issue) {
        KeyIssue.NETWORK -> {
            val other = if (key.network == ScanNetwork.MAINNET) "testnet" else "mainnet"
            val network = networkName(key.network)
            "It's encoded for $network, so a watch-only wallet built from it shows $network addresses, not $other ones."
        }
        KeyIssue.ADDRESS_TYPE -> {
            val claimed = key.claimedAddressType()
            val expected = addressTypeAt(foundAt)
            if (claimed != null && expected != null) {
                "It's labeled for $claimed addresses, but its path is for $expected ones, so a watch-only " +
                    "wallet would show other addresses."
            } else {
                "It's labeled for another address type than its path is for, so a watch-only wallet would " +
                    "show other addresses."
            }
        }
        KeyIssue.ORIGIN ->
            "Its origin says ${key.originText()}, but it's ${originText(wallet.fingerprint, foundAt)}. " +
                "PSBTs built from it would point signers at the wrong key."
        KeyIssue.BRANCH ->
            "It derives addresses at /${key.childPath}, outside the receive (0) and change (1) branches, " +
                "so a watch-only wallet would show other addresses."
        KeyIssue.FOREIGN_KEY ->
            "This QR code also holds a key that isn't from this wallet. A watch-only wallet built from the " +
                "whole code could show addresses this wallet can't spend from."
    }

/**
 * One labeled line under a verdict, describing the scanned key itself.
 *
 * @property isCode Compared character by character, so drawn in a fixed-width font
 */
data class KeyFact(val label: String, val value: String, val isCode: Boolean = false)

/** The scanned key as it was written: what it is, and what it claims about itself. */
fun ScannedExtendedKey.facts(): List<KeyFact> = listOfNotNull(
    KeyFact("Key", shortKey(xpub), isCode = true),
    originText()?.let { KeyFact("Origin", it, isCode = true) } ?: KeyFact("Origin", "Not given"),
    KeyFact("Network", networkName(network).replaceFirstChar { it.uppercase() }),
    KeyFact("Type", claimedAddressType() ?: "Not stated"),
    childPath?.let { KeyFact("Derives", "/$it") }
)

/**
 * The key checks in the order the screen shows them: the verdict that matters most first (the
 * open account's key, else the worst problem), and the rest folded away.
 *
 * @property shown Always visible: the first verdict, any other match or forged origin, and next to
 *   a match any key that isn't from this wallet, since the match is cautioned about it
 * @property more Folded under [moreKeysLabel]
 */
class KeyCheckLayout(val shown: List<KeyCheck>, val more: List<KeyCheck>)

fun arrangeKeyChecks(checks: List<KeyCheck>): KeyCheckLayout {
    val sorted = checks.sortedBy { it.ownership.rank }
    if (sorted.isEmpty()) return KeyCheckLayout(emptyList(), emptyList())
    val hasMatch = sorted.first().ownership is KeyOwnership.WalletAccount
    val (alsoShown, more) = sorted.drop(1).partition {
        when (it.ownership) {
            is KeyOwnership.WalletAccount, is KeyOwnership.ClaimMismatch -> true
            KeyOwnership.NotOurs -> hasMatch
            is KeyOwnership.SameSeed -> false
        }
    }
    return KeyCheckLayout(listOf(sorted.first()) + alsoShown, more)
}

private val KeyOwnership.rank: Int
    get() = when (this) {
        is KeyOwnership.WalletAccount -> 0
        is KeyOwnership.ClaimMismatch -> 1
        KeyOwnership.NotOurs -> 2
        is KeyOwnership.SameSeed -> 3
    }

/** The line that unfolds [more]. */
fun moreKeysLabel(more: List<KeyCheck>): String {
    val count = if (more.size == 1) "1 more key" else "${more.size} more keys"
    return when {
        more.all { it.ownership is KeyOwnership.SameSeed } -> "$count from this seed"
        more.all { it.ownership == KeyOwnership.NotOurs } -> "$count, not from this wallet"
        else -> count
    }
}

/** Said once above the details of keys no wallet checked, saying why and how to check them. */
fun keyDetailsNote(reason: KeyDetailsReason, several: Boolean): String = when (reason) {
    KeyDetailsReason.NO_WALLET_CAN_CHECK -> if (several) {
        "Add a single-signature wallet on their network to see if they're yours."
    } else {
        "Add a single-signature wallet on its network to see if it's yours."
    }
    KeyDetailsReason.NO_WALLET_HAS_FINGERPRINT -> if (several) {
        "None of your wallets have the fingerprints these keys name. To check them anyway, open a wallet " +
            "and scan them with that wallet's Scan button."
    } else {
        "None of your wallets have the fingerprint this key names. To check it anyway, open a wallet and " +
            "scan it with that wallet's Scan button."
    }
}

/** Why a key's own first addresses can't be shown, or null when they can. */
fun KeyAddresses.unshownReason(): String? = when (this) {
    is KeyAddresses.Derived -> null
    KeyAddresses.UnknownType -> "This key doesn't say which address type it's for, so its addresses can't be shown."
    KeyAddresses.Multisig ->
        "This is a multisig cosigner key. Its addresses depend on the other cosigners' keys too, so they " +
            "can't be shown from it alone."
    is KeyAddresses.OtherBranch ->
        "It derives addresses at /$childPath, outside the receive (0) and change (1) branches, so they aren't shown."
    KeyAddresses.Unreadable -> "This key couldn't be read, so its addresses can't be shown."
}

/**
 * Where the key's address at [branch]/[index] sits: under the origin path it names, else relative
 * to the key itself.
 */
fun ScannedExtendedKey.addressPath(branch: Int, index: Int = 0): String {
    val origin = derivationPath?.let { runCatching { KeyPath(it.replace('H', 'h')) }.getOrNull() }
    return if (origin == null || origin.path.isEmpty()) "…/$branch/$index" else "$origin/$branch/$index"
}

/** "1 more key", "3 more keys": the line that unfolds keys shown without a wallet. */
fun moreKeysLabel(count: Int): String = if (count == 1) "1 more key" else "$count more keys"

/**
 * The address type the key is labeled for: by its descriptor, else by its SLIP-132 version
 * (`zpub`, `Ypub`, …). Null for a plain `xpub` or `tpub`, which names none. The same order the
 * key check compares them in.
 */
fun ScannedExtendedKey.claimedAddressType(): String? =
    descriptorScript?.let { addressTypeName(it) } ?: when (xpub.take(4)) {
        "zpub", "vpub" -> "Native SegWit"
        "ypub", "upub" -> "Nested SegWit"
        "Zpub", "Vpub" -> "Native SegWit multisig"
        "Ypub", "Upub" -> "Nested SegWit multisig"
        else -> null
    }

/** The address type a standard path is for, or null when no standard assigns one. */
fun addressTypeAt(path: KeyPath): String? = when (path.path.firstOrNull()) {
    hardened(44) -> "Legacy"
    hardened(49) -> "Nested SegWit"
    hardened(84) -> "Native SegWit"
    hardened(86) -> "Taproot"
    hardened(48) -> when (path.path.getOrNull(3)) {
        hardened(1) -> "Nested SegWit multisig"
        hardened(2) -> "Native SegWit multisig"
        else -> null
    }
    else -> null
}

private fun addressTypeName(script: ScriptType): String = when (script) {
    ScriptType.P2PKH -> "Legacy"
    ScriptType.P2SH_P2WPKH -> "Nested SegWit"
    ScriptType.P2WPKH -> "Native SegWit"
    ScriptType.P2TR -> "Taproot"
}

/** The origin the key claims, `[73c5da0a/84'/0'/0']`, or null when it has none. */
fun ScannedExtendedKey.originText(): String? {
    val fingerprint = fingerprint ?: return null
    val path = derivationPath ?: return "[$fingerprint]"
    val parsed = runCatching { KeyPath(path.replace('H', 'h')) }.getOrNull()
    return if (parsed == null) "[$fingerprint/$path]" else originText(fingerprint, parsed)
}

/** `[73c5da0a/84'/0'/0']`; a master key's origin is the fingerprint alone. */
fun originText(fingerprint: String, path: KeyPath): String =
    if (path.path.isEmpty()) "[$fingerprint]" else "[$fingerprint/${path.toString().removePrefix("m/")}]"

/** Enough of a key to tell it apart: its first 12 and last 8 characters. */
fun shortKey(xpub: String): String = if (xpub.length <= 24) xpub else "${xpub.take(12)}…${xpub.takeLast(8)}"

private fun networkName(network: ScanNetwork): String = when (network) {
    ScanNetwork.MAINNET -> "mainnet"
    ScanNetwork.TESTNET -> "testnet"
    ScanNetwork.REGTEST -> "regtest"
}
