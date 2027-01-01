package com.circaso.payments.domain.support

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.api.TopUpListener
import com.circaso.payments.api.TopUpMoved
import com.circaso.payments.domain.models.MissingAtPartner
import com.circaso.payments.domain.models.MoveSource
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpEvent
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.ports.PaymentsOutbox
import com.circaso.payments.domain.ports.TopUpAlert
import com.circaso.payments.domain.ports.Transactor
import com.circaso.payments.domain.repositories.TopUpRepository
import com.circaso.shared.EventBus
import com.circaso.shared.EventEnvelope
import com.circaso.shared.Uuid7
import com.circaso.shared.envelope
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The only thing that moves a top-up, as [CashOutFlow] is for a cash-out: on the locked row, with its line of history
 * and its event in one transaction, told after the commit. An order that is over is never moved, and its one open
 * place is never taken back, so a payment that lands late moves it without standing in the way of a newer order.
 */
class TopUpFlow(
    private val orders: TopUpRepository,
    private val transactor: Transactor,
    private val outbox: PaymentsOutbox,
    private val bus: EventBus,
    private val views: TopUpViews,
    private val said: OrderAlerts,
    private val clock: Clock,
    /** Null when no module tells people about their orders. */
    private val listener: () -> TopUpListener?,
) {
    private class Moved(val before: TopUp, val after: TopUp, val event: EventEnvelope?)

    /** The order as it is afterwards; null when there is none. [change] answers null to leave it as it is. */
    suspend fun move(
        orderId: PaymentOrderId,
        source: MoveSource,
        change: (TopUp) -> TopUp?,
    ): TopUp? {
        val moved =
            transactor.run("top-ups.move") {
                orders.lock(orderId)?.let { before -> write(before, change(before) ?: before, source) }
            } ?: return null
        val event = moved.event ?: return moved.after
        sayReview(moved.after)
        bus.publish(event)
        listener()?.orderMoved(views.of(moved.after))
        return moved.after
    }

    private suspend fun write(
        before: TopUp,
        wanted: TopUp,
        source: MoveSource,
    ): Moved {
        if (wanted == before) return Moved(before, before, null)
        check(!before.isOver) { "A top-up that is over can't move" }
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        // Always later than what was told before: an app keeps the newest it has seen, and two servers' clocks differ.
        val newer = maxOf(now, before.updatedAt.plus(1, ChronoUnit.MICROS))
        val hasMoved = wanted.state != before.state
        // What only says when the partner was last read is noted at every look, and is no news of the order itself.
        val isOnlyNoted = wanted.copy(missing = before.missing, noneWentAt = before.noneWentAt) == before
        val after =
            wanted.copy(
                holdsSlot = before.holdsSlot && wanted.state.isOpen,
                stateSince = if (hasMoved) now else before.stateSince,
                updatedAt = if (isOnlyNoted) before.updatedAt else newer,
            )
        orders.save(after, TopUpSchedule.next(after, now))
        if (hasMoved || statusOf(after) != statusOf(before)) orders.addEvent(line(before.state, after, source, now))
        val event = if (hasMoved) eventOf(after).also { outbox.write(it) } else null
        return Moved(before, after, event)
    }

    /** Writes the first line of an order's history, in the transaction that inserts it. */
    suspend fun begin(order: TopUp) = orders.addEvent(line(null, order, MoveSource.PERSON, order.updatedAt))

    private fun statusOf(order: TopUp): String? =
        if (order.missing != null) MissingAtPartner.STATUS else order.partnerSide?.rawStatus

    private fun line(
        from: TopUpState?,
        order: TopUp,
        source: MoveSource,
        at: Instant,
    ) = TopUpEvent(
        eventId = Uuid7.generate(),
        orderId = order.orderId,
        from = from,
        to = order.state,
        partnerStatus = statusOf(order),
        reason = order.failureReason,
        source = source,
        at = at,
    )

    private fun eventOf(order: TopUp): EventEnvelope =
        bus.envelope(
            TopUpMoved(
                orderId = order.orderId,
                userId = order.userId,
                network = order.network.name,
                state = order.state.name,
                failureReason = order.failureReason?.code,
            ),
        )

    /** Also called by the job for what it finds: a server may have stopped between moving an order and saying so. */
    fun sayReview(order: TopUp) {
        if (order.state == TopUpState.REVIEW) {
            said.once(TopUpAlert.NEEDS_REVIEW, order, order.failureReason?.code)
        } else {
            said.over(TopUpAlert.NEEDS_REVIEW, order.orderId)
        }
    }

    /** As [sayReview], for an order that ended unpaid though its person says they paid. */
    fun saySaidPaid(order: TopUp) {
        if (order.state.isUnpaidEnd && order.isSaidPaid) {
            said.once(TopUpAlert.SAID_PAID_THEN_ENDED, order)
        } else {
            said.over(TopUpAlert.SAID_PAID_THEN_ENDED, order.orderId)
        }
    }

    /** "Did you pay?", once an order: the row decides which server asks. */
    suspend fun remind(orderId: PaymentOrderId) {
        var isMine = false
        val after =
            move(orderId, MoveSource.SWEEP) { current ->
                isMine = current.state == TopUpState.AWAITING_PAYMENT && current.remindedAt == null
                current.takeIf { isMine }?.copy(remindedAt = clock.instant().truncatedTo(ChronoUnit.MICROS))
            }
        if (after != null && isMine) listener()?.didYouPay(views.of(after))
    }
}
