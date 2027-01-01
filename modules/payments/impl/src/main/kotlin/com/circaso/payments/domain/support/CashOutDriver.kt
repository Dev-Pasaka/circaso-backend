package com.circaso.payments.domain.support

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CallOutcome
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutReason
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.Funding
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.wallet.api.TransferSummary
import com.circaso.wallet.api.Wallets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.coroutines.cancellation.CancellationException

/** [retryAt]: the partner asked not to be called again before then. */
class Driven(val order: CashOut, val retryAt: Instant? = null)

/** [DONE] too when there is nothing to tell, or when it may have arrived: it isn't sent again. */
enum class Telling { NOT_TRIED, NOT_SENT, DONE }

/**
 * Takes an order as far as it can go now, whoever rang: the wallet's event, the partner's webhook, the job or staff.
 * It believes none of them. That the person paid is read from the wallet, and what the partner did from the partner.
 * Doing it twice, or on two servers at once, changes nothing: [CashOutFlow] decides on the locked row and
 * [PartnerCalls] sends the one confirmation.
 */
class CashOutDriver(
    private val flow: CashOutFlow,
    private val wallets: Wallets,
    private val partners: PaymentPartners,
    private val calls: PartnerCalls,
    private val gate: CashOutGate,
    private val alerts: PaymentAlerts,
    private val said: OrderAlerts,
    private val clock: Clock,
) {
    suspend fun advance(order: CashOut): Driven =
        when {
            order.state.isFinal -> Driven(order)
            order.state == CashOutState.CREATING -> Driven(cutOff(order))
            order.funding == null -> unpaid(order)
            else -> paid(order)
        }

    /**
     * An order whose maker stopped half way: the request may have been sent, or accepted, but its answer was never
     * checked. It is closed, not picked up again: a later read can't show that the partner used our price and coin.
     */
    private suspend fun cutOff(order: CashOut): CashOut {
        val isOld = !clock.instant().isBefore(order.createdAt.plus(CheckSchedule.CREATING_CUT_OFF))
        return if (isOld) giveUp(order) else order
    }

    /** Ends an order nobody was shown an address for; [partnerOrderId] is kept for staff when the partner has one. */
    suspend fun giveUp(order: CashOut, partnerOrderId: String? = null): CashOut =
        flow.move(order.orderId, MoveSource.SWEEP) { current ->
            when {
                current.state == CashOutState.CREATING -> {
                    current
                        .ended(CashOutState.FAILED, CashOutReason.NOT_STARTED)
                        .copy(partnerOrderId = partnerOrderId ?: current.partnerOrderId)
                }

                current.state == CashOutState.FAILED && current.partnerOrderId == null && partnerOrderId != null -> {
                    current.copy(partnerOrderId = partnerOrderId)
                }

                else -> {
                    null
                }
            }
        } ?: order

    // ---- before the person's USDC is proven ----------------------------------------------------------------------

    private suspend fun unpaid(order: CashOut): Driven {
        val transfer = wallets.transferForOrder(order.orderId.value)
        if (transfer != null && OnItsWay.isConfirmed(transfer)) return funded(order, transfer)
        val isOverdue = !clock.instant().isBefore(order.payBy)
        return if (!isOverdue || OnItsWay.isSubmitted(transfer)) Driven(order) else overdue(order, transfer)
    }

    /**
     * Past its time and, as far as the wallet knows, not paid. The partner is asked too: when it has seen USDC that no
     * transfer of ours explains, somebody paid the address another way, and a person must look.
     */
    private suspend fun overdue(order: CashOut, transfer: TransferSummary?): Driven {
        val closed =
            flow.move(order.orderId, MoveSource.SWEEP) { current ->
                current
                    .takeIf { it.state == CashOutState.AWAITING_TRANSFER }
                    ?.ended(CashOutState.EXPIRED, CashOutReason.NEVER_FUNDED)
            } ?: order
        val read = read(closed) ?: return Driven(closed)
        val fresh = read.order ?: return Driven(closed, read.retryAt)
        val noted = flow.move(closed.orderId, MoveSource.PARTNER) { PartnerWord.applied(it, fresh) } ?: closed
        val hasSeenUsdc = fresh.status in PartnerWord.DEPOSIT_SEEN
        val mayBeOurs =
            OnItsWay.mayLand(transfer) && clock.instant().isBefore(order.payBy.plus(CONFIRMS_WITHIN))
        if (!hasSeenUsdc || mayBeOurs) return Driven(noted)
        return Driven(toReview(noted, CashOutReason.PARTNER_MISMATCH))
    }

    /**
     * The wallet's own record says a payment naming this order is on chain. It funds the order only if it is exactly
     * the order's payment; anything else that left the person's wallet goes to staff.
     */
    suspend fun funded(order: CashOut, transfer: TransferSummary): Driven {
        if (order.funding != null || !OnItsWay.isConfirmed(transfer)) return Driven(order)
        if (order.state.isFinal || order.state == CashOutState.CREATING) {
            alerts.order(OrderAlert.PAID_WHEN_OVER, order, transfer.transferId.toString())
            return Driven(order)
        }
        // Confirmed, but its hash hasn't been recorded yet: without it there is nothing to tell the partner.
        val txHash = transfer.txHash ?: return Driven(order)
        val difference = differenceOf(order, transfer)
        if (difference != null) {
            said.once(OrderAlert.DIFFERS, order, "transfer_$difference")
            return Driven(toReview(order, CashOutReason.TRANSFER_MISMATCH))
        }
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val after =
            flow.move(order.orderId, MoveSource.WALLET) { current ->
                current
                    .takeIf { it.funding == null && !it.state.isFinal && it.state != CashOutState.CREATING }
                    ?.copy(
                        state = CashOutState.FUNDED,
                        failureReason = null,
                        funding = Funding(transfer.transferId.value, txHash, now),
                    )
            } ?: order
        if (after.funding == null) return Driven(after)
        alertIfBarred(after)
        return paid(after)
    }

    /** What isn't the order's own payment, as a code; null when everything is. */
    private fun differenceOf(order: CashOut, transfer: TransferSummary): String? =
        when {
            transfer.rampOrderId != order.orderId.value -> "order"
            transfer.senderId != order.userId || transfer.fromGroupId != null -> "sender"
            transfer.signerId != null && transfer.signerId != order.userId -> "signer"
            transfer.blockchain != order.blockchain -> "chain"
            !order.tokenAddress.equals(transfer.tokenAddress, ignoreCase = true) -> "contract"
            !transfer.destinationAddress.equals(order.depositAddress, ignoreCase = true) -> "address"
            transfer.amount.asset != order.pay.asset.symbol -> "coin"
            transfer.amount.amountMinor != order.pay.amountMinor.toString() -> "amount"
            else -> null
        }

    /** Their USDC has left, so the payout or refund is let finish: stopping would only strand it. */
    private suspend fun alertIfBarred(order: CashOut) {
        try {
            if (!gate.isKnownClear(order.userId, order.network)) alerts.order(OrderAlert.BARRED_PAYER, order)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("block check for order ${order.orderId}", e::class.simpleName.orEmpty())
        }
    }

    // ---- once it is ----------------------------------------------------------------------------------------------

    private suspend fun paid(order: CashOut): Driven {
        val read = read(order) ?: return Driven(order)
        if (read.isMissing) return Driven(missing(order))
        val fresh = read.order ?: return Driven(unread(order, read.partner), read.retryAt)
        val current = apply(order, fresh)
        if (current.state != CashOutState.FUNDED || fresh.status != PartnerOrderStatus.AWAITING_DEPOSIT) {
            return Driven(current)
        }
        return Driven(confirm(current, read.partner, isSeenWaiting = true))
    }

    /**
     * The partner has no such order. It isn't told of the payment now: that one request would be refused, and is kept
     * for when it finds the order.
     */
    private suspend fun missing(order: CashOut): CashOut {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return flow.move(order.orderId, MoveSource.PARTNER) { PartnerWord.missing(it, now) } ?: order
    }

    /**
     * [partner] can't be read. Reading first only keeps us from telling it what it knows; the USDC has left, so after a
     * while it is told unread, by the same single request. Not when it last said anything but that it waits, "no such
     * order" included.
     */
    private suspend fun unread(order: CashOut, partner: PaymentPartner): CashOut {
        val paidAt = order.funding?.at ?: return order
        if (clock.instant().isBefore(paidAt.plus(CheckSchedule.CONFIRM_UNREAD_AFTER))) return order
        val current = flow.move(order.orderId, MoveSource.SWEEP) { null } ?: return order
        val isWaiting =
            current.missing == null && current.partnerSide?.status == PartnerOrderStatus.AWAITING_DEPOSIT
        if (current.state != CashOutState.FUNDED || !isWaiting) return current
        return confirm(current, partner, isSeenWaiting = false)
    }

    /** How far telling the partner of a payment has come. */
    suspend fun tellingOf(order: CashOut): Telling {
        if (order.state != CashOutState.FUNDED) return Telling.DONE
        val call = calls.made(order.orderId, CallKind.CONFIRM_DEPOSIT)
        return when (call?.outcome) {
            null -> Telling.NOT_TRIED
            CallOutcome.NOT_SENT -> Telling.NOT_SENT
            else -> Telling.DONE
        }
    }

    /** Takes [fresh], read from the partner just now, as the truth about [order]. */
    suspend fun apply(order: CashOut, fresh: PartnerOrder): CashOut =
        flow.move(order.orderId, MoveSource.PARTNER) { PartnerWord.applied(it, fresh) } ?: order

    /**
     * Tells the partner which transaction paid it, once. A confirmation that provably never left may go again, which
     * [PartnerCalls] alone decides; one that may have arrived never does. When the partner still waits a while after
     * such a one, a person looks; [isSeenWaiting] is whether it was read just now and does.
     */
    private suspend fun confirm(
        order: CashOut,
        partner: PaymentPartner,
        isSeenWaiting: Boolean,
    ): CashOut {
        val partnerOrderId = order.partnerOrderId ?: return order
        val txHash = order.funding?.txHash ?: return order
        val key =
            PartnerCallKey(order.orderId, CallKind.CONFIRM_DEPOSIT, order.partner, order.network, partnerOrderId)
        return when (val result = calls.once(key) { partner.confirmDeposit(order.network, partnerOrderId, txHash) }) {
            is PartnerCallResult.Replied -> {
                (result.reply as? PartnerReply.Accepted)?.let { apply(order, it.value) } ?: order
            }

            is PartnerCallResult.BeingChecked -> {
                order
            }

            is PartnerCallResult.AlreadyMade -> {
                val needsPerson = isSeenWaiting && isUnresolved(result.call)
                if (needsPerson) toReview(order, CashOutReason.CONFIRM_UNRESOLVED) else order
            }
        }
    }

    private fun isUnresolved(call: PartnerCall): Boolean =
        when (call.outcome) {
            CallOutcome.SENDING, CallOutcome.UNKNOWN -> {
                !clock.instant().isBefore(call.claimedAt.plus(CONFIRM_PATIENCE))
            }

            CallOutcome.NEEDS_STAFF, CallOutcome.REFUSED, CallOutcome.ABSENT -> {
                true
            }

            CallOutcome.ACCEPTED, CallOutcome.NOT_SENT -> {
                false
            }
        }

    suspend fun toReview(order: CashOut, reason: CashOutReason): CashOut =
        flow.move(order.orderId, MoveSource.SWEEP) { current ->
            current.takeIf { mayNeedReview(it, reason) }?.toReview(reason)
        } ?: order

    /** Asked of the locked row: another server may have taken the order on since [toReview]'s caller read it. */
    private fun mayNeedReview(order: CashOut, reason: CashOutReason): Boolean =
        if (reason == CashOutReason.CONFIRM_UNRESOLVED) {
            order.state == CashOutState.FUNDED
        } else {
            // The others are about USDC our wallet can't account for: over once it has.
            !order.state.isFinal && order.state != CashOutState.REVIEW && order.funding == null
        }

    // ---- reading -------------------------------------------------------------------------------------------------

    /** [isMissing]: the partner answered, and has no such order. Without it a null [order] is a read that failed. */
    private class Read(
        val partner: PaymentPartner,
        val order: PartnerOrder?,
        val retryAt: Instant?,
        val isMissing: Boolean = false,
    )

    /** Null when there is nobody to ask. A read that fails changes nothing. */
    private suspend fun read(order: CashOut): Read? {
        val partner = partners.named(order.partner) ?: return null
        val partnerOrderId = order.partnerOrderId ?: return null
        return when (val answer = answerOf(partner, order.network, partnerOrderId)) {
            is Resource.Success -> {
                Read(partner, answer.data, null)
            }

            is Resource.Error -> {
                val refusal = (answer.error as? IntegrationError.PartnerRefused)?.reason
                refusal?.let { alerts.refused(order.partner, order.network, it) }
                val wait = (answer.error as? IntegrationError.Unavailable)?.retryAfterSeconds
                val retryAt = wait?.let { clock.instant().plusSeconds(it.coerceIn(1, LONGEST_WAIT_SECONDS)) }
                Read(partner, null, retryAt, isMissing = refusal == PartnerRefusal.NO_SUCH_ORDER)
            }
        }
    }

    /** An exception is a read that failed, like any other: it must not keep a paid order from what comes next. */
    private suspend fun answerOf(
        partner: PaymentPartner,
        network: Network,
        partnerOrderId: String,
    ): Resource<PartnerOrder> =
        try {
            partner.order(network, partnerOrderId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alerts.stuck("reading order $partnerOrderId", e::class.simpleName.orEmpty())
            Resource.error(IntegrationError.Unavailable("payment partner"))
        }

    companion object {
        /** How long a partner may go on waiting after a confirmation whose end nobody knows. */
        val CONFIRM_PATIENCE: Duration = Duration.ofMinutes(2)

        /** A payment signed at the last moment is known to the wallet well within this after the deadline. */
        private val CONFIRMS_WITHIN: Duration = Duration.ofMinutes(45)
        private const val LONGEST_WAIT_SECONDS = 600L
    }
}
