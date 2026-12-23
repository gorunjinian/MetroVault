package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.vaultovich.OutputOwnership
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.silentpayments.isSilentPaymentOutput

/**
 * Decides which outputs of a PSBT pay the active wallet, for the transaction review screen.
 *
 * vaultovich's `Psbt.verifyOutput` goes first. It rederives the key an output's derivation entry
 * claims from the account xpub we hold and rebuilds the script, so its `Ours` is proof and costs
 * one derivation. It can only judge outputs that carry such an entry, though, and coordinators
 * leave them off outputs they do not recognize as the wallet's, so an output it does not prove
 * ours falls back to the gap-limit address scan, which reads nothing from the PSBT. The scan costs
 * thousands of derivations, so it runs once, for those outputs only, and not at all without any.
 *
 * A `Mismatch` the scan cannot place either becomes [PsbtOutputOwnership.ClaimMismatch]: an entry
 * claims the wallet, but the script pays someone else. An `Ours` past [AddressIndexBound] becomes
 * [PsbtOutputOwnership.UntrackedIndex]: it pays the wallet, where no wallet will look.
 *
 * An output that pays a silent-payment address ([silentPaymentOutputs]) is always
 * [PsbtOutputOwnership.External]. Signing writes its script, derived from the recipient's keys, so
 * neither the script the PSBT gives it nor its derivation entries say where it will pay.
 */
internal object PsbtOutputClassifier {
    private const val TAG = "PsbtOutputClassifier"

    /**
     * @param outputAddresses the address shown for each output, in output order, as
     *   [PsbtUtils.extractAddressFromOutput] writes it: an address only when it pays exactly the
     *   output's script, so the scan never places bytes that merely look like a wallet script
     * @param silentPaymentOutputs the indices [silentPaymentOutputs] finds in the PSBT. Required, so
     *   that no caller can leave out that these outputs' scripts change when they are signed
     * @param verify `Psbt.verifyOutput` against the active wallet's account for one output index,
     *   or null when there is no account to check against (silent-payment wallets)
     * @param scan the gap-limit search for addresses in the active wallet, giving those it finds. It
     *   compares each address's output script with the wallet's byte for byte, never the address text
     */
    fun classify(
        outputAddresses: List<String>,
        silentPaymentOutputs: Set<Int>,
        verify: ((Int) -> OutputOwnership)?,
        scan: (Set<String>) -> Map<String, AddressCheckResult>,
    ): List<PsbtOutputOwnership> {
        val verdicts = outputAddresses.indices.map { index -> verify?.let { runCatching { it(index) }.getOrNull() } }
        val unproven = outputAddresses.filterIndexedTo(HashSet()) { index, _ ->
            index !in silentPaymentOutputs && verdicts[index] !is OutputOwnership.Ours
        }
        val scanned = if (unproven.isEmpty()) emptyMap() else scan(unproven)

        return outputAddresses.mapIndexed { index, address ->
            val verdict = verdicts[index]
            val found = scanned[address]
            when {
                index in silentPaymentOutputs -> PsbtOutputOwnership.External
                // Ours past the address index bound: shown as a payment, never as change
                verdict is OutputOwnership.Ours ->
                    if (AddressIndexBound.isPastLimit(verdict)) PsbtOutputOwnership.UntrackedIndex
                    else PsbtOutputOwnership.Ours(verdict.isChange)
                found?.belongs == true -> PsbtOutputOwnership.Ours(found.isChange == true)
                verdict is OutputOwnership.Mismatch -> {
                    // The reason is diagnostic text from vaultovich, never shown to the user
                    AppLog.w(TAG) { "Output $index claims this wallet but does not derive from it: ${verdict.reason}" }
                    PsbtOutputOwnership.ClaimMismatch
                }
                else -> PsbtOutputOwnership.External
            }
        }
    }

    /** The indices of [psbt]'s outputs that carry `PSBT_OUT_SP_V0_INFO`, malformed or not. */
    fun silentPaymentOutputs(psbt: Psbt): Set<Int> =
        psbt.outputs.indices.filterTo(HashSet()) { psbt.outputs[it].isSilentPaymentOutput }
}
