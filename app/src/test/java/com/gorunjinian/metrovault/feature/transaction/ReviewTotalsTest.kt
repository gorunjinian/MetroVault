package com.gorunjinian.metrovault.feature.transaction

import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.data.model.PsbtOutput
import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.feature.transaction.components.OutputWithType
import com.gorunjinian.metrovault.feature.transaction.components.isSelfSend
import com.gorunjinian.metrovault.feature.transaction.components.sendingTotal
import com.gorunjinian.vaultovich.Satoshi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The review's "Sending" and its self-send reassurance, worked out from the PSBT's details. */
class ReviewTotalsTest {

    private val maxMoney = Satoshi.MAX_MONEY.sat

    private fun output(value: Long, ownership: PsbtOutputOwnership) =
        OutputWithType.of(PsbtOutput("bc1q-placeholder", value), ownership)

    private fun details(
        outputs: List<OutputWithType>,
        fee: Long?,
        feeVerified: Boolean = true,
        amountsInRange: Boolean = true,
    ) = PsbtDetails(
        inputs = emptyList(),
        outputs = outputs.map { it.output },
        fee = fee,
        feeVerified = feeVerified,
        amountsInRange = amountsInRange,
        virtualSize = 141,
        isTestnet = false,
    )

    @Test
    fun sendingIsWhatLeavesTheWallet() {
        val outputs = listOf(
            output(30_000, PsbtOutputOwnership.External),
            output(19_800, PsbtOutputOwnership.Ours(isChange = true)),
            output(5_000, PsbtOutputOwnership.ClaimMismatch),
        )

        assertEquals(35_000L, sendingTotal(details(outputs, fee = 200), outputs))
    }

    @Test
    fun outOfRangeAmountsShowNoSendingEvenWhenThePaymentsAreSmall() {
        // Our own outputs overflow, or the inputs' declared amounts do: the payments alone are an
        // ordinary 30,000 sat, but beside an impossible transaction they would look normal
        val ownOverflow = listOf(
            output(30_000, PsbtOutputOwnership.External),
            output(maxMoney, PsbtOutputOwnership.Ours(isChange = true)),
            output(maxMoney, PsbtOutputOwnership.Ours(isChange = true)),
        )
        assertNull(sendingTotal(details(ownOverflow, fee = null, amountsInRange = false), ownOverflow))

        val payment = listOf(output(30_000, PsbtOutputOwnership.External))
        assertNull(sendingTotal(details(payment, fee = null, amountsInRange = false), payment))
    }

    @Test
    fun paymentsPastTwentyOneMillionBtcAreNotWrapped() {
        val outputs = List(3) { output(maxMoney, PsbtOutputOwnership.External) }

        assertNull(sendingTotal(details(outputs, fee = null), outputs))
    }

    @Test
    fun aSelfSendPaysAVerifiedFee() {
        val outputs = listOf(output(49_800, PsbtOutputOwnership.Ours(isChange = false)))
        val selfSend = details(outputs, fee = 200)

        assertTrue(isSelfSend(selfSend, sendingTotal(selfSend, outputs)))
        assertFalse("an unverified fee is what to check", isSelfSend(details(outputs, fee = 200, feeVerified = false), 0))
        assertFalse("an unknown fee", isSelfSend(details(outputs, fee = null, feeVerified = false), 0))
        assertFalse("something is sent", isSelfSend(selfSend, 30_000))
        assertFalse("out of range", isSelfSend(selfSend, null))
    }

    @Test
    fun aMessageSigningRequestIsNoSelfSend() {
        // A BIP-322 to_sign: a 0-sat input and a 0-sat OP_RETURN output, so nothing is sent and the
        // fee is a verified 0. Only the fee leaving the wallet would be a false reassurance
        val outputs = listOf(output(0, PsbtOutputOwnership.External))
        val request = details(outputs, fee = 0)

        assertEquals(0L, sendingTotal(request, outputs))
        assertFalse(isSelfSend(request, sendingTotal(request, outputs)))
    }
}
