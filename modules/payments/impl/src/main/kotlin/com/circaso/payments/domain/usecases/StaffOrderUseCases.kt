package com.circaso.payments.domain.usecases

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutHistory
import com.circaso.payments.domain.models.CashOutList
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.CashOutState
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.time.Clock

/** A network's cash-outs for staff, newest first, with the money that is out. */
class ListStaffCashOuts(private val orders: CashOutRepository) {
    suspend operator fun invoke(
        network: Network,
        states: Set<CashOutState>,
        limit: Int,
        after: CashOutPageCursor?,
    ): Resource<CashOutList> =
        Resource.success(CashOutList(orders.page(network, states, limit, after), orders.atRisk(network)))
}

/** One cash-out with its history and what was sent to the partner. */
class GetStaffCashOut(private val orders: CashOutRepository, private val calls: PartnerCallRepository) {
    suspend operator fun invoke(orderId: PaymentOrderId): Resource<CashOutHistory> {
        val order = orders.find(orderId) ?: return Resource.error(PaymentsError.OrderNotFound)
        val sent = CallKind.entries.mapNotNull { calls.find(orderId, it) }
        return Resource.success(CashOutHistory(order, orders.events(orderId), sent))
    }
}

/**
 * "Check now": makes the order's next look due, for the app's job to take. The ops process asks the partner nothing
 * itself, so it needs none of its keys, and the order still moves in one place only.
 */
class CheckCashOutNow(private val orders: CashOutRepository, private val clock: Clock) {
    suspend operator fun invoke(orderId: PaymentOrderId): Resource<CashOut> {
        repeat(ATTEMPTS) {
            val order = orders.find(orderId) ?: return Resource.error(PaymentsError.OrderNotFound)
            if (order.state.isFinal) return Resource.error(PaymentsError.OrderOver)
            if (orders.scheduleCheck(orderId, order.state, clock.instant())) return Resource.success(order)
        }
        // It moved each time: it is being looked at already.
        return orders.find(orderId)?.let { Resource.success(it) } ?: Resource.error(PaymentsError.OrderNotFound)
    }

    private companion object {
        const val ATTEMPTS = 3
    }
}
