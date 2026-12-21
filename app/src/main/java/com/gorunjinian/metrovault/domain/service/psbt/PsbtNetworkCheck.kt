package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.KeysElsewhere
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.addressUnder
import com.gorunjinian.metrovault.domain.service.bitcoin.isOnNetwork
import com.gorunjinian.metrovault.domain.service.bitcoin.onOtherNetwork
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentWalletService
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.silentpayments.Bip374Fields
import com.gorunjinian.vaultovich.silentpayments.SilentPaymentSpending
import com.gorunjinian.vaultovich.silentpayments.silentPaymentTweak

/** Whether this input spends a received silent payment; a malformed tweak counts as one. */
internal val Input.hasSilentPaymentTweak: Boolean
    get() = unknown.any { it.key.size() == 1 && it.key[0] == Bip374Fields.PSBT_IN_SP_TWEAK }

/** Input [inputIndex] needs the key at [keyPath] below the master key with this [fingerprint]. */
internal data class InputKey(val inputIndex: Int, val fingerprint: Long, val keyPath: KeyPath)

/**
 * Whether a PSBT is for the network a single-key wallet isn't set to.
 *
 * Nothing in a PSBT says which network it is on (BIP-174). The only hint is the coin type of the key
 * paths it declares, and the coordinator writes those, so this never takes the hint alone: an input
 * counts only when the wallet's seed really gives the declared key at the declared path, and the
 * output it spends is locked to that key. An input that declares no key of the wallet's can be
 * proven the other way around, by finding its script among the wallet's addresses on the other
 * network.
 *
 * The answer only ever refuses or explains. It must never pick the network a transaction is shown
 * or signed on: someone practicing on testnet could then be handed a mainnet transaction.
 *
 * @param account The wallet's account, whose coin type is the network it is set to
 */
internal class PsbtNetworkCheck(private val account: SeedAccount) {
    private val otherAccountPath = account.path.onOtherNetwork()

    /**
     * The inputs of [psbt] that need this seed's keys on the other network, when none of its inputs
     * is the wallet's on its own. Empty otherwise: a PSBT with an input this wallet signs belongs in
     * its review, and the signer refuses the others one by one ([DeclaredKeys.onOtherNetwork]).
     *
     * @param searchAddresses Whether to also look through the wallet's addresses when no input
     *   proves a key, which takes thousands of derivations
     */
    fun otherNetworkKeys(psbt: Psbt, searchAddresses: Boolean = true): List<InputKey> {
        val found = mutableListOf<InputKey>()
        val undecided = mutableListOf<IndexedValue<Input>>()
        for (indexed in psbt.inputs.withIndex()) {
            if (indexed.value.isFinalized) continue
            when (val holder = holderOf(indexed.value)) {
                KeyHolder.ThisNetwork -> return emptyList()
                is KeyHolder.OtherNetwork -> found += InputKey(indexed.index, account.fingerprint, holder.keyPath)
                KeyHolder.Undecided -> undecided += indexed
            }
        }
        return when {
            found.isEmpty() -> if (searchAddresses) searchOtherNetwork(psbt, undecided) else emptyList()
            signsAny(psbt, undecided) -> emptyList()
            else -> found
        }
    }

    /**
     * Where [keys] are if the wallet would not use them on their own network either: at another
     * address type or account, or at a multisig cosigner's path. Null when it would use one of them,
     * since the review then says what is wrong with the rest.
     */
    fun elsewhere(keys: List<InputKey>): KeysElsewhere? {
        if (keys.isEmpty() || keys.any { isOwnOnOtherNetwork(it.keyPath) }) return null
        val path = keys.first().keyPath
        val neededFormat = AddressFormat.of(path)?.takeUnless { it.isSilentPayment }
        val neededAccount = path.path.getOrNull(2)
            ?.takeIf { DeterministicWallet.isHardened(it) && path.addressUnder(KeyPath(path.path.take(3))) != null }
            ?.let { (it - DeterministicWallet.hardenedKeyIndex).toInt() }
        if (neededFormat == null || neededAccount == null) return KeysElsewhere.OtherKey
        return KeysElsewhere.OtherAccount(
            format = neededFormat.takeIf { it != account.format },
            account = neededAccount.takeIf { it != account.number },
        )
    }

