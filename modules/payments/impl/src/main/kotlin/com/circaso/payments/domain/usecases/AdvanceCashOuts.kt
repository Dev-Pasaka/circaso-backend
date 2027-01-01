package com.circaso.payments.domain.usecases

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.ports.OrderAlert
import com.circaso.payments.domain.ports.PaymentAlerts
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.support.CashOutDriver
import com.circaso.payments.domain.support.CashOutFlow
import com.circaso.payments.domain.support.CheckSchedule
import com.circaso.payments.domain.support.Driven
import com.circaso.payments.domain.support.OrderAlerts
import com.circaso.payments.domain.support.Telling
import com.circaso.shared.Resource
import com.circaso.shared.WalletNetwork
import com.circaso.wallet.api.TransferId
import com.circaso.wallet.api.Wallets
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * The wallet says a transfer naming an order was confirmed. An order that isn't ours is left to the module it belongs
 * to. The event is a bell: the transfer itself is read, checked and, when it is the order's exact payment, told to the
 * partner at once. A repeated event finds the order paid already.
 */
class HandleCashOutTransfer(
    private val orders: CashOutRepository,
    private val wallets: Wallets,
    private val driver: CashOutDriver,
) {
    suspend operator fun invoke(orderId: UUID, transferId: UUID): Resource<Unit> {
        val order = orders.find(PaymentOrderId(orderId)) ?: return Resource.success(Unit)
        wallets.transfer(TransferId(transferId))?.let { driver.funded(order, it) }
        return Resource.success(Unit)
    }
}

/**
 * `payments.cash-outs`, in the app's process: takes every order whose look is due as far as it can go. It is what
 * makes a lost event, a lost webhook or a server that stopped only a delay. It runs whatever the switch says, since
 * people's USDC is in these orders. One order that fails must not hold up the others.
 */
class SweepCashOuts(
    private val orders: CashOutRepository,
    private val driver: CashOutDriver,
    private val flow: CashOutFlow,
    private val alerts: PaymentAlerts,
    private val said: OrderAlerts,
    private val clock: Clock,
) {
    /** How many were looked at. */
    suspend operator fun invoke(): Int {
        val due = orders.due(clock.instant(), LIMIT)
        for (order in due) {
            try {
                look(order)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                alerts.stuck("cash-out ${order.orderId}", e::class.simpleName.orEmpty())
                orders.scheduleCheck(order.orderId, order.state, clock.instant().plus(AFTER_FAILURE))
            }
        }
        return due.size
    }

    private suspend fun look(order: CashOut) {
        val driven = withContext(WalletNetwork(order.network)) { driver.advance(order) }
        val after = driven.order
        val telling = driver.tellingOf(after)
        orders.scheduleCheck(after.orderId, after.state, nextLook(driven, telling))
        flow.sayReview(after)
        val isUntold = telling == Telling.NOT_TRIED && isPast(after.funding?.at, CheckSchedule.UNCONFIRMED_AFTER)
        sayIf(isUntold, OrderAlert.UNCONFIRMED, after)
        sayIf(after.missing?.hasLasted(MISSING_AFTER) == true, OrderAlert.MISSING_AT_PARTNER, after)
        val waitsSince = after.funding?.at ?: after.payBy.takeIf { after.state == CashOutState.AWAITING_TRANSFER }
        sayIf(after.state.isOpen && isPast(waitsSince, QUIET_AFTER), OrderAlert.QUIET, after)
    }

    /** A partner that asks to be left alone is, except by an order it still has to be told of. */
    private fun nextLook(driven: Driven, telling: Telling): Instant? {
        val now = clock.instant()
        val next = CheckSchedule.next(driven.order, now)
        val retryAt = driven.retryAt
        if (next == null || retryAt == null) return next
        val wait = driven.order.funding?.let { CheckSchedule.untilTold(telling, it.at, retryAt, now) } ?: retryAt
        return maxOf(next, wait)
    }

    private fun isPast(since: Instant?, time: Duration): Boolean =
        since != null && !clock.instant().isBefore(since.plus(time))

    private fun sayIf(
        isSo: Boolean,
        what: OrderAlert,
        order: CashOut,
    ) = if (isSo) said.once(what, order) else said.over(what, order.orderId)

    private companion object {
        const val LIMIT = 100
        val AFTER_FAILURE: Duration = Duration.ofMinutes(1)

        /** Several looks in a row: one odd answer is nothing to wake anybody for. */
        val MISSING_AFTER: Duration = Duration.ofMinutes(1)

        /** People are waiting: staff hear of an order that goes nowhere for this long. */
        val QUIET_AFTER: Duration = Duration.ofMinutes(30)
    }
}
