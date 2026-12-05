package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.vaultovich.OutputOwnership

/**
 * How deep into its receive or change branch an output may sit and still count as this wallet's.
 *
 * vaultovich's `Psbt.verifyOutput` proves an output ours at any unhardened index, up to 2^31 − 1.
 * No wallet or coordinator scans that far (gap limits run from 20 to a few thousand), so change sent
 * that deep would be labelled CHANGE, left out of "Sending", and never be found again: a hostile
 * coordinator could hide or ransom the coins. Hardware signers bound the index for this reason.
 */
internal object AddressIndexBound {

    /**
     * Address indexes from this one up never count as ours. Trezor's path validation caps the
     * address index at 1,000,000. The Addresses screen lets the user jump to at most 999,999
     * (`AddressStartIndex.MAX`) and its "Show More" stops here, so no address the user can see is
     * affected.
     */
    const val ADDRESS_INDEX_LIMIT = 1_000_000L

    /**
     * [ownership], except that [OutputOwnership.Ours] at [ADDRESS_INDEX_LIMIT] or beyond becomes an
     * [OutputOwnership.Mismatch], which the multisig change gate refuses to sign. The review screen
     * uses [isPastLimit] instead, to say the output is the wallet's but untracked.
     */
    fun check(ownership: OutputOwnership): OutputOwnership =
        if (ownership is OutputOwnership.Ours && isPastLimit(ownership)) {
            OutputOwnership.Mismatch("address index ${ownership.index} is at or past the limit of $ADDRESS_INDEX_LIMIT")
        } else {
            ownership
        }

    /** Whether [ownership] proves an output ours at [ADDRESS_INDEX_LIMIT] or beyond. */
    fun isPastLimit(ownership: OutputOwnership): Boolean =
        ownership is OutputOwnership.Ours && ownership.index >= ADDRESS_INDEX_LIMIT
}