    /** Whether the wallet would use the key at [path] once switched to the other network. */
    private fun isOwnOnOtherNetwork(path: KeyPath): Boolean =
        if (account.format?.isSilentPayment == true) path == otherSpendPath else otherAccountPath?.let(path::addressUnder) != null

    private val otherSpendPath: KeyPath
        get() = KeyPath(DerivationPaths.silentPaymentSpend(account.number, !account.isTestnet))

    /** What an input proves about its key. */
    private sealed interface KeyHolder {
        /** The seed gives it, at a path that isn't on the other network. */
        data object ThisNetwork : KeyHolder
        data class OtherNetwork(val keyPath: KeyPath) : KeyHolder

        /** The input declares no key under the wallet's fingerprint, or the seed gives none of them. */
        data object Undecided : KeyHolder
    }

    private fun holderOf(input: Input): KeyHolder {
        if (input.hasSilentPaymentTweak) return holderOfSilentPayment(input)
        val proven = DeclaredKeys.proven(input, account).toList()
        if (proven.any { (path, _) -> !path.isOnNetwork(!account.isTestnet) }) return KeyHolder.ThisNetwork
        val locked = proven.firstOrNull { (_, key) -> DeclaredKeys.isLockedTo(input, key) }
        return locked?.let { KeyHolder.OtherNetwork(it.first) } ?: KeyHolder.Undecided
    }

    /**
     * As [holderOf], for an input that spends a received silent payment. No path names its key, but
     * the wallet's spend key plus the tweak gives the output's key on one network only, which proves
     * it as well as a path does.
     */
    private fun holderOfSilentPayment(input: Input): KeyHolder {
        if (account.format?.isSilentPayment != true) return KeyHolder.Undecided

        fun spends(testnet: Boolean) = runCatching {
            val spendKey = SilentPaymentWalletService.deriveKeys(account.master, account.number, testnet).spendPrivateKey
            val tweak = checkNotNull(input.silentPaymentTweak)
            val script = checkNotNull(PsbtUtils.getInputScriptPubKey(input))
            SilentPaymentSpending.deriveSpendingPrivateKey(spendKey, tweak).xOnlyPublicKey() ==
                Script.pay2trOutputKey(Script.parse(script))
        }.getOrDefault(false)

        return when {
            spends(account.isTestnet) -> KeyHolder.ThisNetwork
            spends(!account.isTestnet) -> KeyHolder.OtherNetwork(otherSpendPath)
            else -> KeyHolder.Undecided
        }
    }

    /**
     * Whether the signer still finds a key on the wallet's network for one of [inputs] of [psbt],
     * whose declared keys proved nothing: by its sweep of other standard paths, or among the addresses.
     */
    private fun signsAny(psbt: Psbt, inputs: List<IndexedValue<Input>>): Boolean {
        val ordinary = inputs.filterNot { it.value.hasSilentPaymentTweak }
        val keys = PsbtKeyResolver(psbt, account)
        return ordinary.any { keys.declared(it.value) != null } || search(ordinary, account.path, account.key).isNotEmpty()
    }

    /**
     * The inputs that pay to the wallet's addresses on the other network, when none is the wallet's
     * on its own. Only inputs that declare nothing under the wallet's fingerprint: what one declares
     * wrongly is the coordinator's mistake, which the signer reports.
     */
    private fun searchOtherNetwork(psbt: Psbt, inputs: List<IndexedValue<Input>>): List<InputKey> {
        val path = otherAccountPath ?: return emptyList()
        val unnamed = inputs.filter { (_, input) ->
            !input.hasSilentPaymentTweak && DeclaredKeys.declared(input, account.fingerprint).none()
        }
        val paths = search(unnamed, path, account.master.derivePrivateKey(path))
        if (paths.isEmpty() || signsAny(psbt, inputs)) return emptyList()
        return unnamed.mapNotNull { (index, input) ->
            paths[PsbtUtils.getInputScriptPubKey(input)]?.let { InputKey(index, account.fingerprint, it) }
        }
    }

