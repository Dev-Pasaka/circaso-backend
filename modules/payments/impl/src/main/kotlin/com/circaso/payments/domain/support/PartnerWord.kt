package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.MissingAtPartner
import com.circaso.payments.domain.models.PartnerSide
import java.time.Duration
import java.time.Instant

/** What the answer to a create comes to. */
sealed interface CreatedOrder {
    /** Every check passed: its address may be shown until [payBy]. */
    data class Payable(val payBy: Instant) : CreatedOrder

    /** It can't be paid, and nobody sees its address. [detail] names the check, for staff. */
    data class Unusable(val reason: CashOutReason, val detail: String) : CreatedOrder
}

/**
 * How a partner's word about an order is taken. Both functions only decide; [CashOutFlow] writes. Whatever isn't
 * expected here goes to a person.
 */
internal object PartnerWord {
    /** A person never has longer than this to pay. */
    val PAY_WINDOW: Duration = Duration.ofMinutes(15)

    /**
     * Kept free before the partner's own deadline: a payment prepared at the last moment may be signed for 15 minutes
     * more, and then takes a while to land.
     */
    val MARGIN: Duration = Duration.ofMinutes(20)
    val SHORTEST_WINDOW: Duration = Duration.ofMinutes(3)

    /**
     * How long "no such order" may only mean that a partner is still catching up: as long as `ReconcileCalls` looks for
     * an order whose create is unknown before it counts as never made.
     */
    val MISSING_PATIENCE: Duration = Duration.ofMinutes(10)

    private val EVM_ADDRESS = Regex("0x[0-9a-fA-F]{40}")
    private val NO_ADDRESS = "0x" + "0".repeat(40)

    /** Every check before a deposit address may be shown. [order] is ours, still `CREATING`. */
    fun created(
        order: CashOut,
        answer: PartnerOrder,
        now: Instant,
    ): CreatedOrder {
        val payBy = answer.expiresAt?.let { minOf(now.plus(PAY_WINDOW), it.minus(MARGIN)) }
        return when {
            answer.isQuoteHonoured != true -> changed("quote")
            answer.pay != order.pay -> changed("pay")
            answer.receive != order.receive -> changed("receive")
            answer.depositAmount != order.pay -> changed("deposit_amount")
            answer.reference != order.orderId.toString() -> unusable("reference")
            answer.status != PartnerOrderStatus.AWAITING_DEPOSIT -> unusable("status")
            !isPayable(order, answer.depositAddress) -> unusable("deposit_address")
            payBy == null -> unusable("no_deadline")
            payBy.isBefore(now.plus(SHORTEST_WINDOW)) -> unusable("deadline_too_close")
            else -> CreatedOrder.Payable(payBy)
        }
    }

    private fun changed(detail: String) = CreatedOrder.Unusable(CashOutReason.PRICE_CHANGED, detail)

    private fun unusable(detail: String) = CreatedOrder.Unusable(CashOutReason.NOT_STARTED, detail)

    /** An address on an EVM chain that isn't nobody's, the payer's own or the coin's contract. */
    private fun isPayable(order: CashOut, address: String?): Boolean =
        address != null &&
            EVM_ADDRESS.matches(address) &&
            listOf(NO_ADDRESS, order.userAddress, order.tokenAddress).none { it.equals(address, ignoreCase = true) }

    /**
     * [order] as [fresh], a read made just now, says it is. Null when that changes nothing: an answer older than the
     * one we have, or an order that is over. Without the wallet's proof of the payment the status is only noted: a
     * partner may see the USDC before our wallet's record of it is final.
     */
    fun applied(order: CashOut, fresh: PartnerOrder): CashOut? {
        val held = order.partnerSide
        val side = PartnerSide.of(fresh)
        if (order.state.isFinal || fresh.partnerOrderId != order.partnerOrderId) return null
        // Older news of the order, but it does have it.
        if (held != null && side.updatedAt.isBefore(held.updatedAt)) {
            return order.takeIf { it.missing != null }?.copy(missing = null)
        }
        val seen =
            order.copy(
                partnerSide = side,
                missing = null,
                payoutReference = fresh.payoutReference ?: order.payoutReference,
                refundTxHash = fresh.refundTxHash ?: order.refundTxHash,
            )
        return when {
            order.funding == null -> seen
            differenceOf(order, fresh) != null -> seen.toReview(CashOutReason.PARTNER_MISMATCH)
            order.failureReason == CashOutReason.PARTNER_MISSING -> foundAgain(seen, held?.status)
            else -> moved(seen, fresh.status)
        }
    }

