package com.circaso.payments.domain.support

import com.circaso.integrations.api.PartnerOrderStatus
import com.circaso.payments.api.CashOutMoved
import com.circaso.payments.api.CashOutOrderListener
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutEvent
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.models.MissingAtPartner
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.PaymentsOutbox
import com.circaso.payments.domain.ports.Transactor
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.shared.EventBus
import com.circaso.shared.EventEnvelope
import com.circaso.shared.Uuid7
import com.circaso.shared.envelope
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The only thing that moves an order. The row is locked, the caller decides from what it says **now**, and the new
 * state, its line of history and its event are written together. The app and staff hear of it after the commit. A final
 * state is never left, and an order's one open place, once given up, is never taken back.
 */
class CashOutFlow(
    private val orders: CashOutRepository,
    private val transactor: Transactor,
    private val outbox: PaymentsOutbox,
    private val bus: EventBus,
    private val views: CashOutViews,
    private val alerts: PaymentAlerts,
    private val said: OrderAlerts,
    private val clock: Clock,
    /** Null when no module tells people about their orders. */
    private val listener: () -> CashOutOrderListener?,
) {
    private class Moved(val before: CashOut, val after: CashOut, val event: EventEnvelope?)

    /** The order as it is afterwards; null when there is none. [change] answers null to leave it as it is. */
    suspend fun move(
        orderId: PaymentOrderId,
        source: MoveSource,
        change: (CashOut) -> CashOut?,
    ): CashOut? {
        val moved =
            transactor.run("orders.move") {
                orders.lock(orderId)?.let { before -> write(before, change(before) ?: before, source) }
            } ?: return null
        if (moved.after != moved.before) tell(moved)
        return moved.after
    }

    private suspend fun write(
        before: CashOut,
        wanted: CashOut,
        source: MoveSource,
    ): Moved {
        if (wanted == before) return Moved(before, before, null)
        val hasMoved = wanted.state != before.state
        check(!before.state.isFinal || !hasMoved) { "A final order can't move" }
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        // That the partner still doesn't know the order is noted at every look, and is no news of the order itself.
        val isOnlyMissing = wanted.copy(missing = before.missing) == before
        val updatedAt = if (isOnlyMissing) before.updatedAt else now
        val after = wanted.copy(holdsSlot = before.holdsSlot && wanted.state.isOpen, updatedAt = updatedAt)
        orders.save(after, CheckSchedule.next(after, now))
        if (hasMoved || statusOf(after) != statusOf(before)) orders.addEvent(line(before.state, after, source, now))
        val event = if (hasMoved) eventOf(after).also { outbox.write(it) } else null
        return Moved(before, after, event)
    }

    /** Writes the first line of an order's history, in the transaction that inserts it. */
    suspend fun begin(order: CashOut) = orders.addEvent(line(null, order, MoveSource.PERSON, order.updatedAt))

    /** The partner's own word, or that it has no such order. */
    private fun statusOf(order: CashOut): String? =
        if (order.missing != null) MissingAtPartner.STATUS else order.partnerSide?.rawStatus

    private fun line(
        from: CashOutState?,
        order: CashOut,
        source: MoveSource,
        at: Instant,
    ) = CashOutEvent(
        eventId = Uuid7.generate(),
        orderId = order.orderId,
        from = from,
        to = order.state,
        partnerStatus = statusOf(order),
        reason = order.failureReason,
        source = source,
        at = at,
    )

    private fun eventOf(order: CashOut): EventEnvelope =
        bus.envelope(
            CashOutMoved(
                orderId = order.orderId,
                userId = order.userId,
                network = order.network.name,
                state = order.state.name,
                failureReason = order.failureReason?.code,
            ),
        )

    private suspend fun tell(moved: Moved) {
        val after = moved.after
        alert(moved)
        moved.event?.let { bus.publish(it) }
        if (moved.event != null) listener()?.orderMoved(views.of(after))
    }

    /** Also called by the job for what it finds: a server may have stopped between moving an order and saying so. */
    fun sayReview(order: CashOut) {
        if (order.state == CashOutState.REVIEW) {
            said.once(OrderAlert.NEEDS_REVIEW, order, order.failureReason?.code)
        } else {
            said.over(OrderAlert.NEEDS_REVIEW, order.orderId)
        }
    }

    private fun alert(moved: Moved) {
        val after = moved.after
        val hasMoved = after.state != moved.before.state
        if (hasMoved) sayReview(after)
        if (hasMoved && after.state == CashOutState.REFUNDED && after.refundTxHash == null) {
            alerts.order(OrderAlert.REFUND_WITHOUT_HASH, after)
        }
        val status = after.partnerSide?.status
        if (status == moved.before.partnerSide?.status) return
        if (status == PartnerOrderStatus.PAYOUT_DELAYED) alerts.order(OrderAlert.PAYOUT_DELAYED, after)
        if (status == PartnerOrderStatus.UNRECOGNISED) alerts.order(OrderAlert.UNRECOGNISED_STATUS, after)
    }
}
