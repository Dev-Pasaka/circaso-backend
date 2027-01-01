package com.circaso.payments.domain.usecases

import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.ports.TopUpAlert
import com.circaso.payments.domain.repositories.TopUpRepository
import com.circaso.payments.domain.support.OrderAlerts
import com.circaso.payments.domain.support.PartnerCalls
import com.circaso.payments.domain.support.TopUpActions
import com.circaso.payments.domain.support.TopUpDriver
import com.circaso.payments.domain.support.TopUpFlow
import com.circaso.payments.domain.support.TopUpSchedule
import com.circaso.shared.WalletNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * `payments.top-ups`, in the app's process: looks at every top-up whose time has come, at the partner and in the
 * wallet. It makes a lost webhook, a lost answer or a server that stopped only a delay, and finds payments that land
 * after an order ended. It runs whatever the switch says, since people's shillings are in these orders, and it never
 * asks anybody for money.
 */
class SweepTopUps(
    private val orders: TopUpRepository,
    private val calls: PartnerCalls,
    private val driver: TopUpDriver,
    private val flow: TopUpFlow,
    private val alerts: PaymentAlerts,
    private val said: OrderAlerts,
    private val clock: Clock,
) {
    /** How many were looked at. */
    suspend operator fun invoke(): Int {
        val due = orders.due(clock.instant(), LIMIT)
        for (order in due) {
            try {
                withContext(WalletNetwork(order.network)) { look(order) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                alerts.stuck("top-up ${order.orderId}", e::class.simpleName.orEmpty())
                orders.scheduleCheck(order.orderId, order.state, clock.instant().plus(AFTER_FAILURE))
            }
        }
        return due.size
    }

    private suspend fun look(order: TopUp) {
        val look = driver.advance(order)
        val after = look.order
        val next = TopUpSchedule.next(after, clock.instant())
        orders.scheduleCheck(after.orderId, after.state, if (next == null) null else maxOf(next, look.retryAt ?: next))
        flow.sayReview(after)
        sayIf(after.state == TopUpState.CHECKING && isPast(after.stateSince, LONG), TopUpAlert.CHECKING_LONG, after)
        val isHeld = after.state in HELD && isPast(after.stateSince, QUIET_AFTER)
        sayIf(isHeld, TopUpAlert.PAYOUT_DELAYED, after)
        val isEndedUnseen = after.state.isUnpaidEnd && after.saidPaidAt != null
        sayIf(isEndedUnseen, TopUpAlert.SAID_PAID_THEN_ENDED, after)
        sayIf(after.missing?.hasLasted(MISSING_AFTER) == true, TopUpAlert.MISSING_AT_PARTNER, after)
        val isQuiet = after.state == TopUpState.AWAITING_PAYMENT && isPast(after.expiresAt, QUIET_AFTER)
        sayIf(isQuiet, TopUpAlert.QUIET, after)
        val actions = TopUpActions.of(after, calls.of(after.orderId), clock.instant())
        sayIf(actions.isUnpayable, TopUpAlert.NO_PROMPT, after)
        remindIfDue(after, actions)
    }

    /** Only the person can say that they paid, so they are asked once, before the time to say it runs out. */
    private suspend fun remindIfDue(order: TopUp, actions: TopUpActions) {
        val now = clock.instant()
        val isNearEnd = now.isBefore(order.expiresAt) && !now.isBefore(order.expiresAt.minus(REMIND_BEFORE))
        if (order.state != TopUpState.AWAITING_PAYMENT || order.remindedAt != null || !isNearEnd) return
        if (actions.confirm) flow.remind(order.orderId)
    }

    private fun isPast(since: Instant, time: Duration): Boolean = !clock.instant().isBefore(since.plus(time))

    private fun sayIf(
        isSo: Boolean,
        what: TopUpAlert,
        order: TopUp,
    ) = if (isSo) said.once(what, order) else said.over(what, order.orderId)

    private companion object {
        const val LIMIT = 100
        val AFTER_FAILURE: Duration = Duration.ofMinutes(1)
        val HELD = setOf(TopUpState.PAID, TopUpState.DELAYED, TopUpState.REFUNDING)
        val LONG: Duration = Duration.ofMinutes(10)
        val QUIET_AFTER: Duration = Duration.ofMinutes(30)

        /** Several looks in a row: one odd answer is nothing to wake anybody for. */
        val MISSING_AFTER: Duration = Duration.ofMinutes(1)
        val REMIND_BEFORE: Duration = Duration.ofMinutes(2)
    }
}
