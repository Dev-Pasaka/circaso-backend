package com.circaso.payments.domain.usecases

import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.CashOutPageCursor
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpHistory
import com.circaso.payments.domain.models.TopUpList
import com.circaso.payments.domain.models.TopUpState
import com.circaso.payments.domain.repositories.PartnerCallRepository
import com.circaso.payments.domain.repositories.TopUpRepository
import com.circaso.shared.Network
import com.circaso.shared.Resource
import java.time.Clock

/** A network's top-ups for staff, newest first, with the shillings a partner has without anything to show for them. */
class ListStaffTopUps(private val orders: TopUpRepository) {
    suspend operator fun invoke(
        network: Network,
        states: Set<TopUpState>,
        isSaidPaid: Boolean,
        limit: Int,
        after: CashOutPageCursor?,
    ): Resource<TopUpList> =
        Resource.success(TopUpList(orders.page(network, states, isSaidPaid, limit, after), orders.atRisk(network)))
}

/** One top-up with its history and what was sent to the partner. */
class GetStaffTopUp(private val orders: TopUpRepository, private val calls: PartnerCallRepository) {
    suspend operator fun invoke(orderId: PaymentOrderId): Resource<TopUpHistory> {
        val order = orders.find(orderId) ?: return Resource.error(PaymentsError.OrderNotFound)
        return Resource.success(TopUpHistory(order, orders.events(orderId), calls.ofOrder(orderId)))
    }
}

/** [CheckCashOutNow] for a top-up: its next look is made due, and the app's job takes it. */
class CheckTopUpNow(private val orders: TopUpRepository, private val clock: Clock) {
    suspend operator fun invoke(orderId: PaymentOrderId): Resource<TopUp> {
        repeat(ATTEMPTS) {
            val order = orders.find(orderId) ?: return Resource.error(PaymentsError.OrderNotFound)
            if (order.isOver) return Resource.error(PaymentsError.OrderOver)
            if (orders.scheduleCheck(orderId, order.state, clock.instant())) return Resource.success(order)
        }
        // It moved each time: it is being looked at already.
        return orders.find(orderId)?.let { Resource.success(it) } ?: Resource.error(PaymentsError.OrderNotFound)
    }

    private companion object {
        const val ATTEMPTS = 3
    }
}
