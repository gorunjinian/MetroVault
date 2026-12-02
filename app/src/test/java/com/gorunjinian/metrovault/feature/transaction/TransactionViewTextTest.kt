package com.gorunjinian.metrovault.feature.transaction

import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionInputDetails
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionLockTime
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the transaction view says about a scanned transaction's signatures and lock time. */
class TransactionViewTextTest {

    private fun inputs(vararg signed: Boolean) = signed.mapIndexed { index, isSigned ->
        TransactionInputDetails("ab".repeat(32), index.toLong(), 0xFFFFFFFDL, isSigned)
    }

    @Test
    fun `the signing status counts signed inputs`() {
        assertEquals("Its input is signed", signingSummary(inputs(true)))
        assertEquals("Its input isn't signed", signingSummary(inputs(false)))
        assertEquals("Both inputs are signed", signingSummary(inputs(true, true)))
        assertEquals("Neither input is signed", signingSummary(inputs(false, false)))
        assertEquals("1 of 2 inputs are signed", signingSummary(inputs(true, false)))
        assertEquals("All 3 inputs are signed", signingSummary(inputs(true, true, true)))
        assertEquals("None of its 3 inputs are signed", signingSummary(inputs(false, false, false)))
        assertEquals("2 of 3 inputs are signed", signingSummary(inputs(true, false, true)))
    }

    @Test
    fun `the signing state follows the same count`() {
        assertEquals(SigningState.SIGNED, signingState(inputs(true, true)))
        assertEquals(SigningState.PARTLY_SIGNED, signingState(inputs(false, true)))
        assertEquals(SigningState.UNSIGNED, signingState(inputs(false)))
    }

    @Test
    fun `a lock time is a block or a UTC time, and says when nothing enforces it`() {
        assertEquals("None", lockTimeText(TransactionLockTime.None))
        assertEquals("Block 850000", lockTimeText(TransactionLockTime.BlockHeight(850_000, enforced = true)))
        assertEquals(
            "Block 850000 (not enforced)",
            lockTimeText(TransactionLockTime.BlockHeight(850_000, enforced = false))
        )
        assertEquals(
            "2026-01-01 00:00 UTC",
            lockTimeText(TransactionLockTime.Timestamp(1_767_225_600, enforced = true))
        )
    }

    @Test
    fun `an outpoint is shortened to both ends of its txid`() {
        assertEquals("abababab…abababab:3", outpointText("ab".repeat(32), 3))
        assertEquals("short:0", outpointText("short", 0))
    }
}