    /**
     * An order staff had only because the partner didn't know it goes on where it was. One the partner now calls unpaid
     * is back to waiting for its one confirmation, unless the partner had seen the USDC before.
     */
    private fun foundAgain(order: CashOut, before: PartnerOrderStatus?): CashOut {
        val status = checkNotNull(order.partnerSide).status
        if (status != PartnerOrderStatus.AWAITING_DEPOSIT) return moved(order, status)
        val hadGoneOn = before in DEPOSIT_SEEN && before != PartnerOrderStatus.CHECKING_DEPOSIT
        return if (hadGoneOn) mismatch(order) else order.to(CashOutState.FUNDED)
    }

    /**
     * [order] after the partner said, at [now], that it has none. Repeated for [MISSING_PATIENCE] it is a person's to
     * look into; no answer before that, or a failed read, moves it. Null when there is nothing to note.
     */
    fun missing(order: CashOut, now: Instant): CashOut? {
        if (order.state.isFinal || order.funding == null) return null
        val missing = MissingAtPartner(order.missing?.since ?: now, now)
        val noted = order.copy(missing = missing)
        val isTheirs = order.state == CashOutState.REVIEW || !missing.hasLasted(MISSING_PATIENCE)
        return if (isTheirs) noted else noted.toReview(CashOutReason.PARTNER_MISSING)
    }

    private fun moved(order: CashOut, status: PartnerOrderStatus): CashOut =
        when (status) {
            PartnerOrderStatus.AWAITING_DEPOSIT -> {
                if (order.state in BEFORE_PAYOUT) order else order.toReview(CashOutReason.PARTNER_MISMATCH)
            }

            PartnerOrderStatus.CHECKING_DEPOSIT -> {
                if (order.state in BEFORE_PAYOUT) order.to(CashOutState.FUNDED) else mismatch(order)
            }

            PartnerOrderStatus.PAYING_OUT, PartnerOrderStatus.PAYOUT_DELAYED -> {
                if (order.state == CashOutState.REFUNDING) mismatch(order) else order.to(CashOutState.PAYING_OUT)
            }

            PartnerOrderStatus.COMPLETED -> {
                if (order.state == CashOutState.REFUNDING) mismatch(order) else order.to(CashOutState.COMPLETED)
            }

            PartnerOrderStatus.REFUNDING -> {
                order.to(CashOutState.REFUNDING)
            }

            PartnerOrderStatus.REFUNDED -> {
                order.to(CashOutState.REFUNDED)
            }

            // Our USDC is on its way there, and the partner no longer waits for it.
            PartnerOrderStatus.EXPIRED, PartnerOrderStatus.CANCELLED -> {
                order.toReview(CashOutReason.SENT_AFTER_EXPIRY)
            }

            PartnerOrderStatus.DEPOSIT_INVALID -> {
                order.toReview(CashOutReason.DEPOSIT_INVALID)
            }

            PartnerOrderStatus.UNRECOGNISED -> {
                order
            }
        }

    private fun CashOut.to(state: CashOutState) = copy(state = state, failureReason = null)

    private fun mismatch(order: CashOut) = order.toReview(CashOutReason.PARTNER_MISMATCH)

    /** The first thing in which the partner's order isn't ours, as a code; null when they agree. */
    fun differenceOf(order: CashOut, fresh: PartnerOrder): String? =
        when {
            fresh.reference != null && fresh.reference != order.orderId.toString() -> "reference"
            fresh.pay != order.pay -> "pay"
            fresh.receive != order.receive -> "receive"
            fresh.depositAmount != null && fresh.depositAmount != order.pay -> "deposit_amount"
            differs(fresh.depositAddress, order.depositAddress) -> "deposit_address"
            differs(fresh.depositTxHash, order.funding?.txHash) -> "deposit_hash"
            else -> null
        }

    private fun differs(theirs: String?, ours: String?): Boolean =
        theirs != null && ours != null && !theirs.equals(ours, ignoreCase = true)

    /** What an order is only once the partner has seen USDC for it. */
    val DEPOSIT_SEEN =
        setOf(
            PartnerOrderStatus.CHECKING_DEPOSIT,
            PartnerOrderStatus.PAYING_OUT,
            PartnerOrderStatus.PAYOUT_DELAYED,
            PartnerOrderStatus.COMPLETED,
            PartnerOrderStatus.REFUNDING,
            PartnerOrderStatus.REFUNDED,
            PartnerOrderStatus.DEPOSIT_INVALID,
        )

    private val BEFORE_PAYOUT = setOf(CashOutState.FUNDED, CashOutState.REVIEW)
}
