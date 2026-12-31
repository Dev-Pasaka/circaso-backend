package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutState
import com.circaso.wallet.api.TransferSummary
import java.time.Duration
import java.time.Instant

/**
 * What the daily comparison finds wrong with an order, as a code for staff. It only decides; it never moves an order:
 * by then either the order is over or `payments.cash-outs` is still at it.
 */
internal object Reconciliation {
    /** An order somebody paid for is over within this, or a person looks at it every day until it is. */
    val UNFINISHED_AFTER: Duration = Duration.ofHours(24)

    /** What can be told from our side alone. [payment] is the wallet's transfer the order was funded by. */
    fun ownDifference(
        order: CashOut,
        payment: TransferSummary?,
        now: Instant,
    ): String? {
        val funding = order.funding ?: return null
        return when {
            payment == null || !OnItsWay.isConfirmed(payment) -> "payment_missing"
            !payment.txHash.equals(funding.txHash, ignoreCase = true) -> "payment_hash"
            order.state == CashOutState.REFUNDED && order.refundTxHash == null -> "refund_hash"
            !order.state.isFinal && now.isAfter(funding.at.plus(UNFINISHED_AFTER)) -> "unfinished"
            else -> null
        }
    }

    /** What the partner's record, read just now, says otherwise. */
    fun partnerDifference(order: CashOut, fresh: PartnerOrder): String? {
        // It ended here unpaid, and the partner has seen USDC for it: money nobody is following.
        // While it still waits, the partner may simply have seen the USDC before our wallet did.
        if (order.funding == null) {
            val isOver = order.state != CashOutState.CREATING && order.state != CashOutState.AWAITING_TRANSFER
            return "paid_at_partner".takeIf { isOver && fresh.status in PartnerWord.DEPOSIT_SEEN }
        }
        val expected =
            when (order.state) {
                CashOutState.COMPLETED -> PartnerOrderStatus.COMPLETED
                CashOutState.REFUNDED -> PartnerOrderStatus.REFUNDED
                else -> null
            }
        return when {
            expected != null && fresh.status != expected -> "status"
            else -> PartnerWord.differenceOf(order, fresh)
        }
    }
}