    /** The output scripts [inputs] spend that are addresses of the account [key] at [path], with each one's key path. */
    private fun search(
        inputs: List<IndexedValue<Input>>,
        path: KeyPath,
        key: DeterministicWallet.ExtendedPrivateKey,
    ): Map<ByteVector, KeyPath> {
        // A silent payment wallet has no addresses to look through: its outputs are one-off keys
        val scriptType = account.format?.scriptType ?: return emptyMap()
        val scripts = inputs.mapNotNullTo(HashSet()) { PsbtUtils.getInputScriptPubKey(it.value) }
        return AddressService().findScripts(scripts, key.extendedPublicKey, scriptType).mapNotNull { (script, match) ->
            match.index?.let { script to path.append(listOf(if (match.isChange == true) 1L else 0L, it.toLong())) }
        }.toMap()
    }
}

/** The keys a PSBT input declares, checked against a seed. */
internal object DeclaredKeys {
    private val addressService = AddressService()

    /** A path an input declares, and whether a key is the one it declares there. */
    class Declared(val path: KeyPath, val matches: (PublicKey) -> Boolean)

    /** What [input] declares under [fingerprint], taproot or not. Nothing here is checked yet. */
    fun declared(input: Input, fingerprint: Long): Sequence<Declared> =
        input.derivationPaths.asSequence()
            .filter { it.value.masterKeyFingerprint == fingerprint }
            .map { (key, origin) -> Declared(origin.keyPath) { it == key } } +
            input.taprootDerivationPaths.asSequence()
                .filter { it.value.masterKeyFingerprint == fingerprint }
                .map { (key, origin) -> Declared(origin.keyPath) { XonlyPublicKey(it) == key } }

    /** The keys [input] declares under [account]'s seed that the seed really gives at their paths. */
    fun proven(input: Input, account: SeedAccount): Sequence<Pair<KeyPath, PublicKey>> =
        declared(input, account.fingerprint).mapNotNull { declared ->
            // Deriving fails for a path that has no key, which a PSBT can name
            runCatching { account.master.derivePrivateKey(declared.path).publicKey }.getOrNull()
                ?.takeIf(declared.matches)
                ?.let { declared.path to it }
        }

    /**
     * The path of the key [input] needs on the network the wallet isn't set to, when the input
     * proves one; null otherwise. For the signer, which says so once it has found no other key.
     */
    fun onOtherNetwork(input: Input, account: SeedAccount): KeyPath? = proven(input, account)
        .firstOrNull { (path, key) -> path.isOnNetwork(!account.isTestnet) && isLockedTo(input, key) }
        ?.first

    /**
     * Whether the output [input] spends is locked to [key]: a single-key output for it, or a script
     * output whose script names the key and is the one the output commits to.
     */
    fun isLockedTo(input: Input, key: PublicKey): Boolean {
        val output = PsbtUtils.getInputScriptPubKey(input) ?: return false
        if (ScriptType.entries.any { addressService.createScriptPubKey(key, it) == output }) return true
        return runCatching { committedScript(input, output) }.getOrNull()
            ?.any { it is OP_PUSHDATA && it.data == key.value } == true
    }

    /** The script of [input] that its [output] commits to by hash (P2WSH, P2SH, or P2WSH in P2SH). */
    private fun committedScript(input: Input, output: ByteVector): List<ScriptElt>? {
        fun isOutput(script: List<ScriptElt>) = Script.write(script).byteVector() == output
        input.witnessScript?.let { script ->
            val program = Script.pay2wsh(script)
            if (isOutput(program) || isOutput(Script.pay2sh(program))) return script
        }
        return input.redeemScript?.takeIf { isOutput(Script.pay2sh(it)) }
    }
}
